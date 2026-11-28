"""Bounded HTTP requests for adapters. Credentials stay within the requested origin."""

import json
import uuid
from http.client import HTTPException
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, HTTPSHandler, Request, build_opener

from .model import TransferError


class HTTPStatusError(TransferError):
    def __init__(self, hostname, status, retry_after=None):
        self.status = status
        self.retry_after = retry_after
        wait = f" Retry after {retry_after} seconds." if retry_after is not None else ""
        super().__init__(f"{hostname} returned HTTP {status}.{wait}")


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, new_url):
        return None


class MediaRedirect(HTTPRedirectHandler):
    def __init__(self, allowed_hosts=None):
        self.allowed_hosts = allowed_hosts

    def redirect_request(self, request, response, code, message, headers, new_url):
        destination = split_https(new_url)
        if self.allowed_hosts is not None and destination.netloc not in self.allowed_hosts:
            raise TransferError("The media provider redirected outside its supported asset hosts.")
        redirected = super().redirect_request(request, response, code, message, headers, new_url)
        if redirected is not None and destination.netloc != urlsplit(request.full_url).netloc:
            for name, _ in redirected.header_items():
                if name.lower() not in {"user-agent", "accept"}:
                    redirected.remove_header(name)
        return redirected


def split_https(url):
    try:
        parsed = urlsplit(url)
    except ValueError:
        raise TransferError("Invalid provider URL.") from None
    if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.password or parsed.fragment:
        raise TransferError("Provider requests require an HTTPS URL without embedded credentials.")
    return parsed


def request(url, *, method="GET", headers=None, data=None, query=None, limit=16 * 1024 * 1024,
            context=None, follow_redirects=False, redirect_hosts=None):
    parsed = split_https(url)
    if query:
        url += ("&" if parsed.query else "?") + urlencode(query)
    headers = {"User-Agent": "StickerFiesta/1.0", **(headers or {})}
    redirect = MediaRedirect(redirect_hosts) if follow_redirects and method == "GET" else NoRedirect()
    opener = build_opener(redirect, HTTPSHandler(context=context))
    try:
        with opener.open(Request(url, headers=headers, data=data, method=method), timeout=30) as response:
            result = response.read(limit + 1)
    except HTTPError as error:
        error.close()
        retry = error.headers.get("Retry-After", "")
        retry_after = int(retry) if retry.isascii() and retry.isdecimal() and len(retry) <= 10 else None
        raise HTTPStatusError(parsed.hostname, error.code, retry_after) from None
    except (OSError, HTTPException, ValueError):
        raise TransferError(f"Could not complete a request to {parsed.hostname}.") from None
    if len(result) > limit:
        raise TransferError(f"{parsed.hostname} returned more data than this request permits.")
    return result


def json_request(url, *, method="GET", headers=None, payload=None, data=None, query=None):
    if payload is not None:
        if data is not None:
            raise ValueError("Pass either JSON or raw data.")
        data = json.dumps(payload, ensure_ascii=False).encode()
        headers = {**(headers or {}), "Content-Type": "application/json"}
    body = request(url, method=method, headers=headers, data=data, query=query, limit=4 * 1024 * 1024)
    try:
        return json.loads(body)
    except (ValueError, RecursionError):
        raise TransferError(f"{urlsplit(url).hostname} returned invalid JSON.") from None


def multipart(fields, files):
    boundary = "sticker-fiesta-" + uuid.uuid4().hex
    chunks = []

    def append(name, data, metadata=""):
        if not name or any(character in name for character in '"\\\r\n'):
            raise TransferError("Invalid multipart field name.")
        chunks.extend((
            f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"{metadata}\r\n\r\n'.encode(),
            data,
            b"\r\n",
        ))

    for name, value in fields.items():
        append(name, value.encode())
    for name, (filename, mime_type, value) in files.items():
        if any(character in filename + mime_type for character in '"\\\r\n'):
            raise TransferError("Invalid multipart file metadata.")
        append(name, value, f'; filename="{filename}"\r\nContent-Type: {mime_type}')
    chunks.append(f"--{boundary}--\r\n".encode())
    return b"".join(chunks), f"multipart/form-data; boundary={boundary}"
