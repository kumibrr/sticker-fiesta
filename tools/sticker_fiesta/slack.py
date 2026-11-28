"""Transfer Slack custom emoji through its documented APIs."""

import os
import re
import time
from urllib.parse import urlsplit

from . import http
from .media import raster_format
from .model import MAX_PACK_BYTES, MAX_STICKERS, Pack, Sticker, TransferError
from .receivers import prepared_artwork


NAME = re.compile(r"[a-zA-Z0-9_+\-]{1,100}")
EMOJI_HOSTS = {"emoji.slack-edge.com", "my.slack.com"}


def read(reference):
    token = os.environ.get("SLACK_BOT_TOKEN", "").strip()
    if not token:
        raise TransferError("Set SLACK_BOT_TOKEN to a token with emoji:read.")
    reply = http.json_request("https://slack.com/api/emoji.list", headers={"Authorization": f"Bearer {token}"})
    if not isinstance(reply, dict) or reply.get("ok") is not True or not isinstance(reply.get("emoji"), dict):
        raise TransferError("Slack could not list workspace emoji. Check the token and emoji:read scope.")
    emoji = reply["emoji"]
    names = sorted(name for name, value in emoji.items() if isinstance(value, str) and
                   not value.startswith("alias:")) if reference == "all" else list(dict.fromkeys(reference.split(",")))
    if not 1 <= len(names) <= MAX_STICKERS:
        raise TransferError("Choose 1–500 Slack custom emoji by name.")
    stickers = []
    total = 0
    for name in names:
        if not NAME.fullmatch(name) or name not in emoji:
            raise TransferError("One of the selected Slack emoji names could not be found.")
        url = emoji[name]
        resolved = {name}
        while isinstance(url, str) and url.startswith("alias:"):
            alias = url[6:]
            if alias in resolved:
                raise TransferError("Slack returned a circular emoji alias.")
            resolved.add(alias)
            url = emoji.get(alias)
        if not isinstance(url, str):
            raise TransferError("A Slack emoji alias could not be resolved to workspace artwork.")
        parsed = urlsplit(url)
        if (parsed.scheme != "https" or parsed.netloc not in EMOJI_HOSTS
                or (parsed.netloc == "my.slack.com" and not parsed.path.startswith("/emoji/"))):
            raise TransferError("Slack did not return a supported emoji CDN address.")
        data = http.request(url, follow_redirects=True, redirect_hosts=EMOJI_HOSTS)
        total += len(data)
        if total > MAX_PACK_BYTES:
            raise TransferError("The Slack emoji selection exceeds 128 MiB.")
        stickers.append(Sticker(name, data, raster_format(data)))
    return Pack("Slack custom emoji", "Slack workspace", tuple(stickers), "slack")


def write(pack, target):
    token = os.environ.get("SLACK_ADMIN_TOKEN", "").strip()
    if not token:
        raise TransferError("Set SLACK_ADMIN_TOKEN to an Enterprise org user token with admin.teams:write.")
    parsed = http.split_https(target)
    if parsed.query:
        raise TransferError("Supply a public HTTPS directory URL without a query string for Slack artwork.")
    base = target.rstrip("/") + "/"
    prefix = re.sub(r"[^a-z0-9]+", "_", pack.title.lower()).strip("_")[:40] or "sticker_fiesta"
    uploads = []
    for index, (sticker, name, artwork, _) in enumerate(prepared_artwork(pack, "slack"), 1):
        url = base + name
        if http.request(url, limit=128_000) != artwork:
            raise TransferError(f"Hosted Slack artwork for {sticker.name} does not match the prepared file.")
        uploads.append((f"{prefix}_{index:03d}", url))

    for count, (name, url) in enumerate(uploads):
        try:
            reply = _add_emoji(token, name, url)
            if not isinstance(reply, dict) or reply.get("ok") is not True:
                reason = reply.get("error") if isinstance(reply, dict) else None
                message = reason if isinstance(reason, str) and re.fullmatch(r"[a-z_]{1,80}", reason) else "unknown error"
                raise TransferError(f"Slack rejected {name} ({message}).")
        except TransferError as error:
            raise TransferError(f"Slack confirmed {count}/{len(uploads)} uploads. {error}") from None
    return f"Published {len(uploads)} custom emoji to Slack with prefix {prefix}."


def _add_emoji(token, name, url):
    for attempt in range(1, 4):
        try:
            return http.json_request("https://slack.com/api/admin.emoji.add",
                                     headers={"Authorization": f"Bearer {token}"},
                                     query={"name": name, "url": url})
        except http.HTTPStatusError as error:
            if error.status != 429 or attempt == 3 or error.retry_after is None or error.retry_after > 300:
                raise
            time.sleep(max(1, error.retry_after))
