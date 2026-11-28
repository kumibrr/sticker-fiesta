"""Tests for the interactive Sticker Fiesta Telegram bot and multi-provider exports."""

import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

from PIL import Image

from tools.sticker_fiesta import registry, telegram_bot
from tools.sticker_fiesta.model import Pack, Sticker
from tools.sticker_fiesta.tracker import FiestaStore


def make_png(color=(22, 163, 74, 255), size=(512, 512)) -> bytes:
    buf = io.BytesIO()
    Image.new("RGBA", size, color).save(buf, "PNG")
    return buf.getvalue()


def make_pack(title="Demo Pack", count=3) -> Pack:
    stickers = tuple(
        Sticker(
            name=f"Sticker {i}",
            data=make_png((20 + (i * 7) % 200, 120, 80 + (i * 5) % 150, 255)),
            format="png",
            emojis=("🎉",),
        )
        for i in range(1, count + 1)
    )
    return Pack(title=title, publisher="Telegram", stickers=stickers, source="https://t.me/addstickers/DemoPack")


class FakeBotClient:
    def __init__(self, updates=None):
        self.updates = list(updates or [])
        self.messages = []
        self.documents = []
        self.offsets = []

    def get_updates(self, offset=0, timeout=25):
        self.offsets.append(offset)
        batch, self.updates = self.updates, []
        return batch

    def send_message(self, chat_id, text, reply_to=None):
        self.messages.append((chat_id, text, reply_to))
        return {"message_id": len(self.messages)}

    def send_document(self, chat_id, filename, data, caption="", reply_to=None):
        self.documents.append((chat_id, filename, data, caption, reply_to))
        return {"message_id": len(self.documents)}


