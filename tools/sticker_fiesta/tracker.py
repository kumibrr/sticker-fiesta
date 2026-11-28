"""SQLite-backed pack tracking, export catalog, and thumbnail previews."""

from contextlib import closing
from dataclasses import dataclass
import io
import json
from pathlib import Path
import re
import secrets
import sqlite3
import threading
import time
from zipfile import ZIP_DEFLATED, ZipFile

from PIL import Image

from . import media, registry, transfer
from .model import Pack, TransferError


MAX_PREVIEW_STICKERS = 40
PREVIEW_SIZE = 128


@dataclass(frozen=True)
class ExportFile:
    name: str
    download_name: str
    size: int
    path: Path


@dataclass(frozen=True)
class ExportRecord:
    token: str
    source: str
    reference: str
    receiver: str
    target: str
    title: str
    publisher: str
    sticker_count: int
    part_count: int
    digest: str
    directory: Path | None
    files: tuple[ExportFile, ...]
    publish_result: str | None
    preview_count: int
    created_at: int


@dataclass(frozen=True)
class TrackedPack:
    id: int
    source: str
    reference: str
    receiver: str
    target: str
    title: str
    chat_id: str | None
    last_digest: str
    last_export_token: str | None
    last_publish_result: str | None
    sticker_count: int
    last_checked_at: int
    last_changed_at: int
    last_error: str
    created_at: int


@dataclass(frozen=True)
class SyncResult:
    tracked: TrackedPack
    changed: bool
    export: ExportRecord | None
    error: str = ""


def safe_slug(value: str, fallback: str = "sticker-pack") -> str:
    cleaned = re.sub(r"[^A-Za-z0-9._-]+", "-", value.strip()).strip("-._")
    return cleaned[:64] or fallback


def build_download_name(title: str, filename: str, receiver: str) -> str:
    slug = safe_slug(title)
    if filename.endswith(".wastickers"):
        match = re.fullmatch(r"pack-(\d+)\.wastickers", filename)
        if match:
            return f"{slug}-part-{match.group(1)}.wastickers"
        return f"{slug}.wastickers"
    if filename.endswith(".zip"):
        return f"{slug}-{receiver}.zip"
    if filename.endswith(".stickerfiesta"):
        return f"{slug}.stickerfiesta"
    return filename


def _render_preview_png(sticker) -> bytes | None:
    try:
        images, _ = media.frames(sticker)
        if not images:
            return None
        frame = images[0].convert("RGBA")
        frame.thumbnail((PREVIEW_SIZE, PREVIEW_SIZE), Image.Resampling.LANCZOS)
        output = io.BytesIO()
        frame.save(output, "PNG", optimize=True)
        return output.getvalue()
    except (TransferError, OSError, ValueError):
        return None


