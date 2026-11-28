"""Shared provider registry and transfer helpers."""

from collections.abc import Callable
from dataclasses import dataclass, replace
from functools import partial
import hashlib
import os
from pathlib import Path

from . import archives, discord, giphy, matrix, receivers, signal, slack, teams, telegram, whatsapp
from . import whatsapp_business, whatsapp_desktop
from .model import Pack, TransferError
from .transfer import Delivery, deliver


@dataclass(frozen=True)
class Provider:
    source: str
    destination: str
    read: Callable
    write: Callable | None = None
    publish: Callable | None = None


@dataclass(frozen=True)
class ReceiverInfo:
    id: str
    label: str
    category: str  # "whatsapp", "download", "publish"
    description: str
    target_hint: str = ""
    env_vars: tuple[str, ...] = ()


def local_handoff(profile, label):
    return Provider("Local artwork or creator archive", label, archives.read,
                    partial(receivers.assets, receiver=profile))


PROVIDERS = {
    "files": Provider("Local folder, image or pack archive", "Portable ZIP", archives.read, archives.write),
    "mobile": Provider("Use the original provider or archive", "Sticker Fiesta Android and iOS pack file", archives.read,
                       receivers.mobile),
    "telegram": Provider("Bot API sticker set", "Bot API new regular set", telegram.read, publish=telegram.write),
    "telegram-update": Provider("Bot API sticker set", "Update an existing bot-managed regular set",
                                telegram.read, publish=telegram.update),
    "whatsapp": Provider("Catalog link, creator archive or chat export", "WhatsApp .wastickers pack(s)",
                         whatsapp.read, receivers.whatsapp),
    "whatsapp-business": Provider("Received webhook JSON or media ID", "Unavailable", whatsapp_business.read),
    "whatsapp-desktop": Provider("Selected WhatsApp for macOS snapshot pack", "Unavailable", whatsapp_desktop.read),
    "discord": Provider("Server sticker API", "Server stickers, uploaded individually", discord.read, publish=discord.write),
    "signal": Provider("Signal share link", "Signal Desktop creator bundle", signal.read, receivers.signal),
    "matrix": Provider("Matrix room image pack", "Matrix room image pack", matrix.read, publish=matrix.write),
    "line": Provider("Local artwork or LINE creator ZIP", "LINE Creators Market static ZIP",
                     archives.read_line, receivers.line),
    "line-animated": Provider("Local artwork or LINE creator ZIP", "LINE Creators Market APNG ZIP",
                              archives.read_line, receivers.line_animated),
    "imessage": Provider("Local artwork or creator archive", "Xcode Messages sticker catalog", archives.read, receivers.imessage),
    "slack": Provider("Workspace custom emoji API", "Individual custom emoji artwork", slack.read,
                      partial(receivers.assets, receiver="slack")),
    "slack-api": Provider("Workspace custom emoji API", "Enterprise custom emoji from hosted files",
                          slack.read, publish=slack.write),
    "viber": local_handoff("viber", "Manual pack artwork"),
    "kakao": local_handoff("kakao", "Creator submission artwork"),
    "wechat": local_handoff("wechat", "Creator submission artwork"),
    "teams": local_handoff("teams", "Individual custom emoji artwork"),
    "teams-api": Provider("Graph beta custom emoji by name", "Graph beta custom emoji, uploaded individually",
                          teams.read, publish=teams.write),
    "snapchat": local_handoff("snapchat", "Individual sticker artwork"),
    "instagram": local_handoff("instagram", "Individual Cutout source artwork"),
    "tiktok": local_handoff("tiktok", "Individual direct-message sticker artwork"),
    "google-messages": local_handoff("google-messages", "Individual Photomoji source artwork"),
    "giphy": local_handoff("giphy", "Individual GIF upload artwork"),
    "giphy-api": Provider("Local artwork or creator archive", "Individual GIPHY GIF uploads",
                          archives.read, publish=giphy.write),
}


