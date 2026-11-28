"""Interactive Telegram bot for exporting sticker sets to WhatsApp (.wastickers) and every provider."""

import logging
import os
from pathlib import Path
import re
import signal as os_signal
import threading
import time

from . import http, registry, telegram
from .model import TransferError
from .tracker import ExportRecord, FiestaStore, SyncResult


LOG = logging.getLogger(__name__)
MAX_BOT_UPLOAD_BYTES = 49 * 1024 * 1024
POLL_TIMEOUT_SECONDS = 25

HELP_TEXT = (
    "Sticker Fiesta Bot\n\n"
    "• Forward or send any Telegram sticker → get ready-to-import WhatsApp .wastickers file(s).\n"
    "• Paste a link (t.me/addstickers/..., signal.art/..., wa.me/stickerpack/...) → get .wastickers.\n"
    "• /export <provider> [link_or_set] [target] — export to any provider (or reply to a sticker with /export signal).\n"
    "• /track [link_or_set] [provider] [target] — track a pack and receive updates automatically.\n"
    "• /sync — check all tracked packs now.\n"
    "• /list — view tracked packs.\n"
    "• /untrack <id> — stop tracking a pack.\n"
    "• /providers — list every supported destination provider.\n\n"
    "On iPhone/Android, tap a .wastickers file → Share → Sticker Maker Studio / Sticker Maker → Add to WhatsApp. "
    "Sets over 30 stickers are split into numbered parts because WhatsApp enforces a 30-sticker pack limit."
)


def parse_allowed_users(raw: str | None) -> set[int]:
    if not raw or not raw.strip():
        return set()
    users = set()
    for part in raw.split(","):
        cleaned = part.strip()
        if not cleaned:
            continue
        if not re.fullmatch(r"[0-9]{1,20}", cleaned):
            raise TransferError("TELEGRAM_ALLOWED_USERS must be comma-separated numeric Telegram user IDs.")
        users.add(int(cleaned))
    return users


def format_providers_list() -> str:
    lines = ["Supported destination providers:"]
    groups = [
        ("WhatsApp (default)", "whatsapp"),
        ("Downloadable packs & artwork", "download"),
        ("Direct API publish (requires target & env token)", "publish"),
    ]
    for heading, category in groups:
        lines.append(f"\n{heading}:")
        for info in registry.RECEIVER_CATALOG:
            if info.category != category:
                continue
            hint = f" (target: {info.target_hint})" if info.target_hint else ""
            lines.append(f"• {info.id}{hint} — {info.label}")
    return "\n".join(lines)


class TelegramBotClient:
    """Thin Telegram Bot API client for polling updates and sending messages/documents."""

    def __init__(self, token: str):
        self.token = token

    def call(self, action: str, **kwargs):
        return telegram._call(self.token, action, **kwargs)

    def get_updates(self, offset: int = 0, timeout: int = POLL_TIMEOUT_SECONDS) -> list[dict]:
        query = {"timeout": str(timeout), "allowed_updates": '["message"]'}
        if offset > 0:
            query["offset"] = str(offset)
        result = self.call("getUpdates", query=query, timeout=timeout + 15)
        return result if isinstance(result, list) else []

    def send_message(self, chat_id: int | str, text: str, reply_to: int | None = None):
        payload = {"chat_id": chat_id, "text": text[:4096]}
        if reply_to is not None:
            payload["reply_to_message_id"] = reply_to
        return self.call("sendMessage", method="POST", payload=payload)

    def send_document(
        self,
        chat_id: int | str,
        filename: str,
        data: bytes,
        caption: str = "",
        reply_to: int | None = None,
    ):
        fields = {"chat_id": str(chat_id)}
        if caption:
            fields["caption"] = caption[:1024]
        if reply_to is not None:
            fields["reply_to_message_id"] = str(reply_to)
        mime = "application/zip" if filename.endswith(".zip") else "application/octet-stream"
        body, content_type = http.multipart(fields, {"document": (filename, mime, data)})
        return self.call(
            "sendDocument",
            method="POST",
            headers={"Content-Type": content_type},
            data=body,
            timeout=120,
        )


def _reply_sticker_set(message: dict) -> str | None:
    replied = message.get("reply_to_message")
    if isinstance(replied, dict):
        sticker = replied.get("sticker")
        if isinstance(sticker, dict) and isinstance(sticker.get("set_name"), str) and sticker["set_name"].strip():
            return sticker["set_name"].strip()
    return None


def _is_valid_receiver(name: str) -> bool:
    provider = registry.PROVIDERS.get(name)
    return provider is not None and (provider.write is not None or provider.publish is not None)


