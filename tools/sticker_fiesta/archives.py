"""Read portable collections and pack archives without extracting their contents."""

import base64
import binascii
import json
import re
from pathlib import Path, PurePosixPath
from zipfile import BadZipFile, ZIP_DEFLATED, ZipFile

from .media import raster_format
from .model import MAX_ASSET_BYTES, MAX_PACK_BYTES, MAX_STICKERS, Pack, Sticker, TransferError


RASTER = {".png", ".webp", ".gif", ".apng", ".jpg", ".jpeg"}
SPECIAL = {".tgs": "tgs", ".webm": "webm", ".was": "was", ".lottie": "lottie"}
CHAT_STICKER = re.compile(r"(?:^STK-|(?:^|[-_])STICKER[-_]).*\.(?:webp|was)$", re.I)


def ordered(paths):
    def key(path):
        return [int(part) if part.isdigit() else part.casefold() for part in re.split(r"(\d+)", str(path))]
    return sorted(paths, key=key)


def wanted(path):
    return path.suffix.lower() in RASTER | SPECIAL.keys()


def format_for(filename, data):
    suffix = PurePosixPath(filename).suffix.lower()
    return SPECIAL.get(suffix) or raster_format(data)


def named_sticker(path, data, name=None, emojis=(), description="", format_name=None):
    if format_name is None:
        format_name = format_for(path, data)
    if not isinstance(emojis, (list, tuple)):
        raise TransferError("Invalid sticker emoji list.")
    return Sticker(name if name is not None else PurePosixPath(path).stem,
                   data, format_name, tuple(emojis), description)


def safe_member(name):
    if not isinstance(name, str) or not name or "\\" in name or ":" in name or "\x00" in name:
        raise TransferError("The archive contains an invalid filename.")
    if name.startswith("/") or any(part in ("", ".", "..") for part in name.rstrip("/").split("/")):
        raise TransferError("The archive contains an unsafe filename.")
    return name


class PackArchive:
    def __init__(self, archive, *, chat_export=False):
        self.archive = archive
        self.members = {}
        total = 0
        for info in archive.infolist():
            if chat_export and not CHAT_STICKER.search(PurePosixPath(info.filename).name):
                continue
            safe_member(info.filename)
            if info.is_dir():
                continue
            if info.filename in self.members or info.file_size > MAX_ASSET_BYTES:
                raise TransferError("The archive contains duplicate entries or a file over 16 MiB.")
            self.members[info.filename] = info
            total += info.file_size
        if total > MAX_PACK_BYTES or len(self.members) > MAX_STICKERS + 16:
            raise TransferError("The archive is too large.")

    def get(self, name):
        info = self.members.get(safe_member(name))
        if info is None:
            raise TransferError(f"The archive is missing {name}.")
        if info.flag_bits & 1:
            raise TransferError("Encrypted ZIP archives are unsupported.")
        with self.archive.open(info) as file:
            data = file.read(MAX_ASSET_BYTES + 1)
        if len(data) > MAX_ASSET_BYTES:
            raise TransferError("A ZIP entry exceeds 16 MiB.")
        return data

    def portable(self, name):
        metadata = json.loads(self.get(name))
        if metadata.get("schema") != 1:
            raise TransferError("Unsupported Sticker Fiesta pack schema.")
        entries = metadata["stickers"]
        if not isinstance(entries, list) or len(entries) > MAX_STICKERS:
            raise TransferError("Invalid sticker manifest.")
        stickers = []
        for entry in entries:
            data = self.get(entry["file"])
            detect = format_for(entry["file"], data)
            if detect != entry["format"]:
                raise TransferError("A sticker's format does not match the manifest.")
            stickers.append(named_sticker(entry["file"], data, entry["name"], entry.get("emojis", ()),
                                          entry.get("description", ""), detect))
        cover = self.get(metadata["cover"]) if metadata.get("cover") else None
        if cover:
            raster_format(cover)
        return Pack(metadata["title"], metadata["publisher"], tuple(stickers), metadata.get("source", ""), cover)

    def creator(self, name, selection):
        metadata = json.loads(self.get(name))
        packs = metadata["sticker_packs"]
        if selection:
            packs = [pack for pack in packs if pack.get("identifier") == selection]
        if len(packs) != 1:
            raise TransferError("Select exactly one creator pack with ZIP_PATH#PACK_ID.")
        pack = packs[0]
        parent = PurePosixPath(name).parent

        def asset(filename):
            safe_member(filename)
            return str(parent / filename)

        entries = pack["stickers"]
        if not isinstance(entries, list) or len(entries) > MAX_STICKERS:
            raise TransferError("Invalid sticker manifest.")
        stickers = []
        for entry in entries:
            path = asset(entry["image_file"])
            stickers.append(named_sticker(path, self.get(path), emojis=entry.get("emojis", ()),
                                          description=entry.get("accessibility_text", "")))
        cover = self.get(asset(pack["tray_image_file"])) if pack.get("tray_image_file") else None
        if cover and raster_format(cover) != "png":
            raise TransferError("The pack cover must be a static PNG.")
        return Pack(pack["name"], pack.get("publisher", ""), tuple(stickers), cover=cover)

    def wastickers(self):
        files = ordered(name for name in self.members if
                        PurePosixPath(name).suffix.lower() == ".webp" and "/" not in name)
        stickers = tuple(named_sticker(name, self.get(name)) for name in files)
        cover = self.get("cover.png") if "cover.png" in self.members else None
        if cover and raster_format(cover) != "png":
            raise TransferError("The pack cover must be a static PNG.")
        return Pack(self.get("title.txt").decode("utf-8-sig").strip(),
                    self.get("author.txt").decode("utf-8-sig").strip(), stickers, cover=cover)

    def chat(self, title):
        files = ordered(self.members)
        if not files:
            raise TransferError("The chat export contains no recognizable WhatsApp sticker attachments.")
        return Pack(title, "", tuple(named_sticker(name, self.get(name)) for name in files))