RECEIVER_CATALOG = (
    ReceiverInfo("whatsapp", "WhatsApp (.wastickers)", "whatsapp",
                 "Pack files split into ≤30 stickers per part. Open in Sticker Maker Studio (iOS) or Sticker Maker (Android)."),
    ReceiverInfo("signal", "Signal (Creator ZIP)", "download",
                 "Ordered PNG/APNG bundle with cover and pack.json for Signal Desktop."),
    ReceiverInfo("imessage", "Apple Messages (Xcode Catalog)", "download",
                 "Ordered .xcstickers catalog ready to drop into an iMessage extension."),
    ReceiverInfo("line", "LINE Static (Creators Market ZIP)", "download",
                 "Static PNG bundle for LINE Creators Market (8, 16, 24, 32, or 40 stickers)."),
    ReceiverInfo("line-animated", "LINE Animated (APNG ZIP)", "download",
                 "Animated APNG bundle for LINE Creators Market (8, 16, or 24 stickers)."),
    ReceiverInfo("viber", "Viber (Artwork ZIP)", "download",
                 "Static 490×490 PNG artwork grouped in batches of 24."),
    ReceiverInfo("kakao", "KakaoTalk (Artwork ZIP)", "download",
                 "360×360 PNG artwork for Kakao Emoticon Studio."),
    ReceiverInfo("wechat", "WeChat / Weixin (Artwork ZIP)", "download",
                 "240×240 PNG artwork in batches of 24 for Weixin Sticker Open Platform."),
    ReceiverInfo("slack", "Slack (Emoji Artwork ZIP)", "download",
                 "128×128 PNG/GIF custom emoji artwork for workspace upload."),
    ReceiverInfo("teams", "Microsoft Teams (Emoji Artwork ZIP)", "download",
                 "128×128 PNG/GIF custom emoji artwork for Teams."),
    ReceiverInfo("snapchat", "Snapchat (Sticker Artwork ZIP)", "download",
                 "512×512 static PNGs for Snapchat Scissors / Creative Kit."),
    ReceiverInfo("instagram", "Instagram (Cutout Artwork ZIP)", "download",
                 "512×512 static PNGs for Instagram Stories & Reels Cutouts."),
    ReceiverInfo("tiktok", "TikTok (Sticker Artwork ZIP)", "download",
                 "512×512 PNG/GIF artwork for TikTok DM custom stickers."),
    ReceiverInfo("google-messages", "Google Messages (Photomoji ZIP)", "download",
                 "512×512 static PNGs for Google Messages Photomoji."),
    ReceiverInfo("giphy", "GIPHY (Upload Artwork ZIP)", "download",
                 "512×512 GIF artwork ready for GIPHY upload."),
    ReceiverInfo("files", "Portable Backup (ZIP)", "download",
                 "Original artwork, cover, and full JSON manifest."),
    ReceiverInfo("discord", "Discord (Publish to Server)", "publish",
                 "Uploads custom stickers directly to a Discord server via Bot API.",
                 target_hint="SERVER_ID", env_vars=("DISCORD_BOT_TOKEN",)),
    ReceiverInfo("matrix", "Matrix (Publish Room Pack)", "publish",
                 "Publishes or updates a Matrix v1.19 room image pack.",
                 target_hint="!room:example.org#pack-key",
                 env_vars=("MATRIX_HOMESERVER", "MATRIX_ACCESS_TOKEN")),
    ReceiverInfo("telegram", "Telegram (Create New Set)", "publish",
                 "Creates a new bot-managed Telegram sticker set.",
                 target_hint="OWNER_ID/pack_by_bot", env_vars=("TELEGRAM_BOT_TOKEN",)),
    ReceiverInfo("telegram-update", "Telegram (Update Existing Set)", "publish",
                 "Reconciles membership, order, emoji, and title on an existing bot-managed set.",
                 target_hint="OWNER_ID/pack_by_bot", env_vars=("TELEGRAM_BOT_TOKEN",)),
    ReceiverInfo("slack-api", "Slack Enterprise (Admin API)", "publish",
                 "Publishes hosted custom emoji via Slack Enterprise admin.emoji.add.",
                 target_hint="https://art.example.com/my-pack", env_vars=("SLACK_ADMIN_TOKEN",)),
    ReceiverInfo("teams-api", "Microsoft Teams (Graph Beta API)", "publish",
                 "Creates tenant custom emoji via Microsoft Graph beta.",
                 target_hint="emoji_prefix", env_vars=("TEAMS_GRAPH_ACCESS_TOKEN",)),
    ReceiverInfo("giphy-api", "GIPHY (Direct Upload API)", "publish",
                 "Uploads animated stickers individually to GIPHY.",
                 target_hint="tag1,tag2 (or - for none)", env_vars=("GIPHY_API_KEY",)),
)

