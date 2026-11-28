"""Transfer sticker packs through Matrix v1.19 room image-pack state."""

import json
import os
import re
from io import BytesIO
from urllib.parse import quote, unquote, urlsplit

from PIL import Image

from . import media
from .http import json_request, request
from .model import MAX_PACK_BYTES, MAX_STICKERS, Pack, Sticker, TransferError, text


EVENT_TYPE = "m.room.image_pack"
EVENT_SIZE = 65_536
IMAGE_FORMATS = {"PNG": "png", "JPEG": "jpeg", "WEBP": "webp", "GIF": "gif"}
SHORTCODE = re.compile(r"[A-Za-z0-9_-]+")
NON_SHORTCODE = re.compile(r"[^A-Za-z0-9_-]+")
MEDIA_TYPE = {
    "png": "image/png", "apng": "image/apng", "jpeg": "image/jpeg",
    "webp": "image/webp", "gif": "image/gif",
}
MXC = re.compile(r"mxc://(\[[A-Fa-f0-9:.]+\](?::[0-9]+)?|[A-Za-z0-9.-]+(?::[0-9]+)?)/([A-Za-z0-9_-]+)")


def _room(reference):
    encoded_room_id, _, encoded_key = reference.removeprefix("matrix:").partition("#")
    try:
        room_id = unquote(encoded_room_id, errors="strict")
        state_key = unquote(encoded_key, errors="strict")
        valid_room = room_id.startswith("!") and 1 < len(room_id.encode()) <= 255
        valid_key = len(state_key.encode()) <= 255
    except UnicodeError:
        raise TransferError("Matrix room or state key is not valid UTF-8.") from None
    if not valid_room or any(character.isspace() for character in room_id):
        raise TransferError("Use a Matrix room ID starting with !, followed by an optional #state-key.")
    if not valid_key or any(ord(character) < 32 or ord(character) == 127 for character in room_id + state_key):
        raise TransferError("Matrix state keys are limited to 255 UTF-8 bytes and must be printable.")
    room_path = f"/_matrix/client/v3/rooms/{quote(room_id, safe='')}/state/"
    # Literal dot segments are normalized by some HTTP clients and proxies.
    encoded_key = "%2E" * len(state_key) if state_key in (".", "..") else quote(state_key, safe="")
    return room_id, state_key, room_path, room_path + EVENT_TYPE + "/" + encoded_key


def _config():
    server = os.environ.get("MATRIX_HOMESERVER", "").rstrip("/")
    token = os.environ.get("MATRIX_ACCESS_TOKEN", "")
    try:
        url = urlsplit(server)
        valid = url.scheme == "https" and url.hostname and url.port != 0 and url.username is None
    except ValueError:
        valid = False
    if not valid or "?" in server or "#" in server or any(character.isspace() for character in server):
        raise TransferError("Set MATRIX_HOMESERVER to the HTTPS URL for your Matrix account's homeserver.")
    if not token or any(not 33 <= ord(character) <= 126 for character in token):
        raise TransferError("Set MATRIX_ACCESS_TOKEN to your Matrix account's access token.")
    return server, {"Authorization": f"Bearer {token}"}


def _media_path(uri):
    match = MXC.fullmatch(uri) if isinstance(uri, str) else None
    if match:
        server_name, media_id = match.groups()
        try:
            port = urlsplit(uri).port
            if port != 0:
                return f"/_matrix/client/v1/media/download/{quote(server_name, safe='')}/{media_id}"
        except ValueError:
            pass
    raise TransferError("Matrix image packs require valid mxc:// media URLs.")


def _image_info(data):
    try:
        with Image.open(BytesIO(data), formats=list(IMAGE_FORMATS)) as image:
            animated = getattr(image, "is_animated", False)
            image_format = "apng" if image.get_format_mimetype() == "image/apng" else IMAGE_FORMATS[image.format]
            width, height = image.size
            if image.format == "PNG":
                image.verify()
            else:
                image.load()
    except (OSError, ValueError, SyntaxError, Image.DecompressionBombError):
        raise TransferError("Matrix supports valid PNG, APNG, JPEG, WebP and GIF images.") from None
    return image_format, {"mimetype": MEDIA_TYPE[image_format], "size": len(data), "w": width, "h": height,
                          "is_animated": animated}


def _room_default(server, headers, room_path, event, key):
    try:
        state = json_request(server + room_path + event, headers=headers)
    except TransferError:
        return None
    return state.get(key) if isinstance(state, dict) else None


