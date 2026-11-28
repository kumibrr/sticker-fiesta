"""Read user-supplied WhatsApp archives or public catalog packs."""

import base64
import binascii
import hashlib
import hmac
import io
import json
import re
import zipfile
from urllib.parse import urlsplit

from PIL import Image

from . import archives, http
from .media import raster_format
from .model import MAX_PACK_BYTES, MAX_STICKERS, Pack, Sticker, TransferError


CATALOG = "https://static.whatsapp.net/sticker"
CATALOG_HOSTS = {"wa.me", "api.whatsapp.com", "www.whatsapp.com"}
PACK_ID = re.compile(r"[a-zA-Z0-9_-]{1,128}")
MEDIA_TYPES = {"image/webp": "webp", "application/was": "was"}


def parse_link(value):
    try:
        url = urlsplit(value)
    except ValueError:
        raise TransferError("Enter a valid WhatsApp pack link.") from None
    if url.scheme != "https" or url.netloc not in CATALOG_HOSTS or url.fragment:
        raise TransferError("Enter a WhatsApp https://wa.me/stickerpack/ link.")
    match = re.fullmatch(r"/stickerpack/([a-zA-Z0-9_-]{1,128})/?", url.path)
    if not match:
        raise TransferError("Enter a WhatsApp https://wa.me/stickerpack/ link.")
    return match[1]


def catalog(pack_id):
    if not PACK_ID.fullmatch(pack_id):
        raise TransferError("Invalid WhatsApp pack ID.")
    response = http.json_request(CATALOG, query={
        "lottie": 1, "cat": "sticker_pack_data", "id": pack_id, "lg": "en",
    })
    if not isinstance(response, list) or len(response) != 1 or not isinstance(response[0], dict):
        raise TransferError("WhatsApp did not return a single public catalog pack.")
    pack = response[0]
    if pack.get("sticker-pack-id") != pack_id:
        raise TransferError("WhatsApp returned a different catalog pack.")
    items = pack.get("stickers")
    if not isinstance(items, list) or not 1 <= len(items) <= MAX_STICKERS:
        raise TransferError("WhatsApp did not return a valid sticker list.")
    return pack


def binary_field(value):
    if not isinstance(value, str):
        raise TransferError("WhatsApp did not supply valid media integrity metadata.")
    try:
        decoded = base64.b64decode(value, validate=True)
    except (binascii.Error, ValueError):
        raise TransferError("WhatsApp did not supply valid media integrity metadata.") from None
    if len(decoded) != 32:
        raise TransferError("WhatsApp did not supply valid media integrity metadata.")
    return decoded


def download(item):
    from cryptography.hazmat.primitives import hashes, padding
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
    from cryptography.hazmat.primitives.kdf.hkdf import HKDF

    if not isinstance(item, dict):
        raise TransferError("WhatsApp returned an invalid sticker entry.")
    path = item.get("direct-path")
    if not isinstance(path, str) or not path.startswith("/v/") or "#" in path:
        raise TransferError("WhatsApp did not provide a usable catalog media path.")
    fmt = MEDIA_TYPES.get(item.get("mimetype"))
    if not fmt:
        raise TransferError("WhatsApp returned an unsupported sticker format.")
    media_key = binary_field(item.get("media-key"))
    file_hash = binary_field(item.get("file-hash"))
    enc_hash = binary_field(item.get("enc-file-hash"))
    encrypted = http.request("https://mmg.whatsapp.net" + path)
    if len(encrypted) <= 10 or not hmac.compare_digest(hashlib.sha256(encrypted).digest(), enc_hash):
        raise TransferError("WhatsApp sticker ciphertext did not pass its integrity check.")
    keys = HKDF(algorithm=hashes.SHA256(), length=80, salt=None, info=b"WhatsApp Image Keys").derive(media_key)
    iv, cipher_key, mac_key = keys[:16], keys[16:48], keys[48:80]
    ciphertext, tag = encrypted[:-10], encrypted[-10:]
    if not hmac.compare_digest(tag, hmac.digest(mac_key, iv + ciphertext, "sha256")[:10]):
        raise TransferError("WhatsApp sticker authentication failed.")
    try:
        cipher = Cipher(algorithms.AES(cipher_key), modes.CBC(iv)).decryptor()
        unpad = padding.PKCS7(128).unpadder()
        data = unpad.update(cipher.update(ciphertext) + cipher.finalize()) + unpad.finalize()
    except ValueError:
        raise TransferError("WhatsApp returned invalid encrypted sticker data.") from None
    if not hmac.compare_digest(hashlib.sha256(data).digest(), file_hash):
        raise TransferError("WhatsApp sticker did not pass its plaintext integrity check.")
    if fmt == "webp" and raster_format(data) != "webp":
        raise TransferError("WhatsApp returned a different media format.")
    return data, fmt


