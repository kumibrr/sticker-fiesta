"""Publish original, authorized animations through GIPHY's upload API."""

import io
import os
import re
import tempfile
from pathlib import Path

from PIL import Image

from . import http
from .model import MAX_PACK_BYTES, TransferError
from .receivers import prepared_artwork


def write(pack, target):
    token = os.environ.get("GIPHY_API_KEY", "").strip()
    if not token:
        raise TransferError("Set GIPHY_API_KEY for the GIPHY upload API.")
    channel = os.environ.get("GIPHY_CHANNEL", "").strip()
    tags = "" if target == "-" else ",".join(tag.strip() for tag in target.split(",") if tag.strip())
    if len(tags) > 512 or any(ord(character) < 32 for character in tags):
        raise TransferError("Supply comma-separated GIPHY tags or - for no tags.")
    fields = {"api_key": token}
    if channel:
        fields["username"] = channel
    if tags:
        fields["tags"] = tags

    with tempfile.TemporaryDirectory(prefix="sticker-fiesta-giphy-") as directory:
        uploads = []
        total = 0
        for index, (sticker, _, artwork, _) in enumerate(prepared_artwork(pack, "giphy"), 1):
            with Image.open(io.BytesIO(artwork)) as gif:
                if not gif.is_animated:
                    raise TransferError(f"{sticker.name} is static. GIPHY's upload API expects animated GIF or video.")
            total += len(artwork)
            if total > MAX_PACK_BYTES:
                raise TransferError("The prepared GIPHY artwork exceeds 128 MiB.")
            path = Path(directory) / f"sticker-{index:03d}.gif"
            path.write_bytes(artwork)
            uploads.append(path)
        ids = []
        for path in uploads:
            try:
                body, content_type = http.multipart(fields, {"file": (path.name, "image/gif", path.read_bytes())})
                reply = http.json_request("https://upload.giphy.com/v1/gifs", method="POST", data=body,
                                          headers={"Content-Type": content_type})
                data = reply.get("data") if isinstance(reply, dict) else None
                item = data.get("id") if isinstance(data, dict) else None
                if not isinstance(item, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,100}", item):
                    raise TransferError("GIPHY did not confirm the upload with an asset ID.")
            except TransferError as error:
                accepted = ", ".join(ids) or "none"
                raise TransferError(f"GIPHY confirmed {len(ids)}/{len(uploads)} uploads ({accepted}). {error}") from None
            ids.append(item)
    return "GIPHY upload IDs: " + ", ".join(ids)
