import base64
import hashlib
import hmac
import io
import json
import os
import struct
import tempfile
import threading
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch
from urllib.request import Request
from urllib.error import HTTPError
from urllib.request import urlopen
from zipfile import ZipFile

from cryptography.hazmat.primitives import hashes, padding
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from PIL import Image

from tools.sticker_fiesta import archives, http, media, receivers, slack, teams, whatsapp, whatsapp_business, whatsapp_webhook
from tools.sticker_fiesta.__main__ import main
from tools.sticker_fiesta.model import Pack, Sticker, TransferError


def image(fmt="PNG", color="red", **options):
    out = io.BytesIO()
    Image.new("RGBA", (24, 16), color).save(out, fmt, **options)
    return out.getvalue()


def encode64(data):
    return base64.b64encode(data).decode()


def make_catalog_fixture(data):
    media_key = bytes(range(32))
    keys = HKDF(algorithm=hashes.SHA256(), length=80, salt=None, info=b"WhatsApp Image Keys").derive(media_key)
    iv, cipher_key, mac_key = keys[:16], keys[16:48], keys[48:80]
    padder = padding.PKCS7(128).padder()
    enc = Cipher(algorithms.AES(cipher_key), modes.CBC(iv)).encryptor()
    ciphertext = enc.update(padder.update(data) + padder.finalize()) + enc.finalize()
    blob = ciphertext + hmac.digest(mac_key, iv + ciphertext, "sha256")[:10]
    item = {
        "mimetype": "image/webp",
        "direct-path": "/v/fixture",
        "media-key": encode64(media_key),
        "enc-file-hash": encode64(hashlib.sha256(blob).digest()),
        "file-hash": encode64(hashlib.sha256(data).digest()),
        "emojis": ["🌟"],
    }
    return [{"sticker-pack-id": "TestPack", "name": "Test pack", "publisher": "Ada", "stickers": [item]}], blob


