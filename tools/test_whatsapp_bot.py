import hashlib
import hmac
import io
import json
import struct
import tempfile
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection
from http.server import ThreadingHTTPServer
from pathlib import Path
from unittest.mock import Mock, patch

from PIL import Image

from tools.sticker_fiesta import whatsapp_bot
from tools.sticker_fiesta.model import Pack, Sticker, TransferError
from tools.test_transfer_adapters import make_catalog_fixture


NOW = 1780000000
BUSINESS = "123456789"
SENDER = "34123456789"
OTHER_SENDER = "34987654321"
SECRET = b"webhook-secret"
TOKEN = b"verify-token"
BASE_URL = "https://stickers.example"
LINK = "https://wa.me/stickerpack/TestPack"


def text_message(message_id, body, sender=SENDER):
    return {"id": message_id, "from": sender, "timestamp": str(NOW), "type": "text",
            "text": {"body": body}}


def sticker_message(message_id, media_id, sender=SENDER):
    return {"id": message_id, "from": sender, "timestamp": str(NOW), "type": "sticker",
            "sticker": {"id": media_id, "mime_type": "image/webp"}}


def event(*messages, business=BUSINESS):
    return json.dumps({
        "object": "whatsapp_business_account",
        "entry": [{"changes": [{"field": "messages", "value": {
            "metadata": {"phone_number_id": business}, "messages": messages,
            "contacts": [{"profile": {"name": "unused profile"}}],
        }}]}],
    }).encode()


class WhatsAppBotTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.now = NOW
        self.store = whatsapp_bot.Store(Path(self.directory.name), BUSINESS)
        self.api = Mock()
        self.bot = self.make_bot(self.store)
        with io.BytesIO() as buffer:
            Image.new("RGBA", (32, 32), "#ff000099").save(buffer, "WEBP")
            self.webp = buffer.getvalue()
        self.pack = Pack("Catalog example", "Publisher", (Sticker("One", self.webp, "webp"),), LINK)

    def make_bot(self, store):
        return whatsapp_bot.Bot(store, self.api, BASE_URL, clock=lambda: self.now)

    def submit(self, *messages, **kwargs):
        return self.bot.accept(event(*messages, **kwargs))

    def drain(self, limit=20):
        for _ in range(limit):
            if not self.bot.work_once():
                return
        self.fail("Worker did not drain ready jobs.")

    def start_server(self):
        server = ThreadingHTTPServer(("127.0.0.1", 0), whatsapp_bot.handler(self.bot, TOKEN, SECRET))
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01})
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(thread.join)
        self.addCleanup(server.shutdown)
        return server.server_port

    def http(self, port, method, path, body=None, signature=None):
        connection = HTTPConnection("127.0.0.1", port, timeout=1)
        headers = {"X-Hub-Signature-256": signature} if signature else {}
        try:
            connection.request(method, path, body=body, headers=headers)
            result = connection.getresponse()
            return result.status, dict(result.getheaders()), result.read()
        finally:
            connection.close()

    def download_path(self):
        message = self.api.reply.call_args.args[1]
        return next(line for line in message.splitlines() if line.startswith(BASE_URL))[len(BASE_URL):]

    def test_signed_webhook_acknowledges_before_work_and_returns_file(self):
        port = self.start_server()
        callback = "/webhook?hub.mode=subscribe&hub.challenge=314&hub.verify_token=verify-token"
        self.assertEqual((200, b"314"), self.http(port, "GET", callback)[::2])
        body = event(text_message("wamid.link", LINK))
        digest = "sha256=" + hmac.digest(SECRET, body, "sha256").hex()
        self.assertEqual(403, self.http(port, "POST", "/webhook", body, "sha256=invalid")[0])
        self.assertFalse(self.bot.work_once())
        manifest, encrypted = make_catalog_fixture(self.webp)
        manifest[0]["name"] = self.pack.title
        with patch.object(whatsapp_bot.http, "json_request", return_value=manifest) as catalog, \
                patch.object(whatsapp_bot.http, "request", return_value=encrypted):
            self.assertEqual(200, self.http(port, "POST", "/webhook", body, digest)[0])
            self.assertEqual(200, self.http(port, "POST", "/webhook", body, digest)[0])
            catalog.assert_not_called()
            self.api.reply.assert_not_called()
            self.drain()
            self.assertEqual("TestPack", catalog.call_args.kwargs["query"]["id"])
        self.assertEqual(SENDER, self.api.reply.call_args.args[0])
        path = self.download_path()
        status, headers, body = self.http(port, "GET", path)
        self.assertEqual(200, status)
        self.assertEqual("application/vnd.stickerfiesta.pack+json", headers["Content-Type"])
        self.assertEqual('attachment; filename="pack.stickerfiesta"', headers["Content-Disposition"])
        self.assertEqual("no-store", headers["Cache-Control"])
        pack = json.loads(body)
        self.assertEqual("Catalog example", pack["title"])
        self.assertEqual(hashlib.sha256(f"whatsapp\0{LINK}".encode()).hexdigest(), pack["id"])
        self.assertEqual(1, len(pack["stickers"]))
        self.assertEqual((200, b""), self.http(port, "HEAD", path)[::2])
        self.assertEqual(404, self.http(port, "GET", path.replace("pack.", "other."))[0])
        self.now += whatsapp_bot.DOWNLOAD_TTL
        self.assertEqual(404, self.http(port, "GET", path)[0])
        self.assertFalse(self.bot.work_once())
        self.assertEqual([], list(self.store.downloads.iterdir()))

    def test_account_and_sender_are_taken_only_from_matching_inbound_message(self):
        messages = [text_message("wamid.one", "help", None), text_message("wamid.two", "help"),
                    text_message("wamid.three", "call me at " + OTHER_SENDER)]
        messages[0]["from_user_id"] = "ES.128743UY"
        messages[1]["group_id"] = "group"
        self.assertEqual(200, self.submit(text_message("wamid.wrong", LINK), business="987654"))
        self.assertEqual(200, self.submit(*messages))
        self.drain()
        self.api.reply.assert_called_once()
        self.assertEqual("ES.128743UY", self.api.reply.call_args.args[0])

    def test_unmatched_single_and_collected_sessions_are_sender_scoped(self):
        self.api.media.return_value = self.webp, "webp"
        with patch.object(whatsapp_bot.whatsapp, "identify_public_pack", return_value=None):
            self.submit(text_message("wamid.start", "collect My pack"))
            self.submit(sticker_message("wamid.first", "10"))
            self.submit(sticker_message("wamid.other", "11", OTHER_SENDER))
            self.submit(sticker_message("wamid.second", "12"))
            self.submit(text_message("wamid.finish", "finish"))
            self.drain()
        replies = self.api.reply.call_args_list
        self.assertEqual([SENDER, OTHER_SENDER, SENDER], [call.args[0] for call in replies])
        self.assertIn("only this sticker", replies[1].args[1])
        path = self.download_path()
        with self.bot.open_download(path.split("/")[2]) as download:
            pack = json.load(download)
        self.assertEqual("My pack", pack["title"])
        self.assertEqual(2, len(pack["stickers"]))
        self.assertEqual(["11", "10", "12"], [call.args[0]["id"] for call in self.api.media.call_args_list])

    def test_exact_catalog_match_returns_full_pack(self):
        tag = b'{"sticker-pack-id":"TestPack"}'
        exif = b"II" + struct.pack("<HIH", 42, 8, 1) + struct.pack("<HHII", 0x5741, 7, len(tag), 22)
        with Image.open(io.BytesIO(self.webp)) as image, io.BytesIO() as buffer:
            image.save(buffer, "WEBP", exif=exif + tag)
            matched_sticker = buffer.getvalue()
        self.api.media.return_value = matched_sticker, "webp"
        manifest, matched = make_catalog_fixture(matched_sticker)
        unmatched_manifest, unmatched = make_catalog_fixture(self.webp)
        manifest[0]["stickers"].insert(0, unmatched_manifest[0]["stickers"][0])
        with patch.object(whatsapp_bot.http, "json_request", return_value=manifest), \
                patch.object(whatsapp_bot.http, "request", side_effect=[unmatched, matched]):
            self.submit(sticker_message("wamid.static", "10"))
            self.drain()
        with self.bot.open_download(self.download_path().split("/")[2]) as download:
            self.assertEqual(2, len(json.load(download)["stickers"]))
        self.assertNotIn("only this sticker", self.api.reply.call_args.args[1])

    def test_collect_returns_more_than_30_stickers_in_one_mobile_file(self):
        self.api.media.return_value = self.webp, "webp"
        stickers = [sticker_message(f"wamid.sticker{number}", str(number)) for number in range(31)]
        self.assertEqual(200, self.submit(text_message("wamid.start", "collect A large collection"),
                                         *stickers, text_message("wamid.finish", "finish")))
        self.drain(limit=40)
        with self.bot.open_download(self.download_path().split("/")[2]) as download:
            self.assertEqual(31, len(json.load(download)["stickers"]))
        self.assertEqual(31, self.api.media.call_count)

    def test_restart_keeps_queued_work_and_deduplicates_concurrent_events(self):
        payload = event(text_message("wamid.repeat", "help"))
        with ThreadPoolExecutor(max_workers=4) as pool:
            self.assertEqual([200] * 8, list(pool.map(self.bot.accept, [payload] * 8)))
        self.bot = self.make_bot(whatsapp_bot.Store(self.store.directory, BUSINESS))
        self.drain()
        self.assertEqual(200, self.bot.accept(payload))
        self.drain()
        self.api.reply.assert_called_once()
        with self.assertRaises(TransferError):
            whatsapp_bot.Store(self.store.directory, "987654")

    def test_queue_capacity_returns_retryable_status_and_keeps_existing_jobs(self):
        with patch.object(whatsapp_bot, "MAX_PENDING", 1):
            self.assertEqual(200, self.submit(text_message("wamid.one", "help")))
            self.assertEqual(200, self.submit(text_message("wamid.one", "help")))
            self.assertEqual(503, self.submit(text_message("wamid.two", "help")))
            self.drain()
            self.assertEqual(200, self.submit(text_message("wamid.two", "help")))
        self.drain()
        self.assertEqual(2, self.api.reply.call_count)

    def test_definite_rate_limit_retries_prepared_reply(self):
        self.api.reply.side_effect = [whatsapp_bot.RateLimited(5), None]
        self.submit(text_message("wamid.retry", LINK))
        with patch.object(whatsapp_bot.whatsapp, "catalog") as catalog, \
                patch.object(whatsapp_bot.whatsapp, "pack_from_catalog", return_value=self.pack):
            self.drain()
            self.now += 5
            self.drain()
            catalog.assert_called_once()
        first, second = self.api.reply.call_args_list
        self.assertEqual(first, second)

    def test_ambiguous_send_retries_the_same_reply_and_expired_messages_do_not_send(self):
        self.api.reply.side_effect = [TransferError("request failed"), None]
        self.submit(text_message("wamid.fault", "help"))
        self.drain()
        self.bot = self.make_bot(whatsapp_bot.Store(self.store.directory, BUSINESS))
        self.assertEqual(200, self.submit(text_message("wamid.fault", "help")))
        self.now += 5
        self.drain()
        self.submit(text_message("wamid.expire", "help"))
        self.now += whatsapp_bot.MESSAGE_TTL
        self.drain()
        self.assertEqual(2, self.api.reply.call_count)
        self.assertEqual(*self.api.reply.call_args_list)

    def test_failed_delivery_keeps_collection_available_to_finish_again(self):
        self.submit(text_message("wamid.start", "collect Keep draft"), sticker_message("wamid.a", "1"))
        self.api.media.return_value = self.webp, "webp"
        self.drain()
        self.submit(text_message("wamid.finish", "finish"))
        self.api.reply.side_effect = whatsapp_bot.http.HTTPStatusError("graph.facebook.com", 403)
        with self.assertLogs(whatsapp_bot.LOG, level="WARNING"):
            self.drain()
        self.assertEqual("Keep draft", self.store.collection(SENDER, self.now).title)
        self.submit(text_message("wamid.next", "finish"))
        self.api.reply.side_effect = None
        self.drain()
        self.assertIsNone(self.store.collection(SENDER, self.now))

    def test_outbound_graph_payload_supports_phone_and_username_based_identity(self):
        recipient_id = "ES.1337"
        api = whatsapp_bot.CloudAPI(BUSINESS, "v27.0", "access-token")
        with patch.object(whatsapp_bot.http, "json_request", return_value={"messages": [{"id": "wamid.sent"}]}) as post:
            api.reply(SENDER, "Hello")
            api.reply(recipient_id, "Hello")
        first, second = post.call_args_list
        self.assertEqual(f"https://graph.facebook.com/v27.0/{BUSINESS}/messages", first.args[0])
        self.assertEqual({"Authorization": "Bearer access-token"}, first.kwargs["headers"])
        self.assertEqual(SENDER, first.kwargs["payload"]["to"])
        self.assertNotIn("to", second.kwargs["payload"])
        self.assertEqual(recipient_id, second.kwargs["payload"]["recipient"])
        self.assertFalse(second.kwargs["payload"]["text"]["preview_url"])

    def test_recovers_prepared_reply_and_send_interrupted_by_crash(self):
        self.submit(text_message("wamid.unknown", "help"))
        self.assertTrue(self.bot.work_once())
        self.store.begin_send(hashlib.sha256(b"wamid.unknown").hexdigest(), self.now + 5)
        self.submit(text_message("wamid.ready", "help"))
        with self.store.worker_lock():
            with self.assertRaises(TransferError), self.store.worker_lock():
                pass
            self.store.recover()
        self.now += 5
        self.drain()
        self.assertEqual(2, self.api.reply.call_count)

    def test_graph_status_error_has_retry_delay(self):
        api = whatsapp_bot.CloudAPI(BUSINESS, "v27.0", "access-token")
        error = whatsapp_bot.http.HTTPStatusError("graph.facebook.com", 429, 17)
        with patch.object(whatsapp_bot.http, "json_request", side_effect=error):
            with self.assertRaises(whatsapp_bot.RateLimited) as exc:
                api.reply(SENDER, "Hello")
        self.assertEqual(17, exc.exception.delay)

    def test_graph_media_lookup_is_scoped_to_receiving_number(self):
        api = whatsapp_bot.CloudAPI(BUSINESS, "v27.0", "access-token")
        url = "https://lookaside.fbsbx.com/whatsapp_business/attachments/?mid=10"
        metadata = {"url": url, "mime_type": "image/webp", "sha256": hashlib.sha256(self.webp).hexdigest()}
        with patch.object(whatsapp_bot.http, "json_request", return_value=metadata) as lookup, \
                patch.object(whatsapp_bot.http, "request", return_value=self.webp) as download:
            self.assertEqual((self.webp, "webp"), api.media({"id": "10"}))
        lookup.assert_called_once_with(f"https://graph.facebook.com/v27.0/10",
                                       headers={"Authorization": "Bearer access-token"},
                                       query={"phone_number_id": BUSINESS})
        download.assert_called_once_with(url, headers={"Authorization": "Bearer access-token"})

    def test_worker_picks_up_autonomous_replies(self):
        replied = threading.Event()
        self.api.reply.side_effect = lambda *_: replied.set()
        with whatsapp_bot.running_worker(self.bot):
            self.assertEqual(200, self.submit(text_message("wamid.background", "help")))
            self.assertTrue(replied.wait(timeout=3))
        self.api.reply.assert_called_once()


if __name__ == "__main__":
    unittest.main()