class StickerFiestaBot:
    """Handles Telegram commands, sticker forwards, multi-provider exports, and tracked updates."""

    def __init__(
        self,
        store: FiestaStore,
        client: TelegramBotClient,
        *,
        allowed_users: set[int] | None = None,
        default_receiver: str = "whatsapp",
    ):
        self.store = store
        self.client = client
        self.allowed_users = set(allowed_users or ())
        self.default_receiver = default_receiver

    def _deliver_export(
        self,
        chat_id: int | str,
        export: ExportRecord,
        *,
        prefix: str = "",
        reply_to: int | None = None,
    ):
        if export.publish_result:
            note = f"{prefix}{export.title} ({export.sticker_count} stickers) published to {export.receiver}:\n{export.publish_result}"
            self.client.send_message(chat_id, note, reply_to=reply_to)
            return

        if not export.files:
            self.client.send_message(chat_id, f"{prefix}Export completed, but no downloadable files were created.", reply_to=reply_to)
            return

        total = len(export.files)
        for index, file in enumerate(export.files, 1):
            data = file.path.read_bytes()
            if len(data) > MAX_BOT_UPLOAD_BYTES:
                self.client.send_message(
                    chat_id,
                    f"{file.download_name} is {len(data) // (1024 * 1024)} MB, which exceeds Telegram's 50 MB bot upload limit.",
                    reply_to=reply_to,
                )
                continue
            if export.receiver == "whatsapp":
                part_note = f"Part {index}/{total} · " if total > 1 else ""
                caption = (
                    f"{prefix}{export.title} ({part_note}{export.sticker_count} stickers total)\n"
                    f"Open in Sticker Maker Studio (iOS) or Sticker Maker (Android) → Add to WhatsApp."
                )
            else:
                part_note = f" ({index}/{total})" if total > 1 else ""
                caption = f"{prefix}{export.title}{part_note} — {export.receiver} export ({export.sticker_count} stickers)."
            self.client.send_document(
                chat_id,
                file.download_name,
                data,
                caption=caption,
                reply_to=reply_to if index == 1 else None,
            )

    def handle_update(self, update: dict):
        message = update.get("message")
        if not isinstance(message, dict):
            return
        chat = message.get("chat")
        sender = message.get("from")
        if not isinstance(chat, dict) or "id" not in chat:
            return
        chat_id = chat["id"]
        message_id = message.get("message_id")
        user_id = sender.get("id") if isinstance(sender, dict) else None
        if self.allowed_users and user_id not in self.allowed_users:
            self.client.send_message(chat_id, "This Sticker Fiesta bot is restricted to authorized users.", reply_to=message_id)
            return

        try:
            sticker = message.get("sticker")
            if isinstance(sticker, dict):
                set_name = sticker.get("set_name")
                if not isinstance(set_name, str) or not set_name.strip():
                    self.client.send_message(
                        chat_id,
                        "That sticker is not attached to a Telegram sticker set. Send a sticker from a named pack or paste a t.me/addstickers/ link.",
                        reply_to=message_id,
                    )
                    return
                self._handle_export(chat_id, "telegram", set_name.strip(), self.default_receiver, "", reply_to=message_id)
                return

            body = message.get("text")
            if not isinstance(body, str) or not body.strip():
                return
            text_body = body.strip()
            if text_body.startswith("/"):
                self._handle_command(chat_id, text_body, message, reply_to=message_id)
            else:
                source, ref = registry.detect_source(text_body)
                self._handle_export(chat_id, source, ref, self.default_receiver, "", reply_to=message_id)
        except (TransferError, OSError) as error:
            reason = error.strerror if isinstance(error, OSError) else str(error)
            self.client.send_message(chat_id, f"Could not complete request: {reason or 'error'}", reply_to=message_id)

    def _handle_command(self, chat_id: int | str, text_body: str, message: dict, *, reply_to: int | None):
        parts = text_body.split()
        command = parts[0].split("@", 1)[0].lower()
        args = parts[1:]

        if command in {"/start", "/help"}:
            self.client.send_message(chat_id, HELP_TEXT, reply_to=reply_to)
            return
        if command == "/providers":
            self.client.send_message(chat_id, format_providers_list(), reply_to=reply_to)
            return
        if command in {"/export", "/to"}:
            self._cmd_export(chat_id, args, message, reply_to=reply_to)
            return
        if command == "/track":
            self._cmd_track(chat_id, args, message, reply_to=reply_to)
            return
        if command == "/list":
            self._cmd_list(chat_id, reply_to=reply_to)
            return
        if command == "/sync":
            self._cmd_sync(chat_id, reply_to=reply_to)
            return
        if command == "/untrack":
            self._cmd_untrack(chat_id, args, reply_to=reply_to)
            return
        self.client.send_message(chat_id, "Unknown command. Send /help to see available commands.", reply_to=reply_to)

    def _handle_export(
        self,
        chat_id: int | str,
        source: str,
        reference: str,
        receiver: str,
        target: str,
        *,
        reply_to: int | None,
    ):
        self.client.send_message(chat_id, f"Converting {reference} for {receiver}…", reply_to=reply_to)
        export = self.store.convert_and_store(
            source, reference, receiver, target=target, generate_previews=False,
        )
        self._deliver_export(chat_id, export, reply_to=reply_to)

    def _cmd_export(self, chat_id: int | str, args: list[str], message: dict, *, reply_to: int | None):
        if not args:
            self.client.send_message(
                chat_id,
                "Usage: /export <provider> [link_or_set] [target]\n"
                "Example: /export signal https://t.me/addstickers/HotCherry\n"
                "Or reply to any sticker with: /export signal",
                reply_to=reply_to,
            )
            return
        receiver = args[0].lower()
        if not _is_valid_receiver(receiver):
            self.client.send_message(
                chat_id,
                f"Unknown provider '{receiver}'. Send /providers to see all supported receivers.",
                reply_to=reply_to,
            )
            return
        provider = registry.PROVIDERS[receiver]
        replied_set = _reply_sticker_set(message)
        remaining = args[1:]
        if not remaining and replied_set:
            source, reference, target = "telegram", replied_set, ""
        elif len(remaining) == 1 and replied_set and provider.publish is not None:
            source, reference, target = "telegram", replied_set, remaining[0]
        elif remaining:
            source, reference = registry.detect_source(remaining[0])
            target = " ".join(remaining[1:]).strip()
        else:
            self.client.send_message(
                chat_id,
                f"Provide a sticker pack link/short name or reply to a sticker: /export {receiver} <link>",
                reply_to=reply_to,
            )
            return
        self._handle_export(chat_id, source, reference, receiver, target, reply_to=reply_to)

    def _cmd_track(self, chat_id: int | str, args: list[str], message: dict, *, reply_to: int | None):
        replied_set = _reply_sticker_set(message)
        if not args and not replied_set:
            self.client.send_message(
                chat_id,
                "Usage: /track <link_or_set> [provider] [target]\n"
                "Or reply to any sticker with /track [provider] [target].",
                reply_to=reply_to,
            )
            return
        if replied_set and (not args or _is_valid_receiver(args[0].lower())):
            source, reference = "telegram", replied_set
            receiver = args[0].lower() if args else self.default_receiver
            target = " ".join(args[1:]).strip() if len(args) > 1 else ""
        else:
            source, reference = registry.detect_source(args[0])
            receiver = args[1].lower() if len(args) > 1 else self.default_receiver
            target = " ".join(args[2:]).strip() if len(args) > 2 else ""

        if not _is_valid_receiver(receiver):
            self.client.send_message(chat_id, f"Unknown provider '{receiver}'. Send /providers to list options.", reply_to=reply_to)
            return

        tracked = self.store.add_tracked(source, reference, receiver, target=target, chat_id=str(chat_id))
        self.client.send_message(
            chat_id,
            f"Tracking #{tracked.id}: {reference} → {receiver}. Checking now…",
            reply_to=reply_to,
        )
        result = self.store.sync_tracked(tracked.id, generate_previews=False)
        if result.error:
            self.client.send_message(chat_id, f"Initial sync failed: {result.error}", reply_to=reply_to)
        elif result.export:
            self._deliver_export(chat_id, result.export, prefix=f"[Tracked #{tracked.id}] ", reply_to=reply_to)

    def _cmd_list(self, chat_id: int | str, *, reply_to: int | None):
        items = self.store.list_tracked(chat_id=str(chat_id))
        if not items:
            self.client.send_message(
                chat_id,
                "No packs are tracked in this chat yet. Send /track <link> or reply to a sticker with /track.",
                reply_to=reply_to,
            )
            return
        lines = ["Tracked packs in this chat:"]
        for item in items:
            label = item.title or item.reference
            target_note = f" ({item.target})" if item.target else ""
            err_note = f" — Error: {item.last_error}" if item.last_error else ""
            lines.append(f"• #{item.id}: {label} [{item.source} → {item.receiver}{target_note}] ({item.sticker_count} stickers){err_note}")
        self.client.send_message(chat_id, "\n".join(lines), reply_to=reply_to)

    def _cmd_sync(self, chat_id: int | str, *, reply_to: int | None):
        items = self.store.list_tracked(chat_id=str(chat_id))
        if not items:
            self.client.send_message(chat_id, "No tracked packs to sync.", reply_to=reply_to)
            return
        results = self.store.sync_all(chat_id=str(chat_id), generate_previews=False)
        updated = 0
        errors = 0
        for result in results:
            if result.error:
                errors += 1
                self.client.send_message(chat_id, f"#{result.tracked.id} ({result.tracked.reference}) failed: {result.error}")
            elif result.changed and result.export:
                updated += 1
                self._deliver_export(chat_id, result.export, prefix=f"[Updated #{result.tracked.id}] ")
        summary = f"Checked {len(results)} tracked pack(s): {updated} updated"
        if errors:
            summary += f", {errors} failed"
        self.client.send_message(chat_id, summary + ".", reply_to=reply_to)

    def _cmd_untrack(self, chat_id: int | str, args: list[str], *, reply_to: int | None):
        if not args or not args[0].lstrip("#").isdigit():
            self.client.send_message(chat_id, "Usage: /untrack <id> (see IDs with /list)", reply_to=reply_to)
            return
        tracked_id = int(args[0].lstrip("#"))
        removed = self.store.remove_tracked(tracked_id, chat_id=str(chat_id))
        if removed:
            self.client.send_message(chat_id, f"Stopped tracking pack #{tracked_id}.", reply_to=reply_to)
        else:
            self.client.send_message(chat_id, f"Tracked pack #{tracked_id} was not found in this chat.", reply_to=reply_to)

    def check_all_and_notify(self) -> list[SyncResult]:
        """Run a scheduled sync across all bot-tracked packs and push updates to their chats."""
        results = []
        for item in self.store.list_tracked():
            if not item.chat_id:
                continue
            result = self.store.sync_tracked(item.id, generate_previews=False)
            results.append(result)
            if result.changed and result.export:
                try:
                    self._deliver_export(
                        int(item.chat_id) if item.chat_id.lstrip("-").isdigit() else item.chat_id,
                        result.export,
                        prefix=f"[Auto-update #{item.id}] ",
                    )
                except (TransferError, OSError):
                    LOG.warning("Could not deliver auto-update for tracked pack #%d", item.id)
        return results

    def poll_once(self, *, timeout: int = POLL_TIMEOUT_SECONDS) -> int:
        offset = int(self.store.get_state("telegram_update_offset", "0") or "0")
        updates = self.client.get_updates(offset=offset, timeout=timeout)
        processed = 0
        for update in updates:
            update_id = update.get("update_id")
            if isinstance(update_id, int):
                self.store.set_state("telegram_update_offset", str(update_id + 1))
            self.handle_update(update)
            processed += 1
        return processed


