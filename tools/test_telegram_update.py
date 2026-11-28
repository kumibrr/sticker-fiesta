import io
import unittest
from unittest.mock import patch

from PIL import Image

from tools.sticker_fiesta import telegram
from tools.sticker_fiesta.model import Pack, Sticker, TransferError


def image(name, color, emoji="🙂"):
    out = io.BytesIO()
    Image.new("RGBA", (32, 32), color).save(out, "PNG")
    return Sticker(name, out.getvalue(), "png", (emoji,))


class Server:
    def __init__(self, members, uploaded, *, report=None, artwork=None):
        self.members = [self.entry(item) for item in members]
        self.uploaded = iter(uploaded)
        self.title = "Previous"
        self.writes = []
        self.report = report
        self.artwork = artwork or {}

    @staticmethod
    def entry(item):
        return {"file_id": f"set-{item}", "file_unique_id": item, "emoji": "🙂", "emojis": ["🙂", "🎉"]}

    def __call__(self, token, method, /, **args):
        if method == "getMe":
            return {"username": "fixturebot"}
        if method == "getStickerSet":
            return {"sticker_type": "regular", "title": self.title, "stickers": [
                {key: value for key, value in entry.items() if key != "emojis"} for entry in self.members
            ]}
        if method == "uploadStickerFile":
            item = next(self.uploaded)
            return {"file_id": f"stage-{item}", "file_unique_id": item}
        self.writes.append(method)
        payload = args["payload"]
        if method == "addStickerToSet":
            item = payload["sticker"]["sticker"].removeprefix("stage-")
            if item != self.report:
                self.members.append(self.entry(item))
        elif method == "replaceStickerInSet":
            item = payload["sticker"]["sticker"].removeprefix("stage-")
            index = self.index(payload["old_sticker"])
            self.members[index] = self.entry(item)
        elif method == "deleteStickerFromSet":
            self.members.pop(self.index(payload["sticker"]))
        elif method == "setStickerPositionInSet":
            self.members.insert(payload["position"], self.members.pop(self.index(payload["sticker"])))
        elif method == "setStickerEmojiList":
            item = self.members[self.index(payload["sticker"])]
            item["emoji"] = payload["emoji_list"][0]
            item["emojis"] = payload["emoji_list"]
        elif method == "setStickerSetTitle":
            self.title = payload["title"]
        else:
            raise AssertionError(method)
        return True

    def index(self, identifier):
        return next(i for i, entry in enumerate(self.members) if entry["file_id"] == identifier)

    def download(self, token, entry):
        key = entry["file_unique_id"]
        return self.artwork[key] if key in self.artwork else key.encode()


class TelegramUpdateTests(unittest.TestCase):
    target = "12345/pack_by_fixturebot"
    desired = Pack("Next", "", (image("Second", "blue", "👍"), image("New", "green"), image("First", "red")))

    def apply(self, server):
        with patch.object(telegram, "_token", return_value="fixture"), \
                patch.object(telegram, "_call", side_effect=server), \
                patch.object(telegram, "_download", side_effect=server.download):
            return telegram.update(self.desired, self.target)

    def test_explicit_update_reuses_existing_assets_and_verifies_order(self):
        server = Server(["A", "B", "old"], ["B", "C", "A"])
        self.assertEqual(self.apply(server), "https://t.me/addstickers/pack_by_fixturebot")
        self.assertEqual([item["file_unique_id"] for item in server.members], ["B", "C", "A"])
        self.assertEqual(server.members[0]["emoji"], "👍")
        self.assertEqual(server.members[2]["emojis"], ["🙂"])
        self.assertEqual(server.writes.count("addStickerToSet"), 1)
        self.assertEqual(server.writes.count("deleteStickerFromSet"), 1)
        self.assertEqual(server.title, "Next")

    def test_checks_additions_before_deleting_obsolete_assets(self):
        server = Server(["A", "B", "old"], ["B", "C", "A"], report="C")
        with self.assertRaisesRegex(TransferError, "membership"):
            self.apply(server)
        self.assertEqual([item["file_unique_id"] for item in server.members], ["A", "B", "old"])
        self.assertNotIn("deleteStickerFromSet", server.writes)

    def test_duplicate_sticker_identity_fails_before_edits(self):
        server = Server(["A", "B", "old"], ["B", "B", "A"])
        with self.assertRaisesRegex(TransferError, "duplicate"):
            self.apply(server)
        self.assertEqual(server.writes, [])

    def test_full_set_uses_replacement_to_stay_within_capacity(self):
        server = Server(["A", "B", "old"], ["B", "C", "A"])
        with patch.object(telegram, "MAX_STICKERS", 3):
            self.apply(server)
        self.assertEqual(server.writes.count("replaceStickerInSet"), 1)
        self.assertNotIn("addStickerToSet", server.writes)
        self.assertNotIn("deleteStickerFromSet", server.writes)

    def test_retry_reuses_accepted_stickers_even_when_a_fresh_upload_has_a_new_id(self):
        artwork = {key: telegram._prepare(sticker)[1][2]
                   for key, sticker in zip(("B", "C", "A"), self.desired.stickers)}
        server = Server(["A", "C", "old"], ["B", "another-C", "another-A"], artwork=artwork)
        self.apply(server)
        self.assertEqual([item["file_unique_id"] for item in server.members], ["B", "C", "A"])
        self.assertEqual(server.writes.count("addStickerToSet"), 1)
        self.assertEqual(server.writes.count("deleteStickerFromSet"), 1)
