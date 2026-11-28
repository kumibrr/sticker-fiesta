"""Read a Signal sticker pack from its official share link."""

import hmac
import io
import re
from collections.abc import Iterator
from urllib.parse import parse_qsl, urlsplit

from cryptography.hazmat.primitives import hashes, padding
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from PIL import Image

from .http import request
from .model import MAX_PACK_BYTES, MAX_STICKERS, Pack, Sticker, TransferError


# Signal's browser share page uses this endpoint with publicly trusted TLS.
CDN = "https://cdn-ca.signal.org/stickers"
OBJECT_LIMIT = 1024 * 1024


def _link_parts(reference: str) -> tuple[str, bytes]:
    try:
        parsed = urlsplit(reference.strip())
        if (parsed.scheme != "https" or parsed.netloc.lower() != "signal.art"
                or parsed.path not in ("/addstickers", "/addstickers/") or parsed.query):
            raise ValueError
        fields = parse_qsl(parsed.fragment, keep_blank_values=True,
                           strict_parsing=True, max_num_fields=8)
        ids = [value for name, value in fields if name == "pack_id"]
        keys = [value for name, value in fields if name == "pack_key"]
        if (len(ids) != 1 or not re.fullmatch(r"[0-9a-fA-F]{32}", ids[0])
                or len(keys) != 1 or not re.fullmatch(r"[0-9a-fA-F]{64}", keys[0])):
            raise ValueError
    except ValueError:
        raise TransferError("Enter a Signal sticker pack share link with its full fragment.") from None
    return ids[0].lower(), bytes.fromhex(keys[0])


def _decrypt(payload: bytes, keys: bytes) -> bytes:
    # Signal's sticker envelopes store a 16-byte IV, ciphertext and a 32-byte MAC.
    if len(payload) < 64 or len(payload) % 16:
        raise TransferError("Signal returned an invalid encrypted pack object.")
    body, mac = payload[:-32], payload[-32:]
    if not hmac.compare_digest(hmac.digest(keys[32:], body, "sha256"), mac):
        raise TransferError("Could not authenticate Signal pack data. Check the pack link.")
    decryptor = Cipher(algorithms.AES(keys[:32]), modes.CBC(body[:16])).decryptor()
    unpadder = padding.PKCS7(128).unpadder()
    try:
        plaintext = decryptor.update(body[16:]) + decryptor.finalize()
        return unpadder.update(plaintext) + unpadder.finalize()
    except ValueError:
        raise TransferError("Signal returned an invalid encrypted pack object.") from None


def _varint(data: bytes, offset: int) -> tuple[int, int]:
    value = 0
    for shift in range(0, 64, 7):
        if offset >= len(data):
            break
        byte = data[offset]
        offset += 1
        if shift == 63 and byte > 1:
            break
        value |= (byte & 127) << shift
        if byte < 128:
            return value, offset
    raise TransferError("Signal returned an invalid sticker manifest.")


def _fields(data: bytes) -> Iterator[tuple[int, int, bytes | int]]:
    # Wire types used by Signal's Stickers.proto, plus unknown fixed-width fields.
    offset = 0
    while offset < len(data):
        key, offset = _varint(data, offset)
        number, wire = key >> 3, key & 7
        if not 1 <= number < 1 << 29:
            raise TransferError("Signal returned an invalid sticker manifest.")
        if wire == 0:
            value, offset = _varint(data, offset)
            yield number, wire, value
            continue
        if wire == 2:
            length, offset = _varint(data, offset)
        elif wire == 1:
            length = 8
        elif wire == 5:
            length = 4
        else:
            raise TransferError("Signal returned an invalid sticker manifest.")
        end = offset + length
        if end > len(data):
            raise TransferError("Signal returned an invalid sticker manifest.")
        if wire == 2:
            yield number, wire, data[offset:end]
        offset = end


def _sticker_metadata(data: bytes) -> tuple[int, str]:
    sticker_id, emoji = None, ""
    for number, wire, value in _fields(data):
        match number, wire:
            case 1, 0:
                sticker_id = value
            case 2, 2:
                emoji = value.decode("utf-8")
    if sticker_id is None or sticker_id >= 1 << 32:
        raise TransferError("Signal returned a sticker manifest with an invalid sticker ID.")
    return sticker_id, emoji


def _manifest(data: bytes) -> tuple[str, str, list[tuple[int, str]], int]:
    title, publisher, cover_id = "", "", None
    stickers = []
    try:
        for number, wire, value in _fields(data):
            match number, wire:
                case 1, 2:
                    title = value.decode("utf-8")
                case 2, 2:
                    publisher = value.decode("utf-8")
                case 3, 2:
                    cover_id, _ = _sticker_metadata(value)
                case 4, 2:
                    if len(stickers) == MAX_STICKERS:
                        raise TransferError(f"The Signal pack exceeds {MAX_STICKERS} stickers.")
                    stickers.append(_sticker_metadata(value))
    except UnicodeDecodeError:
        raise TransferError("Signal returned invalid text in the sticker manifest.") from None
    if not stickers:
        raise TransferError("The Signal pack contains no stickers.")
    return title or "Signal stickers", publisher, stickers, stickers[0][0] if cover_id is None else cover_id


def _image_format(data: bytes) -> str:
    try:
        with Image.open(io.BytesIO(data), formats=("PNG", "WEBP", "GIF", "JPEG")) as image:
            detected = "apng" if image.get_format_mimetype() == "image/apng" else image.format.lower()
            image.verify()
            return detected
    except (OSError, ValueError, SyntaxError, Image.DecompressionBombError):
        raise TransferError("Signal returned an unsupported or invalid sticker image.") from None


def read(reference: str) -> Pack:
    pack_id, pack_key = _link_parts(reference)
    keys = HKDF(algorithm=hashes.SHA256(), length=64, salt=bytes(32),
                info=b"Sticker Pack").derive(pack_key)
    base = f"{CDN}/{pack_id}"
    title, publisher, metadata, cover_id = _manifest(
        _decrypt(request(f"{base}/manifest.proto", limit=OBJECT_LIMIT), keys)
    )

    assets: dict[int, tuple[bytes, str]] = {}

    def asset(sticker_id):
        if sticker_id not in assets:
            data = _decrypt(request(f"{base}/full/{sticker_id}", limit=OBJECT_LIMIT), keys)
            assets[sticker_id] = (data, _image_format(data))
        return assets[sticker_id]

    cover, _ = asset(cover_id)
    pack_size = len(cover)
    stickers = []
    for sticker_id, emoji in metadata:
        data, format_name = asset(sticker_id)
        pack_size += len(data)
        if pack_size > MAX_PACK_BYTES:
            raise TransferError("The collection exceeds 128 MiB.")
        stickers.append(Sticker(f"sticker-{sticker_id}", data, format_name, (emoji,) if emoji else ()))
    return Pack(title, publisher, tuple(stickers), source="signal", cover=cover)