def pack_from_catalog(metadata):
    result = []
    total = 0
    for index, item in enumerate(metadata["stickers"], 1):
        data, fmt = download(item)
        total += len(data)
        if total > MAX_PACK_BYTES:
            raise TransferError("WhatsApp catalog pack exceeds 128 MiB.")
        emojis = item.get("emojis") or []
        if not isinstance(emojis, list):
            raise TransferError("WhatsApp returned an invalid emoji list.")
        result.append(Sticker(f"Sticker {index}", data, fmt, tuple(emojis),
                              item.get("accessibility-text") or ""))
    return Pack(metadata.get("name"), metadata.get("publisher") or "", tuple(result),
                f'https://wa.me/stickerpack/{metadata["sticker-pack-id"]}')


def read(reference):
    if reference.startswith(("https://", "http://")):
        return pack_from_catalog(catalog(parse_link(reference)))
    return archives.read(reference, chat_export=True)


def metadata_from_webp(data):
    try:
        with Image.open(io.BytesIO(data)) as image:
            exif = image.info.get("exif", b"")
        if exif.startswith(b"Exif\x00\x00"):
            exif = exif[6:]
        byte_order = {b"II": "little", b"MM": "big"}.get(exif[:2])
        if byte_order is None or len(exif) < 8:
            return {}
        def word(offset, size):
            return int.from_bytes(exif[offset:offset + size], byte_order)
        start = word(4, 4)
        if word(2, 2) != 42 or not 8 <= start <= len(exif) - 2:
            return {}
        count = word(start, 2)
        first = start + 2
        if count > 128 or first + count * 12 > len(exif):
            return {}
        for offset in range(first, first + count * 12, 12):
            if word(offset, 2) != 0x5741:
                continue
            field_type, size = word(offset + 2, 2), word(offset + 4, 4)
            if field_type not in {1, 2, 7} or not 1 <= size <= 4096:
                return {}
            data_at = offset + 8 if size <= 4 else word(offset + 8, 4)
            if data_at + size > len(exif):
                return {}
            metadata = json.loads(exif[data_at:data_at + size].rstrip(b"\0"))
            return metadata if isinstance(metadata, dict) else {}
    except (OSError, ValueError, TypeError, RecursionError, Image.DecompressionBombError):
        return {}
    return {}


def metadata_from_was(data):
    try:
        with zipfile.ZipFile(io.BytesIO(data)) as archive:
            override = "animation/animation.json.overridden_metadata"
            path = override if override in archive.namelist() else "animation/animation.json"
            if archive.getinfo(path).file_size > 2 * 1024 * 1024:
                return {}
            metadata = json.loads(archive.read(path))
            if path != override:
                metadata = metadata.get("metadata", {}).get("customProps", {})
            return metadata if isinstance(metadata, dict) else {}
    except (zipfile.BadZipFile, KeyError, OSError, AttributeError, ValueError, RecursionError):
        return {}


def identify_public_pack(data, fmt):
    if fmt == "webp":
        metadata = metadata_from_webp(data)
    elif fmt == "was":
        metadata = metadata_from_was(data)
    else:
        return None
    pack_id = metadata.get("sticker-pack-id")
    if not isinstance(pack_id, str) or not PACK_ID.fullmatch(pack_id):
        return None
    try:
        matched = catalog(pack_id)
    except TransferError:
        return None
    digest = hashlib.sha256(data).digest()
    for item in matched["stickers"]:
        if isinstance(item, dict) and hmac.compare_digest(binary_field(item.get("file-hash")), digest):
            return pack_from_catalog(matched)
    return None
