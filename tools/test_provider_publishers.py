import io
import os
import unittest
from unittest.mock import patch

from PIL import Image

from tools.sticker_fiesta import giphy, http, receivers, slack
from tools.sticker_fiesta.model import Pack, Sticker, TransferError


def artwork(color):
    image = Image.new("RGBA", (24, 24))
    image.paste(color, (4, 4, 15, 15))
    return image


def pack():
    stream = io.BytesIO()
    artwork("red").save(stream, "PNG", save_all=True, append_images=[artwork("blue")],
                        duration=[100, 100], loop=0)
    return Pack("Moving Art", "Ada", (Sticker("Two Colors", stream.getvalue(), "apng"),))


class PublisherTests(unittest.TestCase):
    @patch.dict(os.environ, {"SLACK_ADMIN_TOKEN": "fixture"})
    def test_slack_verifies_hosted_artwork_before_publishing(self):
        chosen = pack()
        hosted = list(receivers.prepared_artwork(chosen, "slack"))[0]
        base = "https://sticker-files.example.com/example/"
        with patch.object(http, "request", return_value=hosted[2]) as read, \
                patch.object(http, "json_request", return_value={"ok": True}) as publish:
            message = slack.write(chosen, base)
        self.assertEqual(read.call_args.args, (base + hosted[1],))
        self.assertNotIn("headers", read.call_args.kwargs)
        self.assertEqual(publish.call_args.args, ("https://slack.com/api/admin.emoji.add",))
        self.assertEqual(publish.call_args.kwargs["query"], {"name": "moving_art_001", "url": base + hosted[1]})
        self.assertIn("1 custom emoji", message)

    @patch.dict(os.environ, {"SLACK_ADMIN_TOKEN": "fixture"})
    def test_slack_does_not_publish_when_hosted_artwork_differs(self):
        with patch.object(http, "request", return_value=b"unexpected"), \
                patch.object(http, "json_request") as publish:
            with self.assertRaisesRegex(TransferError, "does not match"):
                slack.write(pack(), "https://sticker-files.example.com/example/")
        publish.assert_not_called()

    @patch.dict(os.environ, {"SLACK_ADMIN_TOKEN": "fixture"})
    def test_slack_retries_only_the_rate_limited_submission(self):
        chosen = pack()
        host = list(receivers.prepared_artwork(chosen, "slack"))[0][2]
        with patch.object(http, "request", return_value=host), \
                patch.object(http, "json_request", side_effect=[
                    http.HTTPStatusError("slack.com", 429, 13), {"ok": True}
                ]) as publish, patch.object(slack.time, "sleep") as wait:
            self.assertIn("1 custom emoji", slack.write(chosen, "https://sticker-files.example.com/"))
        wait.assert_called_once_with(13)
        self.assertEqual(publish.call_args_list[0], publish.call_args_list[1])

    @patch.dict(os.environ, {"GIPHY_API_KEY": "fixture", "GIPHY_CHANNEL": ""})
    def test_giphy_uploads_gif_and_reports_accepted_id(self):
        with patch.object(http, "json_request", return_value={"data": {"id": "fiesta123"}, "meta": {"status": 200}}) as api:
            result = giphy.write(pack(), "fiesta,animals")
        self.assertIn("fiesta123", result)
        args, kwargs = api.call_args
        self.assertEqual(args, ("https://upload.giphy.com/v1/gifs",))
        self.assertEqual(kwargs["method"], "POST")
        self.assertIn(b"image/gif", kwargs["data"])
        self.assertIn(b"fiesta,animals", kwargs["data"])
        self.assertNotIn(b'name="username"', kwargs["data"])
