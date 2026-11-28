"""Read a complete, explicitly selected pack from a local macOS WhatsApp snapshot."""

import io
import json
import sqlite3
from contextlib import closing
from pathlib import Path

from PIL import Image

from .model import MAX_ASSET_BYTES, MAX_PACK_BYTES, MAX_STICKERS, Pack, Sticker, TransferError, text


# Core Data tables and fields documented by americo/whatsapp-cli's Sticker.sqlite notes.
PACK_TABLE = "ZWACDABSTRACTSTICKERPACK"
STICKER_TABLE = "ZWACDSTICKER"
REQUIRED_COLUMNS = {
    PACK_TABLE: {"Z_PK", "ZSTICKERPACKID", "ZNAME", "ZPUBLISHER", "ZSTICKERCOUNT",
                 "ZTRAYIMAGEFILEPATH", "ZTRAYFILELENGTH"},
    STICKER_TABLE: {"ZSTICKERPACK", "ZSORT", "ZRELATIVEIMAGEPATH", "ZACCESSIBILITYTEXT", "ZFILELENGTH"},
}


def snapshot_paths(reference):
    path = Path(reference).expanduser().absolute()
    if not path.is_file():
        raise TransferError("Select a WhatsApp desktop pack JSON file.")
    with path.open("rb") as stream:
        raw = stream.read(16_385)
    if len(raw) > 16_384:
        raise TransferError("The WhatsApp desktop pack JSON file exceeds 16 KiB.")
    try:
        configuration = json.loads(raw)
    except (ValueError, RecursionError):
        raise TransferError("Could not read the WhatsApp desktop pack JSON file.") from None
    if not isinstance(configuration, dict) or not {"database", "assets", "pack_id"} <= configuration.keys():
        raise TransferError("The WhatsApp desktop pack JSON file needs database, assets and pack_id fields.")

    database = path.parent / Path(text(configuration["database"], "database path", maximum=4096)).expanduser()
    assets = path.parent / Path(text(configuration["assets"], "assets path", maximum=4096)).expanduser()
    if not database.is_file() or not assets.is_dir():
        raise TransferError("The WhatsApp database file or assets folder is missing.")
    return database.resolve(), assets.resolve(), text(configuration["pack_id"], "WhatsApp pack ID")


def verify_schema(database):
    for table, expected in REQUIRED_COLUMNS.items():
        schema = database.execute("SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ?", (table,)).fetchone()
        if not schema or not schema["sql"].upper().startswith("CREATE TABLE "):
            raise TransferError("Unsupported WhatsApp Sticker.sqlite schema.")
        columns = {column["name"] for column in database.execute(f"PRAGMA table_info({table})")}
        if not expected <= columns:
            raise TransferError("Unsupported WhatsApp Sticker.sqlite schema.")


def selected_rows(database, pack_id):
    verify_schema(database)
    matches = database.execute(f"""
        SELECT Z_PK, ZNAME, ZPUBLISHER, ZSTICKERCOUNT, ZTRAYIMAGEFILEPATH, ZTRAYFILELENGTH
        FROM {PACK_TABLE}
        WHERE ZSTICKERPACKID COLLATE BINARY = ?
        LIMIT 2
    """, (pack_id,)).fetchall()
    if len(matches) != 1:
        raise TransferError("The selected WhatsApp pack ID must match exactly one pack.")
    pack = matches[0]
    count = pack["ZSTICKERCOUNT"]
    if type(count) is not int or not 1 <= count <= MAX_STICKERS or type(pack["Z_PK"]) is not int:
        raise TransferError("The selected WhatsApp pack has an invalid sticker count or record ID.")

    entries = database.execute(f"""
        SELECT ZSORT, ZRELATIVEIMAGEPATH, ZACCESSIBILITYTEXT, ZFILELENGTH
        FROM {STICKER_TABLE}
        WHERE ZSTICKERPACK = ?
        ORDER BY ZSORT
        LIMIT ?
    """, (pack["Z_PK"], count + 1)).fetchall()
    if len(entries) != count:
        raise TransferError("The WhatsApp snapshot rows do not match the selected pack's sticker count.")
    positions = [row["ZSORT"] for row in entries]
    if any(type(position) is not int for position in positions) or len(set(positions)) != count:
        raise TransferError("The selected WhatsApp pack has an ambiguous sticker order.")
    return pack, entries


