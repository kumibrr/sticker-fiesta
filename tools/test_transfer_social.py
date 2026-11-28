import gzip
import importlib
import io
import json
import unittest
from email import policy
from email.parser import BytesParser
from unittest.mock import patch

from PIL import Image


def image_bytes(file_format, size=(64, 32)):
    output = io.BytesIO()
    Image.new("RGBA", size, (20, 30, 40, 255)).save(output, file_format)
    return output.getvalue()


def form(content_type, body):
    message = BytesParser(policy=policy.default).parsebytes(
        f"Content-Type: {content_type}\r\nMIME-Version: 1.0\r\n\r\n".encode() + body
    )
    return {
        part.get_param("name", header="content-disposition"): part.get_payload(decode=True)
        for part in message.iter_parts()
    }


class SocialTransferTests(unittest.TestCase):
    def adapter(self, name):
        qualified_name = f"tools.sticker_fiesta.{name}"
        try:
            return importlib.import_module(qualified_name)
        except ModuleNotFoundError as error:
            if error.name in ("tools.sticker_fiesta", qualified_name):
                self.fail(f"Missing {name} transfer adapter")
            raise

    @patch.dict("os.environ", {"DISCORD_BOT_TOKEN": "fixture-discord-token"})
    def test_discord_source_uses_animation_cdn_and_preserves_selected_order(self):
        discord = self.adapter("discord")

        def discord_json(url, *, headers):
            self.assertEqual(headers["Authorization"], "Bot fixture-discord-token")
            if url == "https://discord.com/api/v10/guilds/123":
                return {"id": "123", "name": "The Guild", "premium_tier": 1, "features": []}
            self.assertEqual(url, "https://discord.com/api/v10/guilds/123/stickers")
            return [
                {"id": "12", "name": "Wave", "format_type": 2, "tags": "👋", "description": "Wave hello"},
                {"id": "34", "name": "Dance", "format_type": 4, "tags": "💃", "description": None},
            ]

        downloads = {
            "https://cdn.discordapp.com/stickers/12.png": b"apng bytes",
            "https://media.discordapp.net/stickers/34.gif": b"gif bytes",
        }
        with patch.object(discord.http, "json_request", side_effect=discord_json), patch.object(
            discord.http, "request", side_effect=lambda url, **kwargs: downloads[url]
        ):
            pack = discord.read("123/34,12")

        self.assertEqual(pack.title, "The Guild")
        self.assertEqual([(st.name, st.data, st.format, st.emojis, st.description) for st in pack.stickers], [
            ("Dance", b"gif bytes", "gif", ("💃",), ""),
            ("Wave", b"apng bytes", "apng", ("👋",), "Wave hello"),
        ])

    @patch.dict("os.environ", {"DISCORD_BOT_TOKEN": "fixture-discord-token"})
    def test_discord_destination_uploads_padded_static_png(self):
        discord = self.adapter("discord")
        pack = discord.Pack("Example", "Studio", (
            discord.Sticker("Example", image_bytes("WEBP"), "webp", ("🥳",), "A test sticker"),
        ))
        created = []

        def discord_json(url, *, method="GET", headers=None, data=None):
            if url.endswith("/123"):
                return {"id": "123", "name": "The Guild", "premium_tier": 0, "features": []}
            self.assertEqual(url, "https://discord.com/api/v10/guilds/123/stickers")
            if method == "GET":
                return []
            self.assertEqual(method, "POST")
            uploaded = form(headers["Content-Type"], data)
            created.append(uploaded["name"].decode())
            self.assertTrue(uploaded["tags"])
            self.assertEqual(uploaded["description"], b"A test sticker")
            with Image.open(io.BytesIO(uploaded["file"])) as image:
                self.assertEqual((image.format, image.size), ("PNG", (320, 320)))
                self.assertEqual(image.getpixel((10, 10))[3], 0)
                self.assertEqual(image.getpixel((160, 160))[3], 255)
            return {"id": "43", "name": created[-1]}

        with patch.object(discord.http, "json_request", side_effect=discord_json):
            self.assertEqual(discord.write(pack, "123"), "https://discord.com/channels/123")
        self.assertEqual(created, ["Example"])

    @patch.dict("os.environ", {"DISCORD_BOT_TOKEN": "fixture-discord-token"})
    def test_discord_destination_converts_animated_webp_to_apng(self):
        discord = self.adapter("discord")
        source = io.BytesIO()
        first = Image.new("RGBA", (48, 24), "red")
        second = Image.new("RGBA", (48, 24), "blue")
        first.save(source, "WEBP", save_all=True, append_images=[second], duration=[80, 120], loop=0)
        pack = discord.Pack("Example", "Studio", (discord.Sticker("Animated", source.getvalue(), "webp"),))
        uploaded = []

        def discord_json(url, *, method="GET", headers=None, data=None):
            if url.endswith("/123"):
                return {"id": "123", "name": "The Guild", "premium_tier": 0, "features": []}
            if method == "GET":
                return []
            uploaded.append(form(headers["Content-Type"], data)["file"])
            return {"id": "43", "name": "Animated"}

        with patch.object(discord.http, "json_request", side_effect=discord_json):
            discord.write(pack, "123")
        self.assertEqual(len(uploaded), 1)
        with Image.open(io.BytesIO(uploaded[0])) as image:
            self.assertEqual((image.format, image.size, image.n_frames), ("PNG", (320, 320), 2))
            self.assertGreater(image.convert("RGBA").getpixel((160, 160))[0], 220)
            self.assertEqual(image.info["duration"], 80)
            image.seek(1)
            self.assertGreater(image.convert("RGBA").getpixel((160, 160))[2], 220)
            self.assertEqual(image.info["duration"], 120)

    @patch.dict("os.environ", {"DISCORD_BOT_TOKEN": "fixture-discord-token"})
    def test_discord_destination_checks_all_files_before_creating_stickers(self):
        discord = self.adapter("discord")
        pack = discord.Pack("Example", "Studio", (
            discord.Sticker("Good sticker", image_bytes("PNG"), "png"),
            discord.Sticker("Broken sticker", b"invalid png", "png"),
        ))
        with patch.object(discord.http, "json_request", side_effect=AssertionError("Unexpected HTTP request")):
            with self.assertRaisesRegex(discord.TransferError, "Broken sticker"):
                discord.write(pack, "123")

    @patch.dict("os.environ", {"DISCORD_BOT_TOKEN": "fixture-discord-token"})
    def test_discord_reports_partial_upload_with_names(self):
        discord = self.adapter("discord")
        pack = discord.Pack("Example", "Studio", (
            discord.Sticker("First sticker", image_bytes("PNG"), "png"),
            discord.Sticker("Second sticker", image_bytes("PNG"), "png"),
        ))
        responses = [
            {"id": "123", "name": "The Guild", "premium_tier": 0, "features": []}, [],
            {"id": "43", "name": "First sticker"}, discord.TransferError("HTTP 429"),
        ]
        with patch.object(discord.http, "json_request", side_effect=responses):
            with self.assertRaisesRegex(discord.TransferError, "First sticker.*Second sticker"):
                discord.write(pack, "123")

    @patch.dict("os.environ", {"TELEGRAM_BOT_TOKEN": "123:fixture_telegram_token_012345"})
    def test_telegram_source_downloads_each_native_format(self):
        telegram = self.adapter("telegram")
        static = image_bytes("WEBP")
        api = "https://api.telegram.org/bot123:fixture_telegram_token_012345"
        files = {"first": "stickers/file_7.webp", "second": "stickers/file_8.webm"}

        def telegram_json(url, *, query):
            if url == f"{api}/getStickerSet":
                self.assertEqual(query, {"name": "Sample"})
                result = {"name": "Sample", "title": "Samples", "sticker_type": "regular", "stickers": [
                    {"file_id": "first", "file_unique_id": "stable-1", "emoji": "🎉", "is_animated": False, "is_video": False},
                    {"file_id": "second", "file_unique_id": "stable-2", "emoji": "✨", "is_animated": False, "is_video": True},
                ]}
            else:
                self.assertEqual(url, f"{api}/getFile")
                result = {"file_path": files[query["file_id"]]}
            return {"ok": True, "result": result}

        paths = {
            "https://api.telegram.org/file/bot123:fixture_telegram_token_012345/stickers/file_7.webp": static,
            "https://api.telegram.org/file/bot123:fixture_telegram_token_012345/stickers/file_8.webm": b"video bytes",
        }
        with patch.object(telegram.http, "json_request", side_effect=telegram_json), patch.object(
            telegram.http, "request", side_effect=lambda url, **kwargs: paths[url]
        ):
            pack = telegram.read("https://t.me/addstickers/Sample")

        self.assertEqual(pack.title, "Samples")
        self.assertEqual([(st.data, st.format, st.emojis) for st in pack.stickers], [
            (static, "webp", ("🎉",)), (b"video bytes", "webm", ("✨",)),
        ])

    @patch.dict("os.environ", {"TELEGRAM_BOT_TOKEN": "123:fixture_telegram_token_012345"})
    def test_telegram_creates_mixed_set_after_staging_files(self):
        telegram = self.adapter("telegram")
        tgs = gzip.compress(b'{"w":512,"h":512,"fr":60,"ip":0,"op":60,"layers":[]}')
        pack = telegram.Pack("An example", "Studio", (
            telegram.Sticker("Static", image_bytes("PNG"), "png", ("🎉",)),
            telegram.Sticker("Animated", tgs, "tgs"),
        ))
        staged = []
        created = []

        def telegram_json(url, *, method="GET", headers=None, data=None, payload=None):
            route = url.rsplit("/", 1)[-1]
            if route == "getMe":
                self.assertEqual(method, "GET")
                result = {"id": 123, "is_bot": True, "first_name": "Example", "username": "ExampleBot"}
            elif route == "uploadStickerFile":
                self.assertEqual(method, "POST")
                uploaded = form(headers["Content-Type"], data)
                self.assertEqual(uploaded["user_id"], b"12345")
                kind = uploaded["sticker_format"].decode()
                staged.append(kind)
                if kind == "static":
                    with Image.open(io.BytesIO(uploaded["sticker"])) as image:
                        self.assertEqual((image.format, image.size), ("WEBP", (512, 256)))
                else:
                    self.assertEqual(uploaded["sticker"], tgs)
                result = {"file_id": "file-" + kind, "file_unique_id": "unique-" + kind}
            else:
                self.assertEqual((route, method), ("createNewStickerSet", "POST"))
                self.assertEqual(staged, ["static", "animated"])
                created.append(payload)
                result = True
            return {"ok": True, "result": result}

        with patch.object(telegram.http, "json_request", side_effect=telegram_json):
            url = telegram.write(pack, "12345/sample_by_ExampleBot")

        self.assertEqual(url, "https://t.me/addstickers/sample_by_ExampleBot")
        self.assertEqual(created, [{
            "user_id": 12345, "name": "sample_by_ExampleBot", "title": "An example", "stickers": [
                {"sticker": "file-static", "format": "static", "emoji_list": ["🎉"]},
                {"sticker": "file-animated", "format": "animated", "emoji_list": ["🙂"]},
            ],
        }])

    @patch.dict("os.environ", {"TELEGRAM_BOT_TOKEN": "123:fixture_telegram_token_012345"})
    def test_telegram_rejects_invalid_animation_before_uploads(self):
        telegram = self.adapter("telegram")
        pack = telegram.Pack("Example", "Studio", (
            telegram.Sticker("Good sticker", image_bytes("PNG"), "png"),
            telegram.Sticker("Wrong animation", b"not GIF data", "gif"),
        ))
        with patch.object(telegram.http, "json_request", side_effect=AssertionError("Unexpected HTTP request")):
            with self.assertRaisesRegex(telegram.TransferError, "Could not render Wrong animation"):
                telegram.write(pack, "12345/sample_by_ExampleBot")


if __name__ == "__main__":
    unittest.main()