def read(reference, *, chat_export=False):
    path = Path(reference).expanduser()
    selection = ""
    if not path.exists() and "#" in reference:
        filename, selection = reference.rsplit("#", 1)
        path = Path(filename).expanduser()
    try:
        if path.is_dir():
            files = ordered(item for item in path.iterdir() if item.is_file() and wanted(item))
            if len(files) > MAX_STICKERS or sum(file.stat().st_size for file in files) > MAX_PACK_BYTES:
                raise TransferError("The sticker folder is too large.")
            return Pack(path.resolve().name, "", tuple(
                named_sticker(file.name, read_asset(file)) for file in files
            ))
        if wanted(path):
            return Pack(path.stem, "", (named_sticker(path.name, read_asset(path)),))
        if path.suffix.lower() == ".stickerfiesta":
            return read_mobile(path)
        if not chat_export and path.stat().st_size > MAX_PACK_BYTES:
            raise TransferError("The ZIP file exceeds 128 MiB.")
        with ZipFile(path) as zipped:
            names = zipped.namelist()
            manifests = sorted(name for name in names if
                               PurePosixPath(name).name in {"contents.json", "sticker_packs.wasticker"})
            creator_archive = ("pack.json" in names or manifests or path.suffix.lower() == ".wastickers"
                               or {"title.txt", "author.txt"} <= set(names))
            if chat_export and not creator_archive:
                return PackArchive(zipped, chat_export=True).chat(path.stem)
            archive = PackArchive(zipped)
            if "pack.json" in archive.members:
                return archive.portable("pack.json")
            if path.suffix.lower() == ".wastickers" or {"title.txt", "author.txt"} <= archive.members.keys():
                return archive.wastickers()
            if len(manifests) > 1:
                raise TransferError("The archive contains more than one creator manifest.")
            if manifests:
                return archive.creator(manifests[0], selection)
            if chat_export:
                raise TransferError("The chat export contains no recognizable WhatsApp sticker attachments.")
            names = ordered(name for name in archive.members if wanted(PurePosixPath(name)))
            return Pack(path.stem, "", tuple(
                named_sticker(name, archive.get(name)) for name in names
            ))
    except (BadZipFile, OSError, ValueError, KeyError, TypeError, AttributeError, RuntimeError):
        raise TransferError("Could not read the selected sticker file, folder, or archive.") from None


