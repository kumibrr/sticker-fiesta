"""Capture signed WhatsApp sticker and pack-link messages into a local inbox."""

import hashlib
import hmac
import json
import os
import tempfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from .model import TransferError
from .whatsapp import parse_link


MAX_EVENT = 1024 * 1024


def save_events(body, directory):
    try:
        payload = json.loads(body)
        if payload.get("object") != "whatsapp_business_account":
            return
        for entry in payload.get("entry", []):
            for change in entry.get("changes", []):
                if change.get("field") == "messages":
                    for message in change.get("value", {}).get("messages", []):
                        save_message(message, directory)
    except (ValueError, TypeError, AttributeError):
        raise TransferError("Invalid WhatsApp webhook payload.") from None


def save_message(message, directory):
    message_id = message.get("id")
    if not isinstance(message_id, str) or not 1 <= len(message_id) <= 512:
        return
    kind = message.get("type")
    if kind == "text":
        value = message.get("text", {}).get("body")
        if not isinstance(value, str):
            return
        try:
            pack_id = parse_link(value.strip())
        except TransferError:
            return
        content = {"type": "text", "text": {"body": f"https://wa.me/stickerpack/{pack_id}"}}
    elif kind == "sticker":
        metadata = message.get("sticker")
        if not isinstance(metadata, dict) or not isinstance(metadata.get("id"), str):
            return
        content = {"type": "sticker", "sticker": {
            name: metadata[name] for name in ("id", "sha256", "mime_type") if isinstance(metadata.get(name), str)
        }}
    else:
        return

    event = {
        "object": "whatsapp_business_account",
        "entry": [{"changes": [{"field": "messages", "value": {"messages": [content]}}]}],
    }
    name = hashlib.sha256(message_id.encode()).hexdigest()
    target = directory / f"{name}.json"
    if target.exists():
        return
    with tempfile.TemporaryDirectory(prefix=".whatsapp-", dir=directory) as work:
        path = Path(work) / "event"
        with os.fdopen(os.open(path, os.O_CREAT | os.O_WRONLY | os.O_EXCL, 0o600), "w", encoding="utf-8") as file:
            json.dump(event, file, separators=(",", ":"))
        try:
            os.link(path, target)
        except FileExistsError:
            pass


def handler(inbox, token, secret, *, max_event=MAX_EVENT):
    class WebhookHandler(BaseHTTPRequestHandler):
        def setup(self):
            self.request.settimeout(10)
            super().setup()

        def log_message(self, string, *args):
            # Query strings can contain Meta's verification token.
            pass

        def respond(self, code, body=b""):
            self.send_response(code)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            url = urlsplit(self.path)
            if url.path != "/webhook":
                self.respond(404)
                return
            query = parse_qs(url.query)
            challenge, received_token = query.get("hub.challenge"), query.get("hub.verify_token")
            if (query.get("hub.mode") == ["subscribe"] and challenge and challenge[0].isdecimal()
                    and len(challenge[0]) <= 100 and received_token
                    and hmac.compare_digest(received_token[0].encode(), token)):
                self.respond(200, challenge[0].encode())
            else:
                self.respond(403)

        def accept_events(self, body):
            save_events(body, inbox)
            return 200

        def do_POST(self):
            if self.path != "/webhook":
                self.respond(404)
                return
            size = self.headers.get("Content-Length", "")
            if not size.isascii() or not size.isdecimal() or len(size) > 7 or not 1 <= int(size) <= max_event:
                self.respond(413)
                return
            body = self.rfile.read(int(size))
            expected = b"sha256=" + hmac.new(secret, body, "sha256").hexdigest().encode()
            signature = self.headers.get("X-Hub-Signature-256", "").encode()
            if len(body) != int(size) or not hmac.compare_digest(signature, expected):
                self.respond(403)
                return
            try:
                status = self.accept_events(body)
            except TransferError:
                self.respond(400)
            except OSError:
                self.respond(500)
            else:
                self.respond(status)

    return WebhookHandler


def serve(inbox, port):
    token = os.environ.get("WHATSAPP_WEBHOOK_VERIFY_TOKEN", "").encode()
    secret = os.environ.get("WHATSAPP_APP_SECRET", "").encode()
    if not token or not secret:
        raise TransferError("Set WHATSAPP_WEBHOOK_VERIFY_TOKEN and WHATSAPP_APP_SECRET.")
    inbox.mkdir(mode=0o700, parents=True, exist_ok=True)
    with ThreadingHTTPServer(("127.0.0.1", port), handler(inbox, token, secret)) as server:
        print(f"Listening on http://127.0.0.1:{server.server_port}/webhook", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            return 130