def read(reference: str) -> Pack:
    room_id, state_key, room_path, event_path = _room(reference)
    server, headers = _config()
    state = json_request(server + event_path, headers=headers)
    images = state.get("images") if isinstance(state, dict) else None
    if not isinstance(images, dict) or not 1 <= len(images) <= MAX_STICKERS:
        raise TransferError(f"A Matrix room image pack must contain between 1 and {MAX_STICKERS} images for transfer.")
    metadata = state.get("pack", {})
    if not isinstance(metadata, dict):
        raise TransferError("Matrix returned invalid room image pack metadata.")

    entries = []
    for name, item in images.items():
        if not isinstance(item, dict):
            raise TransferError("Matrix returned an invalid room image pack entry.")
        text(name, "sticker name")
        description = text(item.get("body", ""), "sticker description", maximum=1024, allow_empty=True)
        entries.append((name, _media_path(item.get("url")), description))
    title = metadata.get("display_name") or _room_default(server, headers, room_path, "m.room.name", "name")
    title = text(title or room_id, "pack title")
    publisher = text(metadata.get("attribution", ""), "pack publisher", allow_empty=True)
    avatar = metadata.get("avatar_url") or _room_default(server, headers, room_path, "m.room.avatar", "url")
    cover_path = _media_path(avatar) if avatar else None

    cache = {}

    def get(path):
        if path not in cache:
            data = request(server + path, headers=headers, follow_redirects=True)
            image_format, _ = _image_info(data)
            cache[path] = data, image_format
        return cache[path]

    stickers = []
    size = 0
    for name, path, description in entries:
        data, image_format = get(path)
        size += len(data)
        if size > MAX_PACK_BYTES:
            raise TransferError("The collection exceeds 128 MiB.")
        stickers.append(Sticker(name, data, image_format, description=description))
    cover = get(cover_path)[0] if cover_path else None
    source = "matrix:" + room_id + ("#" + state_key if state_key else "")
    return Pack(title, publisher, tuple(stickers), source, cover)


def _shortcode(name, images):
    base = name
    if SHORTCODE.fullmatch(base) is None:
        base = NON_SHORTCODE.sub("-", base).strip("-")
    base = (base or "sticker")[:100]
    name = base
    index = 2
    while name in images:
        suffix = f"-{index}"
        name = base[:100 - len(suffix)] + suffix
        index += 1
    return name


def _check_event_size(content):
    try:
        size = len(json.dumps(content, ensure_ascii=False, separators=(",", ":")).encode())
    except UnicodeError:
        raise TransferError("The Matrix image pack contains invalid UTF-8 metadata.") from None
    if size >= EVENT_SIZE:
        raise TransferError("The pack metadata is too large for a Matrix room state event. Use a smaller pack.")


def write(pack: Pack, target: str) -> str:
    _, _, _, event_path = _room(target)
    server, headers = _config()
    images = {}
    metadata = {"display_name": pack.title, "usage": ["sticker"]}
    if pack.publisher:
        metadata["attribution"] = pack.publisher
    content = {"images": images, "pack": metadata}
    assets = []
    for sticker in pack.stickers:
        data = sticker.data
        if sticker.format not in MEDIA_TYPE:
            frames, durations = media.frames(sticker)
            data = media.encode(frames, durations, "PNG", (512, 512))
        image_format, info = _image_info(data)
        shortcode = _shortcode(sticker.name, images)
        image = {"url": "mxc://s/a", "info": info, "body": sticker.description or sticker.name}
        images[shortcode] = image
        assets.append((image, "url", f"{shortcode}.{image_format}", info["mimetype"], data))
    if pack.cover is not None:
        image_format, info = _image_info(pack.cover)
        metadata["avatar_url"] = "mxc://s/a"
        assets.append((metadata, "avatar_url", f"cover.{image_format}", info["mimetype"], pack.cover))
    # Validate the minimum event content size before uploads, then check the real MXC URLs.
    _check_event_size(content)

    config = json_request(server + "/_matrix/client/v1/media/config", headers=headers)
    if not isinstance(config, dict):
        raise TransferError("Matrix returned invalid media settings.")
    maximum = config.get("m.upload.size")
    if type(maximum) is int and any(len(data) > maximum for _, _, _, _, data in assets):
        raise TransferError(f"An image exceeds the Matrix homeserver's upload limit of {maximum} bytes.")

    uploaded = {}
    for entry, key, filename, media_type, data in assets:
        if data not in uploaded:
            response = json_request(
                server + "/_matrix/media/v3/upload", method="POST",
                headers={**headers, "Content-Type": media_type}, data=data, query={"filename": filename},
            )
            uri = response.get("content_uri") if isinstance(response, dict) else None
            _media_path(uri)
            uploaded[data] = uri
        entry[key] = uploaded[data]

    _check_event_size(content)
    response = json_request(server + event_path, method="PUT", headers=headers, payload=content)
    event_id = response.get("event_id") if isinstance(response, dict) else None
    if not isinstance(event_id, str) or not event_id.startswith("$"):
        raise TransferError("Matrix did not return the published room image pack's event ID.")
    return event_id
