"""Convert incoming WhatsApp Business messages and return private download links."""

import hashlib
import json
import logging
import os
import re
import secrets
import shutil
import sqlite3
import threading
import time
from concurrent.futures import Future
from contextlib import closing, contextmanager
from dataclasses import dataclass
from http.server import ThreadingHTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.parse import urlsplit

from . import http, receivers, whatsapp, whatsapp_business, whatsapp_webhook
from .model import MAX_PACK_BYTES, Pack, Sticker, TransferError, text


MESSAGE_TTL = 24 * 60 * 60
DEDUPE_TTL = 8 * MESSAGE_TTL
DOWNLOAD_TTL = 60 * 60
SEND_DELAYS = (5, 30, 120)
MAX_PENDING = 1000
MAX_JOBS = 20_000
MAX_COLLECTIONS = 1000
MAX_COLLECTION_STICKERS = 120
MAX_DOWNLOAD_BYTES = 512 * 1024 * 1024
MAX_DOWNLOADS = 1024
MAX_WEBHOOK_BYTES = 3 * 1024 * 1024
FILE_NAME = "pack.stickerfiesta"
MIME_TYPE = "application/vnd.stickerfiesta.pack+json"
DOWNLOAD_TOKEN = re.compile(r"[A-Za-z0-9_-]{43}")
PHONE = re.compile(r"[0-9]{1,15}")
GRAPH_ID = re.compile(r"[0-9]{1,30}")
BSUID = re.compile(r"[A-Z]{2}\.[A-Za-z0-9]{1,128}")
COMMAND = re.compile(r"/?(collect|finish|cancel|help)(?:\s+(.+))?", re.IGNORECASE)
HELP = (
    "Send a public WhatsApp sticker pack link or one sticker. "
    "To make a pack from multiple stickers, send collect, send the stickers, then send finish. "
    "You can name the pack with collect followed by its title. Send cancel to discard a collection."
)
LOG = logging.getLogger(__name__)


class CapacityExceeded(Exception):
    pass


class RateLimited(TransferError):
    def __init__(self, delay):
        super().__init__("WhatsApp asked the bot to slow down.")
        self.delay = delay


def is_match(pattern, value):
    return isinstance(value, str) and pattern.fullmatch(value) is not None


def normalized_message(message, now):
    if not isinstance(message, dict) or message.get("group_id") or message.get("recipient_type") == "group":
        return None
    sender = message.get("from_user_id")
    if not is_match(BSUID, sender):
        sender = message.get("from")
        if not is_match(PHONE, sender):
            return None
    message_id = message.get("id")
    if not isinstance(message_id, str) or not message_id.isascii() or not 1 <= len(message_id) <= 512:
        return None
    timestamp = message.get("timestamp")
    if not isinstance(timestamp, str) or not re.fullmatch(r"[0-9]{1,10}", timestamp):
        return None
    received = int(timestamp)
    if received > now + 300 or received + MESSAGE_TTL <= now:
        return None
    kind = message.get("type")
    if kind == "text":
        metadata = message.get("text")
        content = metadata.get("body") if isinstance(metadata, dict) else None
        if not isinstance(content, str) or len(content) > 4096:
            return None
        content = content.strip()
        try:
            content = {"kind": "link", "value": whatsapp.parse_link(content)}
        except TransferError:
            command = COMMAND.fullmatch(content)
            if not command:
                return None
            kind, argument = command.groups()
            kind = kind.lower()
            if argument is not None:
                if kind != "collect":
                    return None
                try:
                    argument = text(argument.strip(), "pack title", maximum=128)
                except TransferError:
                    kind, argument = "bad_title", None
            content = {"kind": kind, "value": argument}
    elif kind == "sticker":
        metadata = message.get("sticker")
        if not isinstance(metadata, dict) or not is_match(GRAPH_ID, metadata.get("id")):
            return None
        sticker = {"id": metadata["id"]}
        for name in ("sha256", "mime_type"):
            value = metadata.get(name)
            if isinstance(value, str) and value.isascii() and len(value) <= 128:
                sticker[name] = value
        content = {"kind": "sticker", "value": sticker}
    else:
        return None
    return (hashlib.sha256(message_id.encode()).hexdigest(), sender, min(now, received) + MESSAGE_TTL,
            json.dumps(content, ensure_ascii=True, separators=(",", ":")))


