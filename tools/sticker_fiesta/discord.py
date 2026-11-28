"""Read and add custom guild stickers with the Discord Bot API."""

import io
import json
import math
import os
import re
import unicodedata

from PIL import Image, ImageSequence, UnidentifiedImageError

from tools.export_wastickers import square

from . import http, media
from .model import Pack, Sticker, TransferError


API = "https://discord.com/api/v10"
CDN = "https://cdn.discordapp.com/stickers"
MEDIA = "https://media.discordapp.net/stickers"
SNOWFLAKE = r"[1-9][0-9]{0,19}"
FILE_FORMATS = {1: "png", 2: "apng", 3: "lottie", 4: "gif"}
UPLOAD_LIMIT = 512 * 1024
CANVAS = 320
TIER_CAPACITIES = {0: 5, 1: 15, 2: 30, 3: 60}


def _headers():
    token = os.environ.get("DISCORD_BOT_TOKEN", "").strip()
    if not token or not re.fullmatch(r"[a-zA-Z0-9_.-]+", token):
        raise TransferError("Set DISCORD_BOT_TOKEN to the token from the Discord Developer Portal.")
    return {
        "Authorization": f"Bot {token}",
        "User-Agent": "DiscordBot (https://discord.com, 1.0) StickerFiesta/1.0",
    }


def _guild_and_stickers(guild_id, headers):
    guild_url = f"{API}/guilds/{guild_id}"
    guild = http.json_request(guild_url, headers=headers)
    entries = http.json_request(f"{guild_url}/stickers", headers=headers)
    if not isinstance(guild, dict) or not isinstance(guild.get("name"), str):
        raise TransferError("Discord did not return valid guild information.")
    if not isinstance(entries, list) or not all(
        isinstance(entry, dict)
        and re.fullmatch(SNOWFLAKE, str(entry.get("id", "")))
        and isinstance(entry.get("name"), str)
        for entry in entries
    ):
        raise TransferError("Discord did not return a valid guild sticker list.")
    return guild, entries


def _emoji_tags(tags):
    if not isinstance(tags, str):
        return ()
    emojis = []
    for tag in tags.split(","):
        tag = tag.strip()
        try:
            tag = unicodedata.lookup(tag.strip(":").replace("_", " ").upper())
        except KeyError:
            pass
        if 0 < len(tag) <= 32 and any(unicodedata.category(char) == "So" or char == "\u20e3" for char in tag):
            if tag not in emojis:
                emojis.append(tag)
    return tuple(emojis[:32])


def read(reference: str) -> Pack:
    match = re.fullmatch(rf"({SNOWFLAKE})(?:/({SNOWFLAKE}(?:,{SNOWFLAKE})*))?", reference.strip())
    if not match:
        raise TransferError("Use the numeric Discord server ID or SERVER_ID/STICKER_ID[,STICKER_ID].")
    guild_id, selection = match.groups()
    guild, entries = _guild_and_stickers(guild_id, _headers())
    if selection:
        selected_ids = list(dict.fromkeys(selection.split(",")))
        catalog = {str(entry["id"]): entry for entry in entries}
        missing = [sticker_id for sticker_id in selected_ids if sticker_id not in catalog]
        if missing:
            raise TransferError(f"Discord guild {guild_id} has no stickers with ID {', '.join(missing)}.")
        entries = [catalog[sticker_id] for sticker_id in selected_ids]
    if not entries:
        raise TransferError("The Discord server has no custom stickers.")

    stickers = []
    for entry in entries:
        sticker_id, name = entry["id"], entry["name"]
        file_format = entry.get("format_type")
        if type(file_format) is not int or file_format not in FILE_FORMATS:
            raise TransferError(f"Discord sticker {name!r} has an unsupported file format.")
        kind = FILE_FORMATS[file_format]
        if kind == "gif":
            url = f"{MEDIA}/{sticker_id}.gif"
        else:
            extension = "json" if kind == "lottie" else "png"
            url = f"{CDN}/{sticker_id}.{extension}"
        data = http.request(url, limit=UPLOAD_LIMIT)
        stickers.append(Sticker(name, data, kind, _emoji_tags(entry.get("tags")), entry.get("description") or ""))
    return Pack(guild["name"], "Discord", tuple(stickers), f"https://discord.com/channels/{guild_id}")


def _lottie(sticker):
    try:
        document = json.loads(sticker.data)
        fps, start, end = (float(document[field]) for field in ("fr", "ip", "op"))
        if not all(math.isfinite(value) for value in (fps, start, end)) or fps <= 0:
            raise ValueError
        if (
            (document["w"], document["h"]) != (CANVAS, CANVAS)
            or not 0 < (end - start) / fps <= 5
            or not isinstance(document.get("layers"), list)
            or any(isinstance(asset, dict) and "p" in asset for asset in document.get("assets", []))
        ):
            raise ValueError
    except (ValueError, TypeError, KeyError, OverflowError, RecursionError):
        raise TransferError(f"{sticker.name!r} must be a self-contained 320×320 Lottie animation up to 5 seconds.") from None
    return "sticker.json", "application/json", sticker.data