def start_bot_threads(
    store: FiestaStore,
    *,
    allowed_users: set[int] | None = None,
    check_interval_minutes: float = 60.0,
    stop_event: threading.Event,
) -> tuple[StickerFiestaBot, list[threading.Thread]]:
    """Launch background polling and periodic sync threads for the Telegram bot."""
    token = telegram._token()
    client = TelegramBotClient(token)
    bot = StickerFiestaBot(store, client, allowed_users=allowed_users)

    def poll_loop():
        while not stop_event.is_set():
            try:
                bot.poll_once(timeout=min(POLL_TIMEOUT_SECONDS, 10))
            except (TransferError, OSError) as error:
                LOG.warning("Telegram poll failed: %s", error)
                stop_event.wait(5)

    threads = [threading.Thread(target=poll_loop, name="telegram-bot-poll", daemon=True)]
    if check_interval_minutes > 0:
        def sync_loop():
            interval_seconds = max(60.0, check_interval_minutes * 60.0)
            while not stop_event.wait(interval_seconds):
                try:
                    bot.check_all_and_notify()
                except Exception:
                    LOG.warning("Scheduled Telegram bot sync failed.", exc_info=True)
        threads.append(threading.Thread(target=sync_loop, name="telegram-bot-sync", daemon=True))

    for thread in threads:
        thread.start()
    return bot, threads


