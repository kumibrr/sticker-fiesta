"""Read existing Telegram sticker sets and publish new sets through a bot."""

import gzip
import hashlib
import io
import json
import math
import os
import re
import zlib
from urllib.parse import quote

from PIL import Image, UnidentifiedImageError

from tools.export_wastickers import ExportError, parse_name

from . import http, media
from .model import Pack, Sticker, TransferError


API = "https://api.telegram.org"
FORMATS = {"tgs": ("animated", "application/x-tgsticker", 64 * 1024), "webm": ("video", "video/webm", 256 * 1024)}
STATIC_LIMIT = 512 * 1024
CANVAS = 512
MAX_INITIAL = 50
MAX_STICKERS = 120
MAX_LOTTIE_JSON = 2 * 1024 * 1024


def _token():
    token = os.environ.get("TELEGRAM_BOT_TOKEN", "").strip()
    if not re.fullmatch(r"[0-9]+:[a-zA-Z0-9_-]{20,}", token):
        raise TransferError("Set TELEGRAM_BOT_TOKEN to the bot token from Telegram's @BotFather.")
    return token


def _call(token, action, **kwargs):
    result = http.json_request(f"{API}/bot{token}/{action}", **kwargs)
    if not isinstance(result, dict) or result.get("ok") is not True or "result" not in result:
        raise TransferError(f"Telegram did not confirm {action}.")
    return result["result"]


def _download(token, entry):
    file_id = entry.get("file_id")
    if not isinstance(file_id, str) or not file_id:
        raise TransferError("Telegram did not provide a sticker file ID.")
    result = _call(token, "getFile", query={"file_id": file_id})
    path = result.get("file_path") if isinstance(result, dict) else None
    if (
        not isinstance(path, str)
        or not re.fullmatch(r"[a-zA-Z0-9_./-]+", path)
        or any(segment in ("", ".", "..") for segment in path.split("/"))
    ):
        raise TransferError("Telegram returned an invalid sticker file path.")
    return http.request(f"{API}/file/bot{token}/{quote(path, safe='/')}", limit=STATIC_LIMIT)


def _cover(token, thumbnail):
    if not isinstance(thumbnail, dict):
        return None
    data = _download(token, thumbnail)
    try:
        with Image.open(io.BytesIO(data), formats=["PNG", "WEBP", "JPEG"]) as image:
            if getattr(image, "is_animated", False):
                return None
            output = io.BytesIO()
            image.convert("RGBA").save(output, "PNG")
            return output.getvalue()
    except (UnidentifiedImageError, OSError, ValueError, SyntaxError, Image.DecompressionBombError):
        return None


def read(reference: str) -> Pack:
    try:
        name = parse_name(reference)
    except (ExportError, ValueError):
        raise TransferError("Use a Telegram sticker set short name or t.me/addstickers link.") from None
    token = _token()
    result = _call(token, "getStickerSet", query={"name": name})
    if not isinstance(result, dict) or not isinstance(result.get("stickers"), list):
        raise TransferError("Telegram did not provide a valid sticker set.")
    entries = result["stickers"]
    if not entries or len(entries) > 200 or not all(isinstance(entry, dict) for entry in entries):
        raise TransferError("Telegram returned an invalid sticker list.")

    stickers = []
    for index, entry in enumerate(entries, 1):
        data = _download(token, entry)
        if entry.get("is_animated"):
            kind = "tgs"
        elif entry.get("is_video"):
            kind = "webm"
        elif data.startswith(b"\x89PNG\r\n\x1a\n"):
            kind = "png"
        else:
            kind = "webp"
        emoji = entry.get("emoji")
        stickers.append(Sticker(f"Sticker {index}", data, kind, (emoji,) if isinstance(emoji, str) and emoji else ()))
    endpoint = "addemoji" if result.get("sticker_type") == "custom_emoji" else "addstickers"
    title = result.get("title") or name
    return Pack(title, "Telegram", tuple(stickers), f"https://t.me/{endpoint}/{name}", _cover(token, result.get("thumbnail")))


