"""Publish complete, immutable export revisions."""

import hashlib
import json
import os
import tempfile
import uuid
from dataclasses import dataclass
from pathlib import Path

from .model import Pack, TransferError


@dataclass(frozen=True)
class Delivery:
    directory: Path
    changed: bool


def digest(pack: Pack, receiver: str, variant: str = "") -> str:
    content = hashlib.sha256()

    def add(value):
        content.update(len(value).to_bytes(8, "big"))
        content.update(value)

    add(json.dumps([1, receiver, variant, pack.title, pack.publisher, pack.source], ensure_ascii=False).encode())
    add(pack.cover or b"")
    for sticker in pack.stickers:
        add(json.dumps([sticker.name, sticker.format, sticker.emojis, sticker.description],
                       ensure_ascii=False).encode())
        add(sticker.data)
    return content.hexdigest()


def previous_revision(root, revision):
    try:
        manifest = json.loads((root / "transfer.json").read_text(encoding="utf-8"))
        if manifest["digest"] != revision or not manifest["files"]:
            return False
        for name, metadata in manifest["files"].items():
            path = root / name
            if (not path.is_file() or path.is_symlink() or path.resolve().parent != root.resolve()
                    or path.stat().st_size != metadata["size"] or checksum(path) != metadata["sha256"]):
                return False
        return True
    except (OSError, TypeError, KeyError, AttributeError, ValueError):
        return False


def checksum(path):
    digest = hashlib.sha256()
    with path.open("rb") as file:
        for data in iter(lambda: file.read(256 * 1024), b""):
            digest.update(data)
    return digest.hexdigest()


def deliver(pack, receiver, output, write, *, variant=""):
    revision = digest(pack, receiver, variant)
    output.mkdir(parents=True, exist_ok=True)
    prefix = f"{receiver}-{revision[:32]}"
    for candidate in sorted(output.glob(f"{prefix}*")):
        if candidate.is_dir() and previous_revision(candidate, revision):
            return Delivery(candidate, False)
    with tempfile.TemporaryDirectory(prefix=".transfer-", dir=output) as directory:
        stage = Path(directory) / "result"
        stage.mkdir()
        write(pack, stage)
        files = {file.name: {"size": file.stat().st_size, "sha256": checksum(file)}
                 for file in stage.iterdir() if file.is_file()}
        if not files:
            raise TransferError("The receiver did not produce any files.")
        manifest = {
            "digest": revision,
            "receiver": receiver,
            "title": pack.title,
            "sticker_count": len(pack.stickers),
            "files": files,
        }
        (stage / "transfer.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
                                             encoding="utf-8")
        target = output / prefix
        try:
            os.rename(stage, target)
        except OSError:
            if not target.exists():
                raise
            if previous_revision(target, revision):
                return Delivery(target, False)
            target = output / f"{prefix}-{uuid.uuid4().hex[:8]}"
            os.rename(stage, target)
    return Delivery(target, True)