SOURCE_CATALOG = (
    {"id": "telegram", "label": "Telegram", "hint": "https://t.me/addstickers/HotCherry or short name",
     "env_vars": ("TELEGRAM_BOT_TOKEN",)},
    {"id": "signal", "label": "Signal", "hint": "https://signal.art/addstickers/#pack_id=...&pack_key=...",
     "env_vars": ()},
    {"id": "whatsapp", "label": "WhatsApp Public Pack", "hint": "https://wa.me/stickerpack/PACK_ID",
     "env_vars": ()},
    {"id": "discord", "label": "Discord Server", "hint": "SERVER_ID or SERVER_ID/STICKER_ID,STICKER_ID",
     "env_vars": ("DISCORD_BOT_TOKEN",)},
    {"id": "matrix", "label": "Matrix Room Pack", "hint": "matrix:!room:example.org#pack-key",
     "env_vars": ("MATRIX_HOMESERVER", "MATRIX_ACCESS_TOKEN")},
    {"id": "slack", "label": "Slack Workspace Emoji", "hint": "emoji1,emoji2 or all",
     "env_vars": ("SLACK_BOT_TOKEN",)},
    {"id": "teams-api", "label": "Microsoft Teams Emoji", "hint": "emoji1,emoji2",
     "env_vars": ("TEAMS_GRAPH_ACCESS_TOKEN",)},
)

KNOWN_ENV_VARS = (
    "TELEGRAM_BOT_TOKEN",
    "DISCORD_BOT_TOKEN",
    "MATRIX_HOMESERVER",
    "MATRIX_ACCESS_TOKEN",
    "SLACK_BOT_TOKEN",
    "SLACK_ADMIN_TOKEN",
    "TEAMS_GRAPH_ACCESS_TOKEN",
    "GIPHY_API_KEY",
)


def env_status() -> dict[str, bool]:
    """Return boolean availability for configured provider credentials without exposing values."""
    return {name: bool(os.environ.get(name, "").strip()) for name in KNOWN_ENV_VARS}


def detect_source(reference: str) -> tuple[str, str]:
    """Infer a source provider from a pasted URL or Telegram short name."""
    value = reference.strip()
    lower = value.lower()
    if not value:
        raise TransferError("Enter a sticker pack link or short name.")
    if "signal.art/addstickers" in lower:
        return "signal", value
    if "wa.me/stickerpack/" in lower or "api.whatsapp.com/stickerpack/" in lower:
        return "whatsapp", value
    if lower.startswith("matrix:"):
        return "matrix", value
    if "t.me/addstickers/" in lower or "t.me/addemoji/" in lower or "telegram.me/" in lower:
        return "telegram", value
    if value.isdigit() or ("/" in value and value.split("/", 1)[0].isdigit()):
        return "discord", value
    return "telegram", value


def read_pack(source_name: str, reference: str, *, title: str = "") -> Pack:
    if source_name not in PROVIDERS or source_name == "mobile":
        raise TransferError(f"Unsupported source provider: {source_name}")
    pack = PROVIDERS[source_name].read(reference)
    if title.strip():
        pack = replace(pack, title=title.strip())
    return pack


def execute_transfer(
    pack: Pack,
    source_name: str,
    reference: str,
    receiver_name: str,
    *,
    output_dir: Path,
    target: str = "",
) -> tuple[Delivery | None, str | None]:
    """Run either a file-based delivery or an API publish for a loaded Pack."""
    if receiver_name not in PROVIDERS:
        raise TransferError(f"Unsupported destination provider: {receiver_name}")
    receiver = PROVIDERS[receiver_name]
    if receiver.publish is not None:
        if not target.strip():
            raise TransferError(f"Receiver '{receiver_name}' requires a destination target.")
        return None, receiver.publish(pack, target.strip())
    if receiver.write is None:
        raise TransferError(f"Provider '{receiver_name}' does not support receiving packs.")
    variant = ""
    write = receiver.write
    if receiver_name == "mobile":
        if source_name in {"whatsapp", "whatsapp-business"} and pack.source.startswith("https://wa.me/stickerpack/"):
            identity = f"whatsapp\0{pack.source}"
        else:
            identity = f"{source_name}\0{reference}"
        variant = hashlib.sha256(identity.encode()).hexdigest()
        write = partial(write, identity=variant)
    delivery = deliver(pack, receiver_name, output_dir, write, variant=variant)
    return delivery, None