def _static_file(sticker):
    try:
        with Image.open(io.BytesIO(sticker.data), formats=[sticker.format.upper()]) as source:
            if getattr(source, "is_animated", False):
                raise TransferError(f"{sticker.name!r} is animated {sticker.format.upper()}. Telegram needs TGS or WEBM.")
            width, height = source.size
            if sticker.format == "webp" and max(source.size) == CANVAS and len(sticker.data) <= STATIC_LIMIT:
                source.load()
                return sticker.data
            factor = CANVAS / max(width, height)
            size = (max(1, round(width * factor)), max(1, round(height * factor)))
            image = source.convert("RGBA").resize(size, Image.Resampling.LANCZOS)
            for quality in (90, 75, 55):
                output = io.BytesIO()
                image.save(output, "WEBP", quality=quality, method=4)
                if output.tell() <= STATIC_LIMIT:
                    return output.getvalue()
            raise TransferError(f"{sticker.name!r} exceeds Telegram's 512 KiB static sticker limit after resizing.")
    except (UnidentifiedImageError, OSError, ValueError, SyntaxError, Image.DecompressionBombError):
        raise TransferError(f"{sticker.name!r} is not a readable {sticker.format.upper()} file.") from None


def _check_tgs(sticker):
    try:
        with gzip.GzipFile(fileobj=io.BytesIO(sticker.data)) as compressed:
            raw = compressed.read(MAX_LOTTIE_JSON + 1)
        if len(raw) > MAX_LOTTIE_JSON:
            raise ValueError
        animation = json.loads(raw)
        rate, start, end = (float(animation[field]) for field in ("fr", "ip", "op"))
        if (
            (animation["w"], animation["h"]) != (CANVAS, CANVAS)
            or rate not in (30, 60)
            or not all(math.isfinite(value) for value in (start, end))
            or not 0 < (end - start) / rate <= 3
            or not isinstance(animation.get("layers"), list)
            or any(isinstance(asset, dict) and "p" in asset for asset in animation.get("assets", []))
        ):
            raise ValueError
    except (ValueError, TypeError, KeyError, OSError, EOFError, zlib.error, OverflowError, RecursionError):
        raise TransferError(f"{sticker.name!r} needs a valid 512×512 TGS animation up to 3 seconds.") from None


def _prepare(sticker):
    kind = sticker.format
    if kind in ("png", "jpeg"):
        return "static", ("sticker.webp", "image/webp", _static_file(sticker))
    if kind == "webp":
        try:
            with Image.open(io.BytesIO(sticker.data), formats=["WEBP"]) as image:
                animated = image.is_animated
        except (OSError, ValueError, Image.DecompressionBombError):
            raise TransferError(f"{sticker.name!r} is not a readable WEBP file.") from None
        if not animated:
            return "static", ("sticker.webp", "image/webp", _static_file(sticker))
    if kind not in FORMATS:
        images, durations = media.frames(sticker)
        if len(images) == 1:
            static = media.encode(images, durations, "PNG", (512, 512))
            prepared = Sticker(sticker.name, static, "png", sticker.emojis, sticker.description)
            return "static", ("sticker.webp", "image/webp", _static_file(prepared))
        return "video", ("sticker.webm", "video/webm", media.telegram_video(sticker, images, durations))
    sticker_format, mime_type, limit = FORMATS[kind]
    if len(sticker.data) > limit:
        raise TransferError(f"{sticker.name!r} exceeds Telegram's {limit // 1024} KiB {kind.upper()} limit.")
    if kind == "tgs":
        _check_tgs(sticker)
    elif not sticker.data.startswith(b"\x1a\x45\xdf\xa3"):
        raise TransferError(f"{sticker.name!r} is not a valid WEBM file.")
    return sticker_format, (f"sticker.{kind}", mime_type, sticker.data)


