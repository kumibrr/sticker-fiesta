"""Import an already received WhatsApp Cloud API webhook or media ID."""

import base64
import hashlib
import hmac
import json
import os
import re
from pathlib import Path
from urllib.parse import urlsplit

from . import http, whatsapp
from .media import raster_format
from .model import MAX_PACK_BYTES, MAX_STICKERS, Pack, Sticker, TransferError


def media(sticker, *, phone_number_id=None, token=None, version=None):
    if token is None:
        token = os.environ.get("WHATSAPP_ACCESS_TOKEN", "").strip()
    if not token:
        raise TransferError("Set WHATSAPP_ACCESS_TOKEN with access to the receiving business number.")
    media_id = sticker.get("id")
    if not isinstance(media_id, str) or not re.fullmatch(r"[0-9]{1,30}", media_id):
        raise TransferError("Invalid WhatsApp Business media ID.")
    if version is None:
        version = os.environ.get("WHATSAPP_GRAPH_API_VERSION", "v27.0")
    if not re.fullmatch(r"v[0-9]{1,3}\.0", version):
        raise TransferError("Set a valid WHATSAPP_GRAPH_API_VERSION.")
    headers = {"Authorization": f"Bearer {token}"}
    options = {"query": {"phone_number_id": phone_number_id}} if phone_number_id else {}
    metadata = http.json_request(f"https://graph.facebook.com/{version}/{media_id}", headers=headers, **options)
    if not isinstance(metadata, dict) or not isinstance(metadata.get("url"), str):
        raise TransferError("Meta did not return a sticker media URL.")
    url = metadata["url"]
    parsed = urlsplit(url)
    if parsed.scheme != "https" or parsed.netloc != "lookaside.fbsbx.com":
        raise TransferError("Meta did not return a supported sticker media host.")
    data = http.request(url, headers=headers)
    remote_hash = metadata.get("sha256") or sticker.get("sha256")
    if remote_hash is not None:
        expected = hashlib.sha256(data).digest()
        expected_b64 = base64.b64encode(expected).decode().rstrip("=")
        if not isinstance(remote_hash, str) or not (
            hmac.compare_digest(remote_hash.lower(), expected.hex())
            or hmac.compare_digest(remote_hash.rstrip("="), expected_b64)
        ):
            raise TransferError("The WhatsApp Business sticker did not match its media hash.")
    mime_type = metadata.get("mime_type") or sticker.get("mime_type")
    fmt = whatsapp.MEDIA_TYPES.get(mime_type)
    if fmt == "webp" and raster_format(data) != "webp":
        raise TransferError("The WhatsApp Business attachment is not a WebP sticker.")
    if fmt is None:
        raise TransferError("The WhatsApp Business attachment is not a supported sticker.")
    return data, fmt


def messages(reference):
    if reference.startswith("media:"):
        return ({"type": "sticker", "sticker": {"id": reference[6:]}},)
    try:
        with Path(reference).expanduser().open("rb") as file:
            data = file.read(1024 * 1024 + 1)
        if len(data) > 1024 * 1024:
            raise TransferError("The WhatsApp webhook file exceeds 1 MiB.")
        payload = json.loads(data)
        if payload.get("object") != "whatsapp_business_account":
            raise TransferError("Select a WhatsApp Business webhook payload.")
        return tuple(
            message for entry in payload["entry"]
            for change in entry["changes"] if change.get("field") == "messages"
            for message in change["value"].get("messages", [])
        )
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        raise TransferError("Could not read the WhatsApp Business webhook file.") from None


def read(reference):
    inbound = messages(reference)
    links, selections = [], []
    for message in inbound:
        if not isinstance(message, dict):
            raise TransferError("Invalid WhatsApp Business message.")
        if message.get("type") == "text":
            body = message.get("text")
            value = body.get("body", "").strip() if isinstance(body, dict) else ""
            try:
                links.append(whatsapp.parse_link(value))
            except TransferError:
                continue
        elif message.get("type") == "sticker" and isinstance(message.get("sticker"), dict):
            selections.append(message["sticker"])
    if links:
        if len(set(links)) != 1 or selections:
            raise TransferError("Select webhook messages for one pack link or one set of stickers.")
        return whatsapp.pack_from_catalog(whatsapp.catalog(links[0]))
    if not selections or len(selections) > MAX_STICKERS:
        raise TransferError("The webhook needs one public pack link or between 1 and 500 stickers.")
    sender_ids = {message.get("from") for message in inbound if message.get("type") == "sticker"}
    if len(sender_ids) > 1:
        raise TransferError("Select sticker messages from just one sender.")
    stickers = []
    total = 0
    for index, sticker in enumerate(selections, 1):
        data, fmt = media(sticker)
        total += len(data)
        if total > MAX_PACK_BYTES:
            raise TransferError("The WhatsApp Business sticker batch exceeds 128 MiB.")
        if len(selections) == 1:
            matched = whatsapp.identify_public_pack(data, fmt)
            if matched is not None:
                return matched
        stickers.append(Sticker(f"Sticker {index}", data, fmt))
    return Pack("WhatsApp Business stickers", "", tuple(stickers), "whatsapp-business")