class AdapterTests(unittest.TestCase):
    def test_catalog_uses_public_pack_id_from_verified_webp(self):
        tag = b'{"sticker-pack-id":"TestPack"}'
        exif = b"II" + struct.pack("<HIH", 42, 8, 1) + struct.pack("<HHII", 0x5741, 7, len(tag), 22)
        data = image("WEBP", exif=exif + tag)
        manifest, blob = make_catalog_fixture(data)
        with patch.object(http, "json_request", return_value=manifest), patch.object(http, "request", return_value=blob):
            pack = whatsapp.identify_public_pack(data, "webp")
        self.assertIsNotNone(pack)
        self.assertEqual(pack.stickers[0].data, data)
        self.assertEqual(pack.stickers[0].emojis, ("🌟",))
        with patch.object(http, "json_request", return_value=manifest), patch.object(http, "request", return_value=blob + b"bad"):
            with self.assertRaisesRegex(TransferError, "integrity check"):
                whatsapp.read("https://wa.me/stickerpack/TestPack")

    def test_unreadable_sticker_metadata_leaves_the_individual_asset_available(self):
        nested = b"[" * 1500 + b"0" + b"]" * 1500
        exif = b"II" + struct.pack("<HIH", 42, 8, 1) + struct.pack("<HHII", 0x5741, 7, len(nested), 22)
        self.assertIsNone(whatsapp.identify_public_pack(image("WEBP", exif=exif + nested), "webp"))
        data = io.BytesIO()
        with ZipFile(data, "w") as archive:
            archive.writestr("animation/animation.json.overridden_metadata", nested)
        self.assertIsNone(whatsapp.identify_public_pack(data.getvalue(), "was"))

    def test_business_text_webhook_resolves_whole_public_pack(self):
        data = image("WEBP")
        manifest, blob = make_catalog_fixture(data)
        event = {
            "object": "whatsapp_business_account",
            "entry": [{"changes": [{"field": "messages", "value": {"messages": [{
                "type": "text", "text": {"body": "https://wa.me/stickerpack/TestPack"},
            }]}}]}],
        }
        with tempfile.TemporaryDirectory() as tmp, patch.object(http, "json_request", return_value=manifest), \
                patch.object(http, "request", return_value=blob):
            path = Path(tmp) / "message.json"
            path.write_text(json.dumps(event), encoding="utf-8")
            result = whatsapp_business.read(str(path))
        self.assertEqual(result.title, "Test pack")
        self.assertEqual(result.stickers[0].data, data)

    def test_business_single_media_without_metadata_remains_one_sticker(self):
        data = image("WEBP")
        with patch.dict(os.environ, {"WHATSAPP_ACCESS_TOKEN": "synthetic"}), \
                patch.object(http, "json_request", return_value={
                    "url": "https://lookaside.fbsbx.com/whatsapp_business/attachments/?mid=123",
                    "mime_type": "image/webp",
                    "sha256": encode64(hashlib.sha256(data).digest()),
                }), patch.object(http, "request", return_value=data) as network:
            result = whatsapp_business.read("media:123")
        self.assertEqual(result.source, "whatsapp-business")
        self.assertEqual(len(result.stickers), 1)
        self.assertEqual(network.call_count, 1)

    def test_capture_checks_the_signature_and_stores_only_relevant_fields(self):
        event = {
            "object": "whatsapp_business_account",
            "entry": [{"changes": [{"field": "messages", "value": {"messages": [{
                "type": "sticker", "id": "example-id", "from": "1234", "sticker": {"id": "5678"},
            }, {"type": "text", "id": "other-message", "text": {"body": "private"}}]}}]}],
        }
        body = json.dumps(event).encode()
        signed = "sha256=" + hmac.new(b"example-secret", body, "sha256").hexdigest()
        with tempfile.TemporaryDirectory() as tmp:
            inbox = Path(tmp)
            server = ThreadingHTTPServer(("127.0.0.1", 0), whatsapp_webhook.handler(
                inbox, b"example-token", b"example-secret"
            ))
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            url = f"http://127.0.0.1:{server.server_port}/webhook"
            try:
                with urlopen(url + "?hub.mode=subscribe&hub.challenge=123&hub.verify_token=example-token") as result:
                    self.assertEqual(result.read(), b"123")
                with self.assertRaises(HTTPError) as error:
                    urlopen(Request(url, data=body, headers={"X-Hub-Signature-256": "bad"}))
                self.assertEqual(error.exception.code, 403)
                error.exception.close()
                for _ in range(2):
                    with urlopen(Request(url, data=body, headers={"X-Hub-Signature-256": signed})) as result:
                        self.assertEqual(result.status, 200)
                saved, = inbox.glob("*.json")
                self.assertEqual(whatsapp_business.messages(str(saved)), ({"type": "sticker", "sticker": {"id": "5678"}},))
            finally:
                server.shutdown()
                server.server_close()
                worker.join(timeout=2)

    def test_signal_creator_preserves_animation_and_pack_metadata(self):
        animation = io.BytesIO()
        Image.new("RGBA", (36, 20), "red").save(animation, "PNG", save_all=True,
                                             append_images=[Image.new("RGBA", (36, 20), "blue")],
                                             duration=[200, 400])
        sample = Pack("Demo", "Ada", (Sticker("Moving", animation.getvalue(), "apng", ("⭐",)),))
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            receivers.signal(sample, directory)
            with ZipFile(directory / "signal-creator.zip") as archive:
                with Image.open(io.BytesIO(archive.read("stickers/001.png"))) as output:
                    self.assertEqual(output.n_frames, 2)
                    self.assertEqual(output.size, (512, 512))
                self.assertEqual(json.loads(archive.read("pack.json"))["stickers"][0]["emojis"], ["⭐"])

    def test_mobile_file_stores_normalized_order_without_padding_a_small_set(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "first.png").write_bytes(image())
            options = ["transfer", "--from", "files", "--ref", str(root / "first.png"),
                       "--to", "mobile", "--target", str(root / "out"), "--title", "Demo"]
            self.assertEqual(main(options), 0)
            path, = (root / "out").glob("*/pack.stickerfiesta")
            metadata = json.loads(path.read_text())
            self.assertEqual(metadata["schema"], 1)
            self.assertEqual(metadata["title"], "Demo")
            self.assertRegex(metadata["id"], r"^[0-9a-f]{64}$")
            self.assertEqual(len(metadata["stickers"]), 1)
            restored = archives.read(str(path))
            self.assertEqual(restored.title, "Demo")
            self.assertEqual(restored.stickers[0].data, base64.b64decode(metadata["stickers"][0]["data"]))
            with Image.open(io.BytesIO(base64.b64decode(metadata["stickers"][0]["data"]))) as item:
                self.assertEqual((item.format, item.size), ("WEBP", (512, 512)))
            (root / "first.png").write_bytes(image(color="blue"))
            self.assertEqual(main(options), 0)
            variants = [json.loads(item.read_text()) for item in (root / "out").glob("*/pack.stickerfiesta")]
            self.assertEqual(len(variants), 2)
            self.assertEqual({item["id"] for item in variants}, {metadata["id"]})

    def test_portable_archive_round_trips_non_png_cover(self):
        pack = Pack("Demo", "Ada", (Sticker("First", image(), "png"),), cover=image("WEBP"))
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            archives.write(pack, directory)
            self.assertEqual(archives.read(str(directory / "pack.zip")), pack)

    def test_slack_alias_does_not_forward_the_workspace_token_to_the_cdn(self):
        with patch.dict(os.environ, {"SLACK_BOT_TOKEN": "synthetic"}), \
                patch.object(http, "json_request", return_value={
                    "ok": True, "emoji": {"one": "https://emoji.slack-edge.com/team/one", "alias": "alias:one"},
                }), patch.object(http, "request", return_value=image()) as network:
            pack = slack.read("alias,one")
        self.assertEqual([sticker.name for sticker in pack.stickers], ["alias", "one"])
        self.assertTrue(all("headers" not in call.kwargs for call in network.call_args_list))

    def test_jpeg_round_trips_through_mobile_and_manual_receivers(self):
        data = io.BytesIO()
        Image.new("RGB", (18, 12), "blue").save(data, "JPEG")
        pack = Pack("Demo", "Ada", (Sticker("Photo", data.getvalue(), "jpeg"),))
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            receivers.mobile(pack, directory, identity="a" * 64)
            self.assertEqual(archives.read(str(directory / "pack.stickerfiesta")).stickers[0].format, "webp")
            receivers.assets(pack, directory, "viber")
            restored = archives.read(str(directory / "viber-artwork.zip"))
            self.assertEqual(restored.stickers[0].name, "Photo")

    def test_gif_conversion_clears_transparent_pixels_between_frames(self):
        images = [Image.new("RGBA", (64, 64)) for _ in range(2)]
        images[0].paste("red", (8, 10, 20, 22))
        images[1].paste("red", (48, 10, 60, 22))
        data = media.encode(images, [200, 200], "GIF", (64, 64))
        with Image.open(io.BytesIO(data)) as gif:
            gif.seek(1)
            frame = gif.convert("RGBA")
            self.assertEqual(frame.getpixel((8, 10))[3], 0)
            self.assertEqual(frame.getpixel((48, 10)), (255, 0, 0, 255))

    def test_whatsapp_chat_import_ignores_unrelated_large_attachments(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "chat.zip"
            with ZipFile(path, "w") as chat:
                chat.writestr("video.mp4", bytes(17 * 1024 * 1024))
                chat.writestr("STK-20261128-WA0001.webp", image("WEBP"))
            result = whatsapp.read(str(path))
        self.assertEqual(len(result.stickers), 1)
        self.assertEqual(result.stickers[0].format, "webp")

    def test_whatsapp_creator_manifest_takes_precedence_over_chat_filenames(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "creator.zip"
            with ZipFile(path, "w") as archive:
                archive.writestr("STK-01.webp", image("WEBP"))
                archive.writestr("STK-02.webp", image("WEBP"))
                archive.writestr("contents.json", json.dumps({"sticker_packs": [{
                    "name": "Creator set", "publisher": "Ada", "stickers": [
                        {"image_file": "STK-02.webp"}, {"image_file": "STK-01.webp"},
                    ],
                }]}))
            result = whatsapp.read(str(path))
        self.assertEqual(result.title, "Creator set")
        self.assertEqual([sticker.name for sticker in result.stickers], ["STK-02", "STK-01"])

    def test_line_zip_round_trip_excludes_cover_and_tab(self):
        pack = Pack("Demo", "Ada", tuple(Sticker(f"Sticker {index}", image(), "png") for index in range(8)))
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            receivers.line(pack, directory)
            restored = archives.read_line(str(directory / "line-static.zip"))
        self.assertEqual(len(restored.stickers), 8)
        self.assertIsNotNone(restored.cover)

    def test_teams_api_reads_raw_images_and_uploads_named_emoji(self):
        with patch.dict(os.environ, {"TEAMS_GRAPH_ACCESS_TOKEN": "synthetic"}), \
                patch.object(http, "request", return_value=image()) as network, \
                patch.object(http, "json_request", side_effect=lambda _, **kw: kw["payload"]) as publish:
            pack = teams.read("demo")
            teams.write(pack, "fiesta")
        self.assertTrue(network.call_args.args[0].endswith("/demo/$value"))
        body = publish.call_args.kwargs["payload"]
        self.assertEqual(body["displayName"], "fiesta_001")
        self.assertEqual(body["contentType"], "image/png")

    def test_media_redirect_drops_credentials_on_origin_change(self):
        request = Request("https://matrix.example/media", headers={"Authorization": "Bearer synthetic"})
        result = http.MediaRedirect().redirect_request(
            request, None, 307, "", {}, "https://cdn.example/media"
        )
        self.assertNotIn("Authorization", dict(result.header_items()))
