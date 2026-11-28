"""Microsoft Graph beta custom emoji transfers for a configured Teams tenant."""

import base64
import os
import re
from urllib.parse import quote

from . import http
from .media import encode, frames, raster_format
from .model import MAX_PACK_BYTES, MAX_STICKERS, Pack, Sticker, TransferError


API = "https://graph.microsoft.com/beta/teamwork/messaging/customEmojis"
NAME = re.compile(r"[A-Za-z0-9_-]{1,64}")


def authorization():
    token = os.environ.get("TEAMS_GRAPH_ACCESS_TOKEN", "").strip()
    if not token:
        raise TransferError("Set TEAMS_GRAPH_ACCESS_TOKEN for the Microsoft Graph beta tenant.")
    return {"Authorization": f"Bearer {token}"}


def read(reference):
    names = tuple(dict.fromkeys(name.strip() for name in reference.split(",")))
    if not 1 <= len(names) <= MAX_STICKERS or any(not NAME.fullmatch(name) for name in names):
        raise TransferError("Enter 1–500 comma-separated Teams custom emoji names.")
    headers = authorization()
    stickers = []
    total = 0
    for name in names:
        data = http.request(f"{API}/{quote(name, safe='')}/$value", headers=headers)
        total += len(data)
        if total > MAX_PACK_BYTES:
            raise TransferError("The Teams emoji selection exceeds 128 MiB.")
        fmt = raster_format(data)
        if fmt not in {"png", "gif"}:
            raise TransferError("Microsoft Graph returned an unsupported custom emoji format.")
        stickers.append(Sticker(name, data, fmt))
    return Pack("Teams custom emoji", "Microsoft Teams", tuple(stickers), "teams-api")


def write(pack, target):
    if not re.fullmatch(r"[A-Za-z0-9_-]{1,48}", target):
        raise TransferError("Supply a Teams emoji name prefix of 1–48 letters, digits, hyphens or underscores.")
    headers = authorization()
    payloads = []
    for index, sticker in enumerate(pack.stickers, 1):
        images, durations = frames(sticker)
        format_name = "GIF" if len(images) > 1 else "PNG"
        data = encode(images, durations, format_name, (128, 128))
        if len(data) >= 256_000:
            raise TransferError(f"{sticker.name} exceeds 256 KB after preparing it for Teams.")
        payloads.append({
            "displayName": f"{target}_{index:03d}",
            "contentBytes": base64.b64encode(data).decode(),
            "contentType": "image/" + format_name.lower(),
        })
    for index, payload in enumerate(payloads):
        try:
            result = http.json_request(API, method="POST", headers=headers, payload=payload)
            if not isinstance(result, dict) or result.get("displayName") != payload["displayName"]:
                raise TransferError("Microsoft Graph did not confirm the uploaded emoji.")
        except TransferError as error:
            raise TransferError(
                f"Teams confirmed {index}/{len(payloads)} uploads. Check the tenant before retrying. {error}"
            ) from None
    return f"Uploaded {len(payloads)} custom emoji to Teams with prefix {target}."