def _stage(token, owner, sticker, prepared):
    sticker_format, file = prepared
    body, content_type = http.multipart(
        {"user_id": str(owner), "sticker_format": sticker_format}, {"sticker": file},
    )
    try:
        result = _call(token, "uploadStickerFile", method="POST", headers={"Content-Type": content_type}, data=body)
        file_id = result.get("file_id") if isinstance(result, dict) else None
        if not isinstance(file_id, str) or not file_id:
            raise TransferError("Telegram did not provide the staged sticker file ID.")
    except TransferError as error:
        raise TransferError(f"Telegram could not stage {sticker.name!r}. {error}") from None
    emoji_list = list(dict.fromkeys(sticker.emojis))[:20] or ["🙂"]
    return {"sticker": file_id, "format": sticker_format, "emoji_list": emoji_list}, result.get("file_unique_id")


def _managed_target(pack, target):
    match = re.fullmatch(r"([1-9][0-9]{0,15})/([a-zA-Z][a-zA-Z0-9_]{0,63})", target.strip())
    if not match or int(match[1]) >= 2**52:
        raise TransferError("Use Telegram destination OWNER_ID/SET_SHORT_NAME with a numeric user ID.")
    owner, name = int(match[1]), match[2]
    if "__" in name:
        raise TransferError("Telegram sticker set short names cannot contain consecutive underscores.")
    total = len(pack.stickers)
    if total > MAX_STICKERS:
        raise TransferError(f"A regular Telegram sticker set accepts at most {MAX_STICKERS} stickers.")
    token = _token()
    prepared = [_prepare(sticker) for sticker in pack.stickers]
    identity = _call(token, "getMe", method="GET")
    username = identity.get("username") if isinstance(identity, dict) else None
    if not isinstance(username, str) or not re.fullmatch(r"[a-zA-Z0-9_]+", username):
        raise TransferError("Telegram did not identify the bot username.")
    if not name.casefold().endswith(f"_by_{username.casefold()}"):
        raise TransferError(f"The Telegram destination short name must end in _by_{username}.")
    return token, owner, name, prepared


def write(pack: Pack, target: str) -> str:
    token, owner, name, prepared = _managed_target(pack, target)
    total = len(prepared)

    inputs = [_stage(token, owner, sticker, file)[0] for sticker, file in zip(pack.stickers, prepared)]
    target_url = f"https://t.me/addstickers/{name}"
    common = {"user_id": owner, "name": name}
    try:
        created = _call(token, "createNewStickerSet", method="POST", payload={
            **common, "title": pack.title.strip()[:64], "stickers": inputs[:MAX_INITIAL],
        })
        if created is not True:
            raise TransferError("Telegram did not confirm the new set.")
    except TransferError as error:
        raise TransferError(
            f"Telegram could not confirm creation of {target_url}. Check the link, set name availability, "
            f"and owner access before retrying. {error}"
        ) from None

    for index, uploaded in enumerate(inputs[MAX_INITIAL:], MAX_INITIAL):
        try:
            added = _call(token, "addStickerToSet", method="POST", payload={**common, "sticker": uploaded})
            if added is not True:
                raise TransferError("Telegram did not confirm the added sticker.")
        except TransferError as error:
            raise TransferError(
                f"Telegram created {target_url} and confirmed {index}/{total} sticker submissions. "
                f"The result for {pack.stickers[index].name!r} is unconfirmed. Check the set before retrying. {error}"
            ) from None
    return target_url


def _snapshot(token, name):
    response = _call(token, "getStickerSet", query={"name": name})
    if not isinstance(response, dict) or response.get("sticker_type") != "regular":
        raise TransferError("The Telegram update target must be an existing regular sticker set.")
    items = response.get("stickers")
    if not isinstance(items, list) or not 1 <= len(items) <= MAX_STICKERS:
        raise TransferError("Telegram did not return a valid current sticker list.")
    current = {}
    for item in items:
        if not isinstance(item, dict):
            raise TransferError("Telegram did not return a valid current sticker.")
        key, identifier = item.get("file_unique_id"), item.get("file_id")
        if not isinstance(key, str) or not key or not isinstance(identifier, str) or not identifier:
            raise TransferError("Telegram did not identify a sticker in the target set.")
        if key in current:
            raise TransferError("The Telegram target has duplicate sticker identities.")
        current[key] = item
    return response.get("title"), current