def serve(
    data_dir: Path,
    *,
    allowed_users_raw: str | None = None,
    check_interval_minutes: float = 60.0,
) -> int:
    """Run the Telegram bot in the foreground until interrupted."""
    allowed = parse_allowed_users(allowed_users_raw if allowed_users_raw is not None else os.environ.get("TELEGRAM_ALLOWED_USERS"))
    store = FiestaStore(data_dir)
    stop_event = threading.Event()
    bot, threads = start_bot_threads(
        store,
        allowed_users=allowed,
        check_interval_minutes=check_interval_minutes,
        stop_event=stop_event,
    )
    me = bot.client.call("getMe", method="GET")
    username = me.get("username", "bot") if isinstance(me, dict) else "bot"
    print(f"Sticker Fiesta Telegram bot listening as @{username}", flush=True)

    previous_sigterm = os_signal.getsignal(os_signal.SIGTERM)

    def _stop(*_args):
        stop_event.set()

    os_signal.signal(os_signal.SIGTERM, _stop)
    try:
        while not stop_event.is_set():
            time.sleep(0.5)
        return 0
    except KeyboardInterrupt:
        stop_event.set()
        return 130
    finally:
        stop_event.set()
        os_signal.signal(os_signal.SIGTERM, previous_sigterm)
        for thread in threads:
            thread.join(timeout=2)