class TelegramBotTests(unittest.TestCase):
    def test_forwarded_sticker_exports_wastickers(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = FiestaStore(Path(tmp))
            client = FakeBotClient()
            bot = telegram_bot.StickerFiestaBot(store, client)
            pack = make_pack("Cats Pack", count=4)

            with patch.object(registry, "read_pack", return_value=pack) as mock_read:
                bot.handle_update({
                    "update_id": 1,
                    "message": {
                        "message_id": 10,
                        "chat": {"id": 555},
                        "from": {"id": 999},
                        "sticker": {"set_name": "CatsPack"},
                    },
                })

            mock_read.assert_called_once_with("telegram", "CatsPack", title="")
            self.assertEqual(len(client.documents), 1)
            chat_id, filename, data, caption, reply_to = client.documents[0]
            self.assertEqual(chat_id, 555)
            self.assertTrue(filename.endswith(".wastickers"))
            self.assertEqual(reply_to, 10)
            self.assertIn("Sticker Maker", caption)
            with ZipFile(io.BytesIO(data)) as archive:
                names = set(archive.namelist())
                self.assertIn("title.txt", names)
                self.assertIn("cover.png", names)
                self.assertEqual(sum(1 for n in names if n.endswith(".webp")), 4)

    def test_large_pack_splits_into_multiple_wastickers_parts(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = FiestaStore(Path(tmp))
            client = FakeBotClient()
            bot = telegram_bot.StickerFiestaBot(store, client)
            pack = make_pack("Big Set", count=31)

            with patch.object(registry, "read_pack", return_value=pack):
                bot.handle_update({
                    "update_id": 2,
                    "message": {
                        "message_id": 11,
                        "chat": {"id": 555},
                        "from": {"id": 999},
                        "text": "https://t.me/addstickers/BigSet",
                    },
                })

            self.assertEqual(len(client.documents), 2)
            self.assertTrue(client.documents[0][1].endswith("-part-01.wastickers"))
            self.assertTrue(client.documents[1][1].endswith("-part-02.wastickers"))
            self.assertIn("Part 1/2", client.documents[0][3])
            self.assertIn("Part 2/2", client.documents[1][3])

    def test_export_from_telegram_to_every_downloadable_provider(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = FiestaStore(Path(tmp))
            client = FakeBotClient()
            bot = telegram_bot.StickerFiestaBot(store, client)
            # 8 static stickers satisfy LINE static's count requirement as well as every other static/downloadable provider.
            pack = make_pack("Universal Pack", count=8)
            download_receivers = [
                info.id for info in registry.RECEIVER_CATALOG
                if info.category in {"whatsapp", "download"} and info.id != "line-animated"
            ]

            with patch.object(registry, "read_pack", return_value=pack):
                for idx, receiver in enumerate(download_receivers, 1):
                    client.documents.clear()
                    bot.handle_update({
                        "update_id": 100 + idx,
                        "message": {
                            "message_id": idx,
                            "chat": {"id": 777},
                            "from": {"id": 888},
                            "text": f"/export {receiver} https://t.me/addstickers/UniversalPack",
                        },
                    })
                    self.assertGreaterEqual(len(client.documents), 1, f"Receiver {receiver} produced no file")
                    filename = client.documents[0][1]
                    if receiver == "whatsapp":
                        self.assertTrue(filename.endswith(".wastickers"))
                    else:
                        self.assertTrue(filename.endswith(".zip"), f"Expected .zip for {receiver}, got {filename}")

    def test_reply_to_sticker_with_export_and_api_publish(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = FiestaStore(Path(tmp))
            client = FakeBotClient()
            bot = telegram_bot.StickerFiestaBot(store, client)
            pack = make_pack("Reply Pack", count=3)

            with patch.object(registry, "read_pack", return_value=pack), \
                 patch.object(registry, "execute_transfer", return_value=(None, "https://discord.com/guilds/123")) as mock_exec:
                bot.handle_update({
                    "update_id": 3,
                    "message": {
                        "message_id": 20,
                        "chat": {"id": 555},
                        "from": {"id": 999},
                        "text": "/export discord 123456789",
                        "reply_to_message": {"sticker": {"set_name": "ReplyPack"}},
                    },
                })

            mock_exec.assert_called_once()
            self.assertTrue(any("https://discord.com/guilds/123" in msg[1] for msg in client.messages))

    def test_track_sync_auto_update_and_untrack(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = FiestaStore(Path(tmp))
            client = FakeBotClient()
            bot = telegram_bot.StickerFiestaBot(store, client)
            pack_v1 = make_pack("Sync Pack", count=3)
            pack_v2 = make_pack("Sync Pack", count=4)

            with patch.object(registry, "read_pack", return_value=pack_v1):
                bot.handle_update({
                    "update_id": 4,
                    "message": {
                        "message_id": 30,
                        "chat": {"id": 555},
                        "from": {"id": 999},
                        "text": "/track https://t.me/addstickers/SyncPack",
                    },
                })
            self.assertEqual(len(client.documents), 1)

            # Unchanged sync does not re-send documents
            client.documents.clear()
            with patch.object(registry, "read_pack", return_value=pack_v1):
                bot.check_all_and_notify()
            self.assertEqual(len(client.documents), 0)

            # Changed pack automatically pushes new .wastickers document
            with patch.object(registry, "read_pack", return_value=pack_v2):
                bot.check_all_and_notify()
            self.assertEqual(len(client.documents), 1)
            self.assertIn("[Auto-update #1]", client.documents[0][3])

            # /list and /untrack
            bot.handle_update({
                "update_id": 5,
                "message": {"message_id": 31, "chat": {"id": 555}, "from": {"id": 999}, "text": "/list"},
            })
            self.assertTrue(any("Sync Pack" in msg[1] for msg in client.messages))

            bot.handle_update({
                "update_id": 6,
                "message": {"message_id": 32, "chat": {"id": 555}, "from": {"id": 999}, "text": "/untrack 1"},
            })
            self.assertEqual(store.list_tracked(chat_id="555"), [])

    def test_allowed_users_and_offset_persistence(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = FiestaStore(Path(tmp))
            client = FakeBotClient(updates=[{
                "update_id": 41,
                "message": {"message_id": 1, "chat": {"id": 100}, "from": {"id": 222}, "text": "/help"},
            }])
            bot = telegram_bot.StickerFiestaBot(store, client, allowed_users={111})
            processed = bot.poll_once(timeout=1)
            self.assertEqual(processed, 1)
            self.assertEqual(store.get_state("telegram_update_offset"), "42")
            self.assertTrue(any("restricted" in msg[1] for msg in client.messages))


if __name__ == "__main__":
    unittest.main()