class FiestaStore:
    """Thread-safe SQLite store shared by the Web App and Telegram Bot."""

    def __init__(self, root: Path):
        self.root = Path(root).expanduser()
        self.root.mkdir(parents=True, exist_ok=True)
        self.exports_dir = self.root / "exports"
        self.exports_dir.mkdir(parents=True, exist_ok=True)
        self.previews_dir = self.root / "previews"
        self.previews_dir.mkdir(parents=True, exist_ok=True)
        self.db_path = self.root / "fiesta.sqlite3"
        self._lock = threading.RLock()
        self._init_db()

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(self.db_path, timeout=30)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("PRAGMA busy_timeout=10000")
        return conn

    def _init_db(self):
        with self._lock, closing(self._connect()) as conn:
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS exports (
                    token TEXT PRIMARY KEY,
                    source TEXT NOT NULL,
                    reference TEXT NOT NULL,
                    receiver TEXT NOT NULL,
                    target TEXT NOT NULL,
                    title TEXT NOT NULL,
                    publisher TEXT NOT NULL,
                    sticker_count INTEGER NOT NULL,
                    part_count INTEGER NOT NULL,
                    digest TEXT NOT NULL,
                    directory TEXT,
                    files_json TEXT NOT NULL,
                    publish_result TEXT,
                    preview_count INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS tracked_packs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    source TEXT NOT NULL,
                    reference TEXT NOT NULL,
                    receiver TEXT NOT NULL,
                    target TEXT NOT NULL DEFAULT '',
                    title TEXT NOT NULL DEFAULT '',
                    chat_id TEXT,
                    last_digest TEXT NOT NULL DEFAULT '',
                    last_export_token TEXT,
                    last_publish_result TEXT,
                    sticker_count INTEGER NOT NULL DEFAULT 0,
                    last_checked_at INTEGER NOT NULL DEFAULT 0,
                    last_changed_at INTEGER NOT NULL DEFAULT 0,
                    last_error TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    UNIQUE(source, reference, receiver, target, chat_id)
                );
                CREATE TABLE IF NOT EXISTS bot_state (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );
                """
            )
            conn.commit()

    def get_state(self, key: str, default: str = "") -> str:
        with self._lock, closing(self._connect()) as conn:
            row = conn.execute("SELECT value FROM bot_state WHERE key = ?", (key,)).fetchone()
            return row["value"] if row else default

    def set_state(self, key: str, value: str):
        with self._lock, closing(self._connect()) as conn:
            conn.execute(
                "INSERT INTO bot_state(key, value) VALUES (?, ?) "
                "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                (key, value),
            )
            conn.commit()

    def save_export(
        self,
        pack: Pack,
        source: str,
        reference: str,
        receiver: str,
        target: str,
        delivery: transfer.Delivery | None,
        publish_result: str | None,
        *,
        generate_previews: bool = True,
    ) -> ExportRecord:
        now = int(time.time())
        token = secrets.token_urlsafe(18)
        pack_digest = transfer.digest(pack, receiver, target)
        files: list[ExportFile] = []
        part_count = 0
        directory = delivery.directory if delivery else None
        if directory is not None:
            ordered = sorted(
                (item for item in directory.iterdir() if item.is_file() and item.name != "transfer.json"),
                key=lambda item: (0 if item.suffix in {".wastickers", ".zip", ".stickerfiesta"} else 1, item.name),
            )
            for item in ordered:
                files.append(
                    ExportFile(
                        name=item.name,
                        download_name=build_download_name(pack.title, item.name, receiver),
                        size=item.stat().st_size,
                        path=item,
                    )
                )
            wastickers = [f for f in files if f.name.endswith(".wastickers")]
            archives_only = [f for f in files if f.name.endswith((".wastickers", ".zip", ".stickerfiesta"))]
            part_count = len(wastickers) if wastickers else (len(archives_only) or len(files))

        preview_count = 0
        if generate_previews:
            preview_dir = self.previews_dir / token
            preview_dir.mkdir(parents=True, exist_ok=True)
            for index, sticker in enumerate(pack.stickers[:MAX_PREVIEW_STICKERS]):
                png = _render_preview_png(sticker)
                if png:
                    (preview_dir / f"{index:03d}.png").write_bytes(png)
                    preview_count += 1

        files_meta = [
            {"name": f.name, "download_name": f.download_name, "size": f.size}
            for f in files
        ]
        with self._lock, closing(self._connect()) as conn:
            conn.execute(
                """
                INSERT INTO exports (
                    token, source, reference, receiver, target, title, publisher,
                    sticker_count, part_count, digest, directory, files_json,
                    publish_result, preview_count, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    token, source, reference, receiver, target, pack.title, pack.publisher,
                    len(pack.stickers), part_count, pack_digest,
                    str(directory) if directory else None,
                    json.dumps(files_meta, ensure_ascii=False),
                    publish_result, preview_count, now,
                ),
            )
            conn.commit()
        return ExportRecord(
            token=token,
            source=source,
            reference=reference,
            receiver=receiver,
            target=target,
            title=pack.title,
            publisher=pack.publisher,
            sticker_count=len(pack.stickers),
            part_count=part_count,
            digest=pack_digest,
            directory=directory,
            files=tuple(files),
            publish_result=publish_result,
            preview_count=preview_count,
            created_at=now,
        )

    def _row_to_export(self, row: sqlite3.Row) -> ExportRecord:
        directory = Path(row["directory"]) if row["directory"] else None
        raw_files = json.loads(row["files_json"])
        files = []
        if directory is not None:
            for item in raw_files:
                candidate = directory / item["name"]
                if candidate.is_file():
                    files.append(
                        ExportFile(
                            name=item["name"],
                            download_name=item["download_name"],
                            size=item["size"],
                            path=candidate,
                        )
                    )
        return ExportRecord(
            token=row["token"],
            source=row["source"],
            reference=row["reference"],
            receiver=row["receiver"],
            target=row["target"],
            title=row["title"],
            publisher=row["publisher"],
            sticker_count=row["sticker_count"],
            part_count=row["part_count"],
            digest=row["digest"],
            directory=directory,
            files=tuple(files),
            publish_result=row["publish_result"],
            preview_count=row["preview_count"],
            created_at=row["created_at"],
        )

    def get_export(self, token: str) -> ExportRecord | None:
        if not re.fullmatch(r"[A-Za-z0-9_-]{16,64}", token):
            return None
        with self._lock, closing(self._connect()) as conn:
            row = conn.execute("SELECT * FROM exports WHERE token = ?", (token,)).fetchone()
            return self._row_to_export(row) if row else None

    def get_export_file(self, token: str, filename: str) -> ExportFile | None:
        record = self.get_export(token)
        if not record:
            return None
        for file in record.files:
            if file.name == filename:
                return file
        return None

    def bundle_export_zip(self, token: str) -> tuple[str, bytes] | None:
        record = self.get_export(token)
        if not record or not record.files:
            return None
        buffer = io.BytesIO()
        with ZipFile(buffer, "w", compression=ZIP_DEFLATED) as archive:
            for file in record.files:
                archive.write(file.path, arcname=file.download_name)
        return f"{safe_slug(record.title)}-{record.receiver}-all.zip", buffer.getvalue()

    def get_preview(self, token: str, index: int) -> Path | None:
        if not re.fullmatch(r"[A-Za-z0-9_-]{16,64}", token) or not 0 <= index < MAX_PREVIEW_STICKERS:
            return None
        path = self.previews_dir / token / f"{index:03d}.png"
        return path if path.is_file() else None

    def convert_and_store(
        self,
        source: str,
        reference: str,
        receiver: str = "whatsapp",
        *,
        target: str = "",
        title: str = "",
        generate_previews: bool = True,
    ) -> ExportRecord:
        pack = registry.read_pack(source, reference, title=title)
        delivery, publish_result = registry.execute_transfer(
            pack, source, reference, receiver, output_dir=self.exports_dir, target=target,
        )
        return self.save_export(
            pack, source, reference, receiver, target, delivery, publish_result,
            generate_previews=generate_previews,
        )

    def _row_to_tracked(self, row: sqlite3.Row) -> TrackedPack:
        return TrackedPack(
            id=row["id"],
            source=row["source"],
            reference=row["reference"],
            receiver=row["receiver"],
            target=row["target"],
            title=row["title"],
            chat_id=row["chat_id"],
            last_digest=row["last_digest"],
            last_export_token=row["last_export_token"],
            last_publish_result=row["last_publish_result"],
            sticker_count=row["sticker_count"],
            last_checked_at=row["last_checked_at"],
            last_changed_at=row["last_changed_at"],
            last_error=row["last_error"],
            created_at=row["created_at"],
        )

    def add_tracked(
        self,
        source: str,
        reference: str,
        receiver: str = "whatsapp",
        *,
        target: str = "",
        chat_id: str | None = None,
    ) -> TrackedPack:
        if source not in registry.PROVIDERS or source in {"mobile", "files"}:
            raise TransferError(f"Tracking is not supported for source '{source}'.")
        if receiver not in registry.PROVIDERS:
            raise TransferError(f"Unsupported receiver '{receiver}'.")
        provider = registry.PROVIDERS[receiver]
        if provider.write is None and provider.publish is None:
            raise TransferError(f"Provider '{receiver}' cannot receive packs.")
        if provider.publish is not None and not target.strip():
            raise TransferError(f"Receiver '{receiver}' requires a destination target.")

        now = int(time.time())
        norm_chat = str(chat_id) if chat_id is not None else ""
        with self._lock, closing(self._connect()) as conn:
            conn.execute(
                """
                INSERT INTO tracked_packs (source, reference, receiver, target, chat_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(source, reference, receiver, target, chat_id) DO NOTHING
                """,
                (source, reference.strip(), receiver, target.strip(), norm_chat, now),
            )
            conn.commit()
            row = conn.execute(
                """
                SELECT * FROM tracked_packs
                WHERE source = ? AND reference = ? AND receiver = ? AND target = ? AND chat_id = ?
                """,
                (source, reference.strip(), receiver, target.strip(), norm_chat),
            ).fetchone()
            return self._row_to_tracked(row)

    def list_tracked(self, *, chat_id: str | None = None) -> list[TrackedPack]:
        with self._lock, closing(self._connect()) as conn:
            if chat_id is not None:
                rows = conn.execute(
                    "SELECT * FROM tracked_packs WHERE chat_id = ? ORDER BY id DESC",
                    (str(chat_id),),
                ).fetchall()
            else:
                rows = conn.execute("SELECT * FROM tracked_packs ORDER BY id DESC").fetchall()
            return [self._row_to_tracked(row) for row in rows]

    def get_tracked(self, tracked_id: int) -> TrackedPack | None:
        with self._lock, closing(self._connect()) as conn:
            row = conn.execute("SELECT * FROM tracked_packs WHERE id = ?", (tracked_id,)).fetchone()
            return self._row_to_tracked(row) if row else None

    def remove_tracked(self, tracked_id: int, *, chat_id: str | None = None) -> bool:
        with self._lock, closing(self._connect()) as conn:
            if chat_id is not None:
                cursor = conn.execute(
                    "DELETE FROM tracked_packs WHERE id = ? AND chat_id = ?",
                    (tracked_id, str(chat_id)),
                )
            else:
                cursor = conn.execute("DELETE FROM tracked_packs WHERE id = ?", (tracked_id,))
            conn.commit()
            return cursor.rowcount > 0

    def sync_tracked(self, tracked_id: int, *, generate_previews: bool = True) -> SyncResult:
        item = self.get_tracked(tracked_id)
        if not item:
            raise TransferError("Tracked pack not found.")
        now = int(time.time())
        try:
            pack = registry.read_pack(item.source, item.reference)
            new_digest = transfer.digest(pack, item.receiver, item.target)
            if item.last_digest == new_digest and (
                item.last_publish_result or (item.last_export_token and self.get_export(item.last_export_token))
            ):
                with self._lock, closing(self._connect()) as conn:
                    conn.execute(
                        "UPDATE tracked_packs SET title = ?, sticker_count = ?, last_checked_at = ?, last_error = '' "
                        "WHERE id = ?",
                        (pack.title, len(pack.stickers), now, item.id),
                    )
                    conn.commit()
                updated = self.get_tracked(item.id)
                existing_export = self.get_export(updated.last_export_token) if updated.last_export_token else None
                return SyncResult(updated, False, existing_export)

            delivery, publish_result = registry.execute_transfer(
                pack, item.source, item.reference, item.receiver,
                output_dir=self.exports_dir, target=item.target,
            )
            export = self.save_export(
                pack, item.source, item.reference, item.receiver, item.target,
                delivery, publish_result, generate_previews=generate_previews,
            )
            with self._lock, closing(self._connect()) as conn:
                conn.execute(
                    """
                    UPDATE tracked_packs
                    SET title = ?, last_digest = ?, last_export_token = ?, last_publish_result = ?,
                        sticker_count = ?, last_checked_at = ?, last_changed_at = ?, last_error = ''
                    WHERE id = ?
                    """,
                    (
                        pack.title, new_digest, export.token, publish_result,
                        len(pack.stickers), now, now, item.id,
                    ),
                )
                conn.commit()
            return SyncResult(self.get_tracked(item.id), True, export)
        except (TransferError, OSError) as error:
            reason = error.strerror if isinstance(error, OSError) else str(error)
            message = reason or "Sync failed."
            with self._lock, closing(self._connect()) as conn:
                conn.execute(
                    "UPDATE tracked_packs SET last_checked_at = ?, last_error = ? WHERE id = ?",
                    (now, message[:500], item.id),
                )
                conn.commit()
            return SyncResult(self.get_tracked(item.id), False, None, error=message)

    def sync_all(self, *, chat_id: str | None = None, generate_previews: bool = True) -> list[SyncResult]:
        return [
            self.sync_tracked(item.id, generate_previews=generate_previews)
            for item in self.list_tracked(chat_id=chat_id)
        ]