def local_asset(root, relative, expected_length, *, tray=False):
    kind = "tray image" if tray else "sticker"
    if relative is None or relative == "":
        raise TransferError(f"A WhatsApp {kind} is missing from the selected snapshot.")
    if (not isinstance(relative, str) or any(char in relative for char in "\\:\0")
            or any(part in {"", ".", ".."} for part in relative.split("/"))):
        raise TransferError(f"The WhatsApp snapshot contains an unsafe {kind} path.")
    path = (root / relative).resolve()
    if not path.is_relative_to(root):
        raise TransferError(f"The WhatsApp snapshot contains an unsafe {kind} path.")
    if not path.is_file():
        raise TransferError(f"A WhatsApp {kind} is missing from the selected snapshot.")

    with path.open("rb") as stream:
        data = stream.read(MAX_ASSET_BYTES + 1)
    if not 1 <= len(data) <= MAX_ASSET_BYTES:
        raise TransferError(f"A WhatsApp {kind} is empty or exceeds 16 MiB.")
    if expected_length not in (None, 0) and (type(expected_length) is not int or len(data) != expected_length):
        raise TransferError(f"A WhatsApp {kind} does not match its recorded length.")

    try:
        with Image.open(io.BytesIO(data)) as image:
            count = getattr(image, "n_frames", 1)
            if tray and (image.format not in {"PNG", "WEBP", "JPEG"} or count != 1):
                raise TransferError("The WhatsApp tray image must be a static PNG, WebP or JPEG.")
            if not tray and image.format != "WEBP":
                raise TransferError("The WhatsApp desktop snapshot requires WebP stickers.")
            if count > 240 or image.width * image.height * count > 68_000_000:
                raise TransferError(f"The WhatsApp {kind} has too many image pixels.")
            for frame in range(count):
                image.seek(frame)
                image.load()
    except (OSError, ValueError, Image.DecompressionBombError) as error:
        raise TransferError(f"The WhatsApp {kind} is not a readable image.") from error
    return data


def read(reference: str | Path) -> Pack:
    try:
        database_path, assets, pack_id = snapshot_paths(reference)
        if any(database_path.with_name(database_path.name + suffix).exists()
               for suffix in ("-wal", "-shm", "-journal")):
            raise TransferError("Supply a standalone, checkpointed WhatsApp Sticker.sqlite snapshot.")
        uri = database_path.as_uri() + "?mode=ro&immutable=1"
        with closing(sqlite3.connect(uri, uri=True)) as database:
            database.row_factory = sqlite3.Row
            database.execute("PRAGMA trusted_schema=OFF")
            pack, entries = selected_rows(database, pack_id)

        cover = None
        tray_path = pack["ZTRAYIMAGEFILEPATH"]
        if tray_path not in (None, ""):
            cover = local_asset(assets, tray_path, pack["ZTRAYFILELENGTH"], tray=True)

        stickers = []
        total = len(cover or b"")
        for entry in entries:
            relative = entry["ZRELATIVEIMAGEPATH"]
            data = local_asset(assets, relative, entry["ZFILELENGTH"])
            total += len(data)
            if total > MAX_PACK_BYTES:
                raise TransferError("The WhatsApp pack exceeds 128 MiB.")
            description = entry["ZACCESSIBILITYTEXT"]
            stickers.append(Sticker(Path(relative).stem, data, "webp",
                                    description=description if description is not None else ""))

        publisher = pack["ZPUBLISHER"]
        return Pack(pack["ZNAME"], publisher if publisher is not None else "", tuple(stickers),
                    f"whatsapp-desktop:{pack_id}", cover)
    except (OSError, ValueError, RuntimeError, sqlite3.Error):
        raise TransferError("Could not read the selected WhatsApp desktop snapshot.") from None