def update(pack: Pack, target: str) -> str:
    """Reconcile membership and order for an explicitly selected bot-managed set."""
    token, owner, name, prepared = _managed_target(pack, target)
    _, original = _snapshot(token, name)
    desired = {}
    staged_artwork = {}
    for sticker, file in zip(pack.stickers, prepared):
        entry, key = _stage(token, owner, sticker, file)
        if not isinstance(key, str) or not key:
            raise TransferError("Telegram did not supply a stable identity for a staged sticker.")
        if key in desired:
            raise TransferError("This collection contains duplicate sticker identities.")
        desired[key] = entry
        staged_artwork[key] = hashlib.sha256(file[1][2]).digest()
    if len(set(staged_artwork.values())) != len(desired):
        raise TransferError("This collection contains duplicate sticker artwork.")
    if desired.keys() - original.keys() and original.keys() - desired.keys():
        original_artwork = {}
        for key, item in original.items():
            if key not in desired:
                digest = hashlib.sha256(_download(token, item)).digest()
                original_artwork.setdefault(digest, key)
        desired = {
            (key if key in original else original_artwork.get(staged_artwork[key], key)): entry
            for key, entry in desired.items()
        }

    common = {"user_id": owner, "name": name}
    target_url = f"https://t.me/addstickers/{name}"
    missing = [key for key in desired if key not in original]
    obsolete = [key for key in original if key not in desired]
    additions = min(len(missing), MAX_STICKERS - len(original))
    completed = 0

    def mutate(method, **payload):
        nonlocal completed
        if _call(token, method, method="POST", payload=payload) is not True:
            raise TransferError(f"Telegram did not confirm {method}.")
        completed += 1

    try:
        # Verify the starting state again after staging, which can take several requests.
        _, current = _snapshot(token, name)
        if list(current) != list(original) or [entry["file_id"] for entry in current.values()] != [
            entry["file_id"] for entry in original.values()
        ]:
            raise TransferError("The Telegram set changed while staging the update.")
        for key in missing[:additions]:
            mutate("addStickerToSet", **common, sticker=desired[key])
        replaced = list(zip(obsolete, missing[additions:]))
        for old, new in replaced:
            mutate("replaceStickerInSet", **common, old_sticker=current[old]["file_id"], sticker=desired[new])

        title, current = _snapshot(token, name)
        expected = (set(original) - {old for old, _ in replaced}) | set(missing)
        if set(current) != expected or not desired.keys() <= current.keys():
            raise TransferError("Telegram did not confirm the expected sticker membership.")
        for key in list(current):
            if key not in desired:
                mutate("deleteStickerFromSet", sticker=current.pop(key)["file_id"])

        order = list(current)
        for position, (key, entry) in enumerate(desired.items()):
            item = current[key]
            if order[position] != key:
                mutate("setStickerPositionInSet", sticker=item["file_id"], position=position)
                order.insert(position, order.pop(order.index(key)))
            # getStickerSet exposes one associated emoji. Write the complete list
            # on retained assets even when the visible emoji is unchanged.
            if key in original:
                mutate("setStickerEmojiList", sticker=item["file_id"], emoji_list=entry["emoji_list"])
        target_title = pack.title.strip()[:64]
        if title != target_title:
            mutate("setStickerSetTitle", name=name, title=target_title)
        title, current = _snapshot(token, name)
        if list(current) != list(desired) or title != target_title:
            raise TransferError("Telegram did not confirm the final sticker order and title.")
    except TransferError as error:
        raise TransferError(
            f"Telegram confirmed {completed} edits to {target_url}. {error} Recheck the set before retrying."
        ) from None
    return target_url