def read_asset(path):
    with path.open("rb") as file:
        data = file.read(MAX_ASSET_BYTES + 1)
    if len(data) > MAX_ASSET_BYTES:
        raise TransferError("A sticker exceeds 16 MiB.")
    return data


def read_line(reference):
    path = Path(reference).expanduser()
    if not path.is_file() or path.suffix.lower() != ".zip":
        return read(reference)
    try:
        if path.stat().st_size > MAX_PACK_BYTES:
            raise TransferError("The ZIP file exceeds 128 MiB.")
        with ZipFile(path) as zipped:
            archive = PackArchive(zipped)
            if "main.png" in archive.members and "tab.png" in archive.members and "pack.json" not in archive.members:
                files = ordered(name for name in archive.members if re.fullmatch(r"[0-9]{2}\.png", name))
                if not files:
                    raise TransferError("The LINE ZIP does not contain numbered sticker artwork.")
                cover = archive.get("main.png")
                raster_format(cover)
                return Pack(path.stem, "", tuple(named_sticker(name, archive.get(name)) for name in files), cover=cover)
    except (BadZipFile, OSError, ValueError, RuntimeError):
        raise TransferError("Could not read the LINE creator ZIP.") from None
    return read(reference)


def read_mobile(path):
    def decode(value, limit):
        if not isinstance(value, str) or len(value) > 4 * ((limit + 2) // 3):
            raise TransferError("A mobile sticker or cover is too large.")
        try:
            data = base64.b64decode(value, validate=True)
        except (binascii.Error, ValueError):
            raise TransferError("The mobile pack contains invalid base64.") from None
        if not 1 <= len(data) <= limit:
            raise TransferError("A mobile sticker or cover is empty or too large.")
        return data

    with path.open("rb") as file:
        raw = file.read(MAX_PACK_BYTES + 1)
    if len(raw) > MAX_PACK_BYTES:
        raise TransferError("The mobile pack exceeds 128 MiB.")
    pack = json.loads(raw)
    if (pack["schema"] != 1 or not re.fullmatch(r"[a-f0-9]{64}", pack["id"])
            or not isinstance(pack.get("animated"), bool)):
        raise TransferError("Invalid Sticker Fiesta mobile pack schema.")
    cover = decode(pack["cover"], 50_000)
    if raster_format(cover) != "png":
        raise TransferError("The mobile pack has an invalid cover.")
    entries = pack["stickers"]
    if not isinstance(entries, list) or not 1 <= len(entries) <= MAX_STICKERS:
        raise TransferError("Invalid mobile sticker list.")
    stickers = []
    for index, entry in enumerate(entries, 1):
        data = decode(entry["data"], 500_000 if pack["animated"] else 100_000)
        if raster_format(data) != "webp":
            raise TransferError("Mobile pack stickers must be WebP files.")
        emojis = entry.get("emojis", [])
        if not isinstance(emojis, list) or len(emojis) > 3:
            raise TransferError("Invalid mobile sticker emoji list.")
        stickers.append(Sticker(f"Sticker {index}", data, "webp", tuple(emojis)))
    return Pack(pack["title"], pack.get("publisher", ""), tuple(stickers), f'mobile:{pack["id"]}', cover)


def manifest_data(pack, files, cover=None):
    manifest = {
        "schema": 1,
        "title": pack.title,
        "publisher": pack.publisher,
        "source": pack.source,
        "stickers": [
            {"file": name, "name": sticker.name, "format": kind, "emojis": sticker.emojis,
             "description": sticker.description}
            for sticker, (name, kind) in zip(pack.stickers, files, strict=True)
        ],
    }
    if cover:
        manifest["cover"] = cover
    return json.dumps(manifest, ensure_ascii=False, indent=2) + "\n"


def write(pack, directory):
    files = [(f"stickers/{index:03d}.{item.format}", item.format)
             for index, item in enumerate(pack.stickers, 1)]
    cover_name = f"cover.{raster_format(pack.cover)}" if pack.cover else None
    with ZipFile(directory / "pack.zip", "w", compression=ZIP_DEFLATED) as archive:
        for sticker, (name, _) in zip(pack.stickers, files, strict=True):
            archive.writestr(name, sticker.data)
        if cover_name:
            archive.writestr(cover_name, pack.cover)
        archive.writestr("pack.json", manifest_data(pack, files, cover_name))