def _frame_times(image, name):
    elapsed = 0
    for frame in ImageSequence.Iterator(image):
        frame.load()
        duration = max(10, frame.info.get("duration", 0))
        elapsed += duration
        if elapsed > 5000:
            raise TransferError(f"{name!r} exceeds Discord's 5-second animation limit.")
        yield duration


def _upload_file(sticker):
    kind = sticker.format
    if kind in ("tgs", "webm", "was"):
        return _rasterized_file(sticker)
    if kind == "lottie":
        if len(sticker.data) > UPLOAD_LIMIT:
            raise TransferError(f"{sticker.name!r} exceeds Discord's 512 KiB sticker limit.")
        return _lottie(sticker)

    expected = "PNG" if kind == "apng" else kind.upper()
    try:
        with Image.open(io.BytesIO(sticker.data), formats=[expected]) as image:
            if kind in ("apng", "gif") and image.size == (CANVAS, CANVAS) and len(sticker.data) <= UPLOAD_LIMIT:
                sum(_frame_times(image, sticker.name))
                filename, mime = ("sticker.png", "image/png") if kind == "apng" else ("sticker.gif", "image/gif")
                return filename, mime, sticker.data
            if getattr(image, "is_animated", False):
                return _rasterized_file(sticker)
            else:
                output = io.BytesIO()
                square(image, CANVAS).save(output, "PNG", optimize=True)
                data = output.getvalue()
            if len(data) > UPLOAD_LIMIT:
                raise TransferError(f"{sticker.name!r} exceeds Discord's 512 KiB sticker limit after resizing.")
            return "sticker.png", "image/png", data
    except (UnidentifiedImageError, OSError, ValueError, TypeError, SyntaxError, Image.DecompressionBombError):
        raise TransferError(f"{sticker.name!r} is not a readable {kind.upper()} file.") from None


def _rasterized_file(sticker):
    frames, durations = media.frames(sticker)
    if len(frames) > 1 and sum(durations) > 5000:
        raise TransferError(f"{sticker.name!r} exceeds Discord's 5-second animation limit.")
    data = media.encode(frames, durations, "PNG", (CANVAS, CANVAS))
    if len(data) > UPLOAD_LIMIT:
        raise TransferError(f"{sticker.name!r} exceeds Discord's 512 KiB sticker limit after conversion.")
    return "sticker.png", "image/png", data


def _prepare(pack):
    uploads = []
    names = set()
    for index, sticker in enumerate(pack.stickers, 1):
        base = sticker.name[:30].strip()
        if len(base) < 2:
            base = f"Sticker {index}"
        name = base
        counter = 1
        while name.casefold() in names:
            counter += 1
            suffix = f" {counter}"
            name = base[:30 - len(suffix)].rstrip() + suffix
        names.add(name.casefold())
        description = sticker.description[:100].strip()
        fields = {
            "name": name,
            "description": description if len(description) >= 2 else "",
            "tags": sticker.emojis[0] if sticker.emojis else "smile",
        }
        uploads.append((fields, _upload_file(sticker)))
    return uploads


def write(pack: Pack, target: str) -> str:
    guild_id = target.strip()
    if not re.fullmatch(SNOWFLAKE, guild_id):
        raise TransferError("Use the numeric Discord server ID as the destination.")
    headers = _headers()
    uploads = _prepare(pack)
    guild, current = _guild_and_stickers(guild_id, headers)
    existing = {entry["name"].casefold() for entry in current}
    conflicts = [fields["name"] for fields, _ in uploads if fields["name"].casefold() in existing]
    if conflicts:
        raise TransferError(f"Discord guild {guild_id} already has matching sticker names ({', '.join(conflicts)}).")

    features = guild.get("features", [])
    tier = guild.get("premium_tier", 0)
    if not isinstance(features, list) or type(tier) is not int:
        raise TransferError("Discord did not return valid guild features or boost tier.")
    if any(filename.endswith(".json") for _, (filename, _, _) in uploads):
        if not any(feature in features for feature in ("VERIFIED", "PARTNERED")):
            raise TransferError("Discord permits Lottie sticker uploads only for Verified or Partnered servers.")
    capacity = TIER_CAPACITIES.get(tier)
    if capacity is not None and "MORE_STICKERS" not in features:
        slots = max(0, capacity - len(current))
        if len(uploads) > slots:
            raise TransferError(f"Discord guild {guild_id} has {slots} sticker slots free for {len(uploads)} stickers.")

    created = []
    for fields, file in uploads:
        data, content_type = http.multipart(fields, {"file": file})
        name = fields["name"]
        try:
            result = http.json_request(
                f"{API}/guilds/{guild_id}/stickers", method="POST",
                headers={**headers, "Content-Type": content_type}, data=data,
            )
            if not isinstance(result, dict) or not result.get("id"):
                raise TransferError("Discord did not confirm the created sticker.")
        except TransferError as error:
            completed = ", ".join(created) if created else "none"
            raise TransferError(
                f"Discord guild {guild_id} confirmed {len(created)}/{len(uploads)} stickers ({completed}). "
                f"The result for {name!r} is unconfirmed. Check the guild before retrying. {error}"
            ) from None
        created.append(name)
    return f"https://discord.com/channels/{guild_id}"