def inbound_jobs(body, phone_number_id, now):
    try:
        payload = json.loads(body)
        if payload.get("object") != "whatsapp_business_account":
            return []
        jobs = []
        for entry in payload.get("entry", []):
            for change in entry.get("changes", []):
                if change.get("field") != "messages":
                    continue
                value = change.get("value", {})
                if value.get("metadata", {}).get("phone_number_id") != phone_number_id or value.get("group_id"):
                    continue
                for message in value.get("messages", []):
                    job = normalized_message(message, now)
                    if job is not None:
                        jobs.append(job)
        return jobs
    except (ValueError, TypeError, AttributeError, RecursionError):
        raise TransferError("Invalid WhatsApp webhook payload.") from None


@dataclass(frozen=True)
class Download:
    token: str
    size: int
    expires: int


@dataclass(frozen=True)
class Collection:
    title: str
    stickers: tuple[dict, ...]


class Store:
    def __init__(self, directory, phone_number_id):
        self.directory = directory
        self.phone_number_id = phone_number_id
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        if os.name == "posix" and directory.stat().st_mode & 0o077:
            raise TransferError("The WhatsApp bot state directory must be private (mode 0700).")
        self.downloads = directory / "downloads"
        self.downloads.mkdir(mode=0o700, exist_ok=True)
        self.database = directory / "bot.sqlite3"
        with self.connect() as db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS settings (phone_number_id TEXT PRIMARY KEY);
                CREATE TABLE IF NOT EXISTS jobs (
                    sequence INTEGER PRIMARY KEY,
                    key TEXT NOT NULL UNIQUE,
                    created INTEGER NOT NULL,
                    sender TEXT,
                    deadline INTEGER,
                    content TEXT,
                    stage TEXT NOT NULL,
                    next_try INTEGER,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    reply TEXT,
                    download TEXT
                );
                CREATE INDEX IF NOT EXISTS jobs_by_sender ON jobs(sender, sequence) WHERE sender IS NOT NULL;
                CREATE TABLE IF NOT EXISTS collections (
                    sender TEXT PRIMARY KEY, title TEXT NOT NULL, stickers TEXT NOT NULL, expires INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS downloads (
                    token TEXT PRIMARY KEY, size INTEGER NOT NULL, expires INTEGER NOT NULL
                );
            """)
            db.execute("BEGIN IMMEDIATE")
            stored = db.execute("SELECT phone_number_id FROM settings").fetchone()
            if stored is None:
                db.execute("INSERT INTO settings VALUES (?)", (phone_number_id,))
            elif stored[0] != phone_number_id:
                raise TransferError("Use a separate WhatsApp bot inbox for each business phone number.")

    @contextmanager
    def connect(self):
        with closing(sqlite3.connect(self.database, timeout=0.75)) as db, db:
            db.row_factory = sqlite3.Row
            db.execute("PRAGMA secure_delete = ON")
            yield db

    @contextmanager
    def worker_lock(self):
        # This lock has its own database so it never blocks webhook transactions.
        with closing(sqlite3.connect(self.directory / "worker.lock", timeout=0)) as db:
            try:
                db.execute("BEGIN EXCLUSIVE")
            except sqlite3.OperationalError:
                raise TransferError("The WhatsApp bot inbox already has a worker or cannot be locked.") from None
            yield

    def recover(self):
        with self.connect() as db:
            self.complete(db, "stage = 'sending' AND attempts > ?", (len(SEND_DELAYS),))
            db.execute("UPDATE jobs SET stage = 'ready' WHERE stage = 'sending'")
            known = {row[0] for row in db.execute("SELECT token FROM downloads")}
        for path in self.downloads.iterdir():
            if DOWNLOAD_TOKEN.fullmatch(path.name) and path.name not in known:
                path.unlink(missing_ok=True)
        for path in self.directory.glob("render-*"):
            if path.is_dir() and not path.is_symlink():
                shutil.rmtree(path)

    def enqueue(self, jobs, now):
        if not jobs:
            return
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            pending = db.execute("SELECT COUNT(*) FROM jobs WHERE sender IS NOT NULL").fetchone()[0]
            total = db.execute("SELECT COUNT(*) FROM jobs").fetchone()[0]
            for key, sender, deadline, content in jobs:
                added = db.execute("""
                    INSERT INTO jobs (key, created, sender, deadline, content, stage, next_try)
                    VALUES (?, ?, ?, ?, ?, 'queued', ?)
                    ON CONFLICT(key) DO NOTHING
                """, (key, now, sender, deadline, content, now)).rowcount
                pending += added
                total += added
                if added and (pending > MAX_PENDING or total > MAX_JOBS):
                    raise CapacityExceeded

    def next_job(self, now):
        with self.connect() as db:
            return db.execute("""
                SELECT jobs.*, downloads.expires AS download_expires
                FROM jobs LEFT JOIN downloads ON jobs.download = downloads.token
                WHERE jobs.stage IN ('queued', 'ready') AND jobs.deadline > ? AND jobs.next_try <= ?
                    AND NOT EXISTS (
                        SELECT 1 FROM jobs AS prior WHERE prior.sender = jobs.sender AND prior.sequence < jobs.sequence
                            AND prior.deadline > ? AND prior.stage IN ('queued', 'ready', 'sending')
                    )
                ORDER BY jobs.sequence LIMIT 1
            """, (now, now, now)).fetchone()

    def collection(self, sender, now):
        with self.connect() as db:
            row = db.execute("SELECT title, stickers FROM collections WHERE sender = ? AND expires > ?",
                             (sender, now)).fetchone()
            return Collection(row["title"], tuple(json.loads(row["stickers"]))) if row else None

    def prepare(self, job, reply, now, *, download=None, collection=None, close_collection=False):
        with self.connect() as db:
            if collection is not None:
                count = db.execute("SELECT COUNT(*) FROM collections WHERE expires > ? AND sender != ?",
                                   (now, job["sender"])).fetchone()[0]
                if count >= MAX_COLLECTIONS:
                    raise CapacityExceeded
                db.execute("""
                    INSERT INTO collections VALUES (?, ?, ?, ?)
                    ON CONFLICT(sender) DO UPDATE SET title=excluded.title, stickers=excluded.stickers,
                        expires=excluded.expires
                """, (job["sender"], collection.title, json.dumps(collection.stickers), now + MESSAGE_TTL))
            if close_collection and download is None:
                db.execute("DELETE FROM collections WHERE sender = ?", (job["sender"],))
            if reply is None:
                self.complete(db, "key = ?", (job["key"],))
                return
            if download:
                db.execute("INSERT INTO downloads VALUES (?, ?, ?)", (download.token, download.size, download.expires))
            db.execute("""
                UPDATE jobs SET stage = 'ready', reply = ?, content = ?, attempts = 0, next_try = ?, download = ?
                WHERE key = ?
            """, (reply, "finish" if download and close_collection else None, now,
                  download.token if download else None, job["key"]))

    def begin_send(self, key, retry_at):
        with self.connect() as db:
            db.execute("UPDATE jobs SET stage = 'sending', attempts = attempts + 1, next_try = ? WHERE key = ?",
                       (retry_at, key))

    def retry(self, job, now, delay, stage):
        with self.connect() as db:
            db.execute("UPDATE jobs SET attempts = attempts + ?, next_try = ?, stage = ? WHERE key = ?",
                       (int(stage == "queued"), now + delay, stage, job["key"]))

    @staticmethod
    def complete(db, predicate, parameters=()):
        db.execute("""
            UPDATE jobs SET stage = 'done', sender = NULL, deadline = NULL, content = NULL,
                reply = NULL, download = NULL, next_try = NULL
        """ + " WHERE " + predicate, parameters)

    def done(self, key, *, close_collection=False):
        with self.connect() as db:
            if close_collection:
                db.execute("DELETE FROM collections WHERE sender = (SELECT sender FROM jobs WHERE key = ?)", (key,))
            self.complete(db, "key = ?", (key,))

    def download_capacity(self, size):
        with self.connect() as db:
            count, used = db.execute("SELECT COUNT(*), COALESCE(SUM(size), 0) FROM downloads").fetchone()
            return count < MAX_DOWNLOADS and used + size <= MAX_DOWNLOAD_BYTES

    def open_download(self, token, now):
        if not DOWNLOAD_TOKEN.fullmatch(token):
            return None
        with self.connect() as db:
            row = db.execute("SELECT 1 FROM downloads WHERE token = ? AND expires > ?", (token, now)).fetchone()
        if row:
            try:
                return (self.downloads / token).open("rb")
            except FileNotFoundError:
                pass
        return None

    def prune(self, now):
        with self.connect() as db:
            self.complete(db, "deadline <= ?", (now,))
            db.execute("DELETE FROM jobs WHERE stage = 'done' AND created <= ?", (now - DEDUPE_TTL,))
            db.execute("DELETE FROM collections WHERE expires <= ?", (now,))
            expired = db.execute("SELECT token FROM downloads WHERE expires <= ?", (now,)).fetchall()
        removed = []
        for (token,) in expired:
            # An in-progress download may briefly prevent removal on some filesystems.
            try:
                (self.downloads / token).unlink(missing_ok=True)
            except OSError:
                continue
            removed.append((token,))
        if removed:
            with self.connect() as db:
                db.executemany("DELETE FROM downloads WHERE token = ?", removed)


class CloudAPI:
    def __init__(self, phone_number_id, version, token):
        self.phone_number_id = phone_number_id
        self.version = version
        self.token = token

    def media(self, sticker):
        return whatsapp_business.media(sticker, phone_number_id=self.phone_number_id,
                                       token=self.token, version=self.version)

    def reply(self, sender, body):
        recipient = {"recipient": sender} if BSUID.fullmatch(sender) else {"to": sender}
        payload = {
            "messaging_product": "whatsapp",
            "recipient_type": "individual",
            **recipient,
            "type": "text",
            "text": {"body": body, "preview_url": False},
        }
        try:
            response = http.json_request(
                f"https://graph.facebook.com/{self.version}/{self.phone_number_id}/messages",
                method="POST", headers={"Authorization": f"Bearer {self.token}"}, payload=payload,
            )
        except http.HTTPStatusError as error:
            if error.status == 429:
                delay = error.retry_after if error.retry_after is not None else 30
                raise RateLimited(delay) from None
            raise
        messages = response.get("messages") if isinstance(response, dict) else None
        if not isinstance(messages, list) or not messages or not isinstance(messages[0], dict) or not messages[0].get("id"):
            raise TransferError("Meta did not confirm the WhatsApp reply.")


class Bot:
    def __init__(self, store, api, public_base_url, *, clock=time.time):
        self.store = store
        self.api = api
        self.public_base_url = public_base_url
        self.clock = clock
        self.next_maintenance = 0

    def accept(self, body):
        now = int(self.clock())
        jobs = inbound_jobs(body, self.store.phone_number_id, now)
        try:
            self.store.enqueue(jobs, now)
        except (CapacityExceeded, sqlite3.Error):
            return 503
        return 200

    def work_once(self):
        now = int(self.clock())
        if now >= self.next_maintenance:
            self.store.prune(now)
            self.next_maintenance = now + 60
        job = self.store.next_job(now)
        if job is None:
            return False
        if job["stage"] == "ready":
            self.send(job, now)
        else:
            self.prepare(job, now)
        return True

    def prepare(self, job, now):
        content = json.loads(job["content"])
        kind, value = content["kind"], content["value"]
        sender = job["sender"]
        pack, fallback = None, False
        try:
            if kind == "link":
                pack = whatsapp.pack_from_catalog(whatsapp.catalog(value))
            elif kind == "sticker":
                collection = self.store.collection(sender, now)
                if collection is not None:
                    if len(collection.stickers) >= MAX_COLLECTION_STICKERS:
                        reply = f"This collection already has {MAX_COLLECTION_STICKERS} stickers. Send finish."
                        self.store.prepare(job, reply, now)
                    else:
                        collection = Collection(collection.title, (*collection.stickers, value))
                        self.store.prepare(job, None, now, collection=collection)
                    return
                sticker = self.load_sticker(value, 1)
                pack = whatsapp.identify_public_pack(sticker.data, sticker.format)
                if pack is None:
                    fallback = True
                    pack = Pack("WhatsApp sticker", "", (sticker,), "whatsapp-business")
            elif kind == "collect":
                if self.store.collection(sender, now) is not None:
                    self.store.prepare(job, "A collection is already open. Send stickers, finish, or cancel.", now)
                    return
                collection = Collection(value or "WhatsApp stickers", ())
                reply = (f"Send up to {MAX_COLLECTION_STICKERS} stickers, then send finish. "
                         "Send cancel to discard them.")
                self.store.prepare(job, reply, now, collection=collection)
                return
            elif kind == "finish":
                collection = self.store.collection(sender, now)
                if not collection or not collection.stickers:
                    self.store.prepare(job, "Send collect to start a collection, then send stickers before finish.", now)
                    return
                pack = self.load_collection(collection)
            elif kind == "cancel":
                self.store.prepare(job, "Collection cleared.", now, close_collection=True)
                return
            else:
                reply = HELP if kind == "help" else "Use collect followed by a pack title up to 128 characters."
                self.store.prepare(job, reply, now)
                return

            self.publish(job, pack, fallback, close_collection=(kind == "finish"))
        except CapacityExceeded:
            self.store.prepare(job, "The bot is at capacity. Please try again later.", int(self.clock()))
        except (TransferError, OSError, ValueError, TypeError, KeyError):
            now = int(self.clock())
            if job["attempts"] < 2:
                self.store.retry(job, now, (5, 30)[job["attempts"]], "queued")
            else:
                if kind == "link":
                    reply = "I couldn't import this WhatsApp pack. Check that the link opens a public pack."
                elif kind == "finish":
                    reply = "I couldn't import the collection. Send finish to retry, or cancel and start again."
                else:
                    reply = "I couldn't import this sticker. Send it again, or share a public pack link."
                self.store.prepare(job, reply, now)

    def load_sticker(self, sticker, index):
        data, fmt = self.api.media(sticker)
        return Sticker(f"Sticker {index}", data, fmt)

    def load_collection(self, collection):
        stickers = []
        total = 0
        for index, metadata in enumerate(collection.stickers, 1):
            sticker = self.load_sticker(metadata, index)
            total += len(sticker.data)
            if total > MAX_PACK_BYTES:
                raise TransferError("The WhatsApp collection exceeds 128 MiB.")
            stickers.append(sticker)
        return Pack(collection.title, "", tuple(stickers), "whatsapp-business")

    def publish(self, job, pack, fallback, *, close_collection):
        if pack.source.startswith("https://wa.me/stickerpack/"):
            identity = hashlib.sha256(f"whatsapp\0{pack.source}".encode()).hexdigest()
        else:
            digest = hashlib.sha256(f"whatsapp-business\0{pack.title}\0".encode())
            for sticker in pack.stickers:
                digest.update(hashlib.sha256(sticker.data).digest())
            identity = digest.hexdigest()
        with TemporaryDirectory(prefix="render-", dir=self.store.directory) as work:
            receivers.mobile(pack, Path(work), identity=identity)
            output = Path(work) / FILE_NAME
            size = output.stat().st_size
            if not self.store.download_capacity(size):
                raise CapacityExceeded
            now = int(self.clock())
            if now >= job["deadline"]:
                self.store.done(job["key"])
                return
            download = Download(secrets.token_urlsafe(32), size, now + DOWNLOAD_TTL)
            destination = self.store.downloads / download.token
            os.replace(output, destination)
            message = "Open this download in Sticker Fiesta. The link expires one hour after creation.\n"
            if fallback:
                message = ("I could access only this sticker. Send a public pack link for the full pack, "
                           "or use collect to make a pack from several stickers.\n") + message
            message += f"{self.public_base_url}/download/{download.token}/{FILE_NAME}"
            try:
                self.store.prepare(job, message, now, download=download, close_collection=close_collection)
            except Exception:
                destination.unlink(missing_ok=True)
                raise

    def send(self, job, now):
        reply = job["reply"]
        expired = job["download"] and (job["download_expires"] is None or job["download_expires"] <= now)
        if expired:
            reply = "This download expired before delivery. Send the link or sticker again, or send finish."
        attempts = job["attempts"]
        delay = SEND_DELAYS[min(attempts, len(SEND_DELAYS) - 1)]
        self.store.begin_send(job["key"], now + delay)
        try:
            self.api.reply(job["sender"], reply)
        except TransferError as error:
            if isinstance(error, RateLimited):
                delay = max(delay, error.delay)
            retryable = (not isinstance(error, http.HTTPStatusError)
                         or error.status == 408 or 500 <= error.status <= 599)
            if retryable and attempts < len(SEND_DELAYS) and delay <= 900 and now + delay < job["deadline"]:
                self.store.retry(job, now, delay, "ready")
                return
            LOG.warning("WhatsApp bot reply could not be confirmed.")
            self.store.done(job["key"])
            return
        self.store.done(job["key"], close_collection=job["content"] == "finish" and not expired)

    def open_download(self, token):
        return self.store.open_download(token, int(self.clock()))

    def run(self, stop):
        while not stop.is_set():
            try:
                if self.work_once():
                    continue
            except (OSError, sqlite3.Error):
                LOG.warning("WhatsApp bot storage is temporarily unavailable.")
                stop.wait(2)
            stop.wait(0.25)


def handler(bot, token, secret):
    base = whatsapp_webhook.handler(None, token, secret, max_event=MAX_WEBHOOK_BYTES)

    class BotHandler(base):
        def accept_events(self, body):
            return bot.accept(body)

        def do_GET(self):
            try:
                path = urlsplit(self.path).path
            except ValueError:
                self.respond(404)
                return
            if path == "/webhook":
                super().do_GET()
            else:
                self.send_download()

        def do_HEAD(self):
            self.send_download()

        def send_download(self):
            match = re.fullmatch(rf"/download/({DOWNLOAD_TOKEN.pattern})/pack\.stickerfiesta", self.path)
            if not match:
                self.respond(404)
                return
            try:
                download = bot.open_download(match[1])
            except (OSError, sqlite3.Error):
                self.respond(503)
                return
            if download is None:
                self.respond(404)
                return
            with download:
                self.send_response(200)
                self.send_header("Content-Type", MIME_TYPE)
                self.send_header("Content-Length", str(os.fstat(download.fileno()).st_size))
                self.send_header("Content-Disposition", f'attachment; filename="{FILE_NAME}"')
                self.send_header("Cache-Control", "no-store")
                self.send_header("Referrer-Policy", "no-referrer")
                self.send_header("X-Content-Type-Options", "nosniff")
                self.end_headers()
                if self.command == "GET":
                    try:
                        shutil.copyfileobj(download, self.wfile, length=64 * 1024)
                    except (BrokenPipeError, ConnectionResetError, TimeoutError):
                        pass

    return BotHandler


def https_origin(value):
    try:
        url = http.split_https(value)
        _ = url.port
    except (TransferError, ValueError):
        url = None
    if (url is None or url.path not in ("", "/") or "?" in value or "#" in value
            or not re.fullmatch(r"[A-Za-z0-9.\-:\[\]]+", url.netloc)):
        raise TransferError("Set --public-base-url or WHATSAPP_PUBLIC_BASE_URL to a public HTTPS origin.")
    return f"https://{url.netloc}"


@contextmanager
def running_worker(bot):
    stop = threading.Event()
    started = Future()

    def work():
        try:
            with bot.store.worker_lock():
                bot.store.recover()
                started.set_result(None)
                bot.run(stop)
        except (TransferError, OSError, sqlite3.Error) as error:
            if started.done():
                LOG.error("WhatsApp bot worker stopped.")
            else:
                started.set_exception(error)

    worker = threading.Thread(target=work, name="whatsapp-worker", daemon=True)
    worker.start()
    try:
        started.result()
        yield
    finally:
        stop.set()
        worker.join(timeout=2)


def serve(inbox, port, public_base_url=None):
    token = os.environ.get("WHATSAPP_WEBHOOK_VERIFY_TOKEN", "").encode()
    secret = os.environ.get("WHATSAPP_APP_SECRET", "").encode()
    access_token = os.environ.get("WHATSAPP_ACCESS_TOKEN", "").strip()
    phone_number_id = os.environ.get("WHATSAPP_PHONE_NUMBER_ID", "")
    version = os.environ.get("WHATSAPP_GRAPH_API_VERSION", "v27.0")
    if not token or not secret or not re.fullmatch(r"[!-~]{1,4096}", access_token):
        raise TransferError("Set WHATSAPP_WEBHOOK_VERIFY_TOKEN, WHATSAPP_APP_SECRET and WHATSAPP_ACCESS_TOKEN.")
    if not GRAPH_ID.fullmatch(phone_number_id) or not re.fullmatch(r"v[0-9]{1,3}\.0", version):
        raise TransferError("Set WHATSAPP_PHONE_NUMBER_ID and use a valid WHATSAPP_GRAPH_API_VERSION.")
    public_base_url = https_origin(public_base_url or os.environ.get("WHATSAPP_PUBLIC_BASE_URL", ""))
    try:
        store = Store(inbox / ".whatsapp-bot", phone_number_id)
        bot = Bot(store, CloudAPI(phone_number_id, version, access_token), public_base_url)
        with ThreadingHTTPServer(("127.0.0.1", port), handler(bot, token, secret)) as server, running_worker(bot):
            print(f"Listening on http://127.0.0.1:{server.server_port}/webhook", flush=True)
            server.serve_forever()
    except KeyboardInterrupt:
        return 130
    except sqlite3.Error:
        raise TransferError("The WhatsApp bot could not open its local queue.") from None
