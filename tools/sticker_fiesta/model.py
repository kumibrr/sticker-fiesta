"""Validated pack metadata and ordered sticker assets."""

from dataclasses import dataclass


MAX_ASSET_BYTES = 16 * 1024 * 1024
MAX_PACK_BYTES = 128 * 1024 * 1024
MAX_STICKERS = 500
FORMATS = frozenset(("png", "jpeg", "webp", "gif", "apng", "tgs", "webm", "lottie", "was"))


class TransferError(Exception):
    """A transfer could not be completed."""


def text(value, field, *, maximum=256, allow_empty=False):
    if (
        not isinstance(value, str)
        or len(value) > maximum
        or (not allow_empty and not value.strip())
        or any(ord(character) < 32 or ord(character) == 127 or 0xD800 <= ord(character) <= 0xDFFF
               for character in value)
    ):
        raise TransferError(f"Invalid {field}.")
    return value


@dataclass(frozen=True)
class Sticker:
    name: str
    data: bytes
    format: str
    emojis: tuple[str, ...] = ()
    description: str = ""

    def __post_init__(self):
        text(self.name, "sticker name")
        text(self.description, "sticker description", maximum=1024, allow_empty=True)
        if self.format not in FORMATS:
            raise TransferError("Unsupported sticker format.")
        if not isinstance(self.data, bytes) or not 1 <= len(self.data) <= MAX_ASSET_BYTES:
            raise TransferError("Sticker data is empty or exceeds 16 MiB.")
        if not isinstance(self.emojis, tuple) or len(self.emojis) > 32:
            raise TransferError("Invalid sticker emoji list.")
        for emoji in self.emojis:
            text(emoji, "sticker emoji", maximum=32)


@dataclass(frozen=True)
class Pack:
    title: str
    publisher: str
    stickers: tuple[Sticker, ...]
    source: str = ""
    cover: bytes | None = None

    def __post_init__(self):
        text(self.title, "pack title")
        text(self.publisher, "pack publisher", allow_empty=True)
        text(self.source, "pack source", maximum=1024, allow_empty=True)
        if not isinstance(self.stickers, tuple) or not 1 <= len(self.stickers) <= MAX_STICKERS:
            raise TransferError("A collection must contain between 1 and 500 stickers.")
        if not all(isinstance(sticker, Sticker) for sticker in self.stickers):
            raise TransferError("Invalid sticker collection.")
        if self.cover is not None and (
            not isinstance(self.cover, bytes) or not 1 <= len(self.cover) <= MAX_ASSET_BYTES
        ):
            raise TransferError("Invalid pack cover.")
        if sum(len(sticker.data) for sticker in self.stickers) + len(self.cover or b"") > MAX_PACK_BYTES:
            raise TransferError("The collection exceeds 128 MiB.")
