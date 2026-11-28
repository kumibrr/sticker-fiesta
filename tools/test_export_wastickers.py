import gzip
import importlib.util
import io
import json
import shutil
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path

from PIL import Image, ImageDraw

from tools import export_wastickers as export


class FixtureTelegram:
    def __init__(self):
        source = io.BytesIO()
        image = Image.new("RGBA", (80, 24))
        ImageDraw.Draw(image).rectangle((2, 2, 77, 21), fill="orange")
        image.save(source, "PNG")
        self.image = source.getvalue()
        self.count = 3
        self.downloads = 0

    def sticker_set(self, name):
        return {
            "name": name,
            "title": "Sample pack",
            "stickers": [
                {"file_id": f"file-{i}", "file_unique_id": f"unique-{i}", "emoji": "🙂"}
                for i in range(self.count)
            ],
        }

    def download(self, file_id):
        self.downloads += 1
        return self.image


class StickerExportTests(unittest.TestCase):
    def test_promoted_still_has_two_identical_frames(self):
        for lossless in (False, True):
            for alpha in (False, True):
                with self.subTest(lossless=lossless, alpha=alpha):
                    mode = "RGBA" if alpha else "RGB"
                    image = Image.new(mode, (512, 512))
                    color = (255, 90, 15, 100) if alpha else (255, 90, 15)
                    ImageDraw.Draw(image).rectangle((15, 15, 480, 480), fill=color)
                    buffer = io.BytesIO()
                    image.save(buffer, "WEBP", lossless=lossless)
                    promoted = export.promote_still_webp(buffer.getvalue())
                    with Image.open(io.BytesIO(promoted)) as result:
                        self.assertEqual((result.size, result.n_frames), ((512, 512), 2))
                        first = result.convert("RGBA")
                        result.seek(1)
                        second = result.convert("RGBA")
                        self.assertEqual(first.tobytes(), second.tobytes())
                        self.assertEqual(first.getpixel((50, 50))[3], 100 if alpha else 255)
                    self.assertLessEqual(len(promoted), 500_000)

    def assert_animated_sticker(self, output):
        with Image.open(io.BytesIO(output)) as sticker:
            self.assertTrue(sticker.is_animated)
            self.assertEqual(sticker.size, (512, 512))
            self.assertEqual(sticker.convert("RGBA").getpixel((0, 0))[3], 0)
        self.assertLessEqual(len(output), 500_000)

    @unittest.skipUnless(importlib.util.find_spec("rlottie_python"), "rlottie-python is not installed")
    def test_tgs_preserves_motion_and_transparency(self):
        layer = {
            "ddd": 0, "ind": 1, "ty": 4, "ip": 0, "op": 12, "st": 0, "sr": 1,
            "ks": {
                "o": {"a": 0, "k": 100}, "r": {"a": 0, "k": 0},
                "p": {"a": 1, "k": [{"t": 0, "s": [32, 64, 0], "e": [96, 64, 0],
                                       "i": {"x": 0.5, "y": 0.5}, "o": {"x": 0.5, "y": 0.5}},
                                      {"t": 11, "s": [96, 64, 0]}]},
                "a": {"a": 0, "k": [0, 0, 0]}, "s": {"a": 0, "k": [100, 100, 100]},
            },
            "shapes": [
                {"ty": "el", "d": 1, "p": {"a": 0, "k": [0, 0]}, "s": {"a": 0, "k": [30, 30]}},
                {"ty": "fl", "c": {"a": 0, "k": [0, 0.5, 1, 1]}, "o": {"a": 0, "k": 50}, "r": 1},
            ],
        }
        document = {"v": "5.5.2", "fr": 20, "ip": 0, "op": 12, "w": 128, "h": 128,
                    "ddd": 0, "assets": [], "layers": [layer]}
        output, animated = export.convert_sticker(gzip.compress(json.dumps(document).encode()), {"is_animated": True})
        self.assertTrue(animated)
        self.assert_animated_sticker(output)
        with Image.open(io.BytesIO(output)) as sticker:
            red, _, blue, alpha = sticker.convert("RGBA").getpixel((128, 256))
        self.assertLess(red, 20)
        self.assertGreater(blue, 230)
        self.assertAlmostEqual(alpha, 128, delta=5)

        document["layers"][0]["shapes"][1]["c"]["k"] = [1, 0, 0, 1]
        output, _ = export.convert_sticker(gzip.compress(json.dumps(document).encode()), {"is_animated": True})
        with Image.open(io.BytesIO(output)) as sticker:
            red, _, blue, _ = sticker.convert("RGBA").getpixel((128, 256))
        self.assertGreater(red, 230)
        self.assertLess(blue, 20)

    def create_webm(self):
        with tempfile.TemporaryDirectory() as directory:
            video = Path(directory) / "fixture.webm"
            frames = []
            for i in range(6):
                frame = Image.new("RGBA", (48, 24))
                ImageDraw.Draw(frame).ellipse((i * 5, 2, 10 + i * 5, 14), fill="cyan")
                frames.append(frame.tobytes())
            subprocess.run(
                ["ffmpeg", "-nostdin", "-loglevel", "error", "-filter_threads", "1", "-f", "rawvideo",
                 "-pixel_format", "rgba", "-video_size", "48x24", "-framerate", "20", "-i", "pipe:0",
                 "-c:v", "libvpx-vp9", "-pix_fmt", "yuva420p", "-threads", "1", str(video)],
                input=b"".join(frames), check=True, capture_output=True,
            )
            return video.read_bytes()

    @unittest.skipUnless(shutil.which("ffmpeg"), "FFmpeg is not installed")
    def test_webm_preserves_motion_and_transparency(self):
        output, animated = export.convert_sticker(self.create_webm(), {"is_video": True})
        self.assertTrue(animated)
        self.assert_animated_sticker(output)
        with Image.open(io.BytesIO(output)) as sticker:
            self.assertEqual(sticker.convert("RGBA").getpixel((480, 220))[3], 0)

    @unittest.skipUnless(shutil.which("ffmpeg"), "FFmpeg is not installed")
    def test_mixed_set_is_one_animated_pack_in_source_order(self):
        class MixedTelegram(FixtureTelegram):
            def sticker_set(self, name):
                data = super().sticker_set(name)
                data["stickers"][1]["is_video"] = True
                return data

            def download(self, file_id):
                return self.video if file_id == "file-1" else self.image

        telegram = MixedTelegram()
        telegram.video = self.create_webm()
        with tempfile.TemporaryDirectory() as directory:
            result = export.sync(telegram, "Sample", Path(directory))
            archive_path, = result.files
            with zipfile.ZipFile(archive_path) as archive:
                for i in range(1, 4):
                    with Image.open(io.BytesIO(archive.read(f"{i:03d}.webp"))) as sticker:
                        self.assertTrue(sticker.is_animated)
                        if i == 2:
                            self.assertGreater(sticker.n_frames, 2)
                        else:
                            self.assertEqual(sticker.n_frames, 2)

    def test_pack_sizes_preserve_every_sticker_without_an_underfilled_tail(self):
        for size in range(3, 201):
            with self.subTest(size=size):
                entries = list(range(size))
                packs = export.split_pack(entries)
                self.assertEqual([entry for pack in packs for entry in pack], entries)
                self.assertEqual(len(packs), (size + 29) // 30)
                self.assertTrue(all(3 <= len(pack) <= 30 for pack in packs))

    def test_small_pack_can_be_imported_without_losing_originals(self):
        self.assertEqual(export.split_pack([1, 2]), [[1, 2, 2]])

    def test_telegram_link_variations_and_unsafe_path(self):
        self.assertEqual(export.parse_name("https://t.me/addstickers/Sample_Pack?source=share"), "Sample_Pack")
        self.assertEqual(export.parse_name("tg://addstickers?set=Sample_Pack"), "Sample_Pack")
        for value in ("https://example.com/addstickers/foo", "../../tmp", "CON"):
            with self.subTest(value=value), self.assertRaises(export.ExportError):
                export.parse_name(value)

    def test_version_and_previous_export_survive_unchanged_and_failed_sync(self):
        telegram = FixtureTelegram()
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory)
            first = export.sync(telegram, "Sample", output)
            self.assertTrue(first.changed)
            archive_path, = first.files
            with zipfile.ZipFile(archive_path) as archive:
                self.assertEqual(archive.read("title.txt"), b"Sample pack")
                self.assertEqual(archive.read("author.txt"), b"Telegram")
                self.assertEqual(archive.namelist(), ["title.txt", "author.txt", "cover.png", "001.webp", "002.webp", "003.webp"])
                self.assertEqual(Image.open(io.BytesIO(archive.read("cover.png"))).size, (96, 96))
                with Image.open(io.BytesIO(archive.read("001.webp"))) as sticker:
                    self.assertEqual((sticker.size, sticker.format), ((512, 512), "WEBP"))
                    self.assertEqual(sticker.getpixel((0, 0))[3], 0)

            unchanged = export.sync(telegram, "Sample", output)
            self.assertFalse(unchanged.changed)
            self.assertEqual(unchanged.files, first.files)
            self.assertEqual(telegram.downloads, 3)

            manifest_path = output / "sample" / "manifest.json"
            before = json.loads(manifest_path.read_text())
            telegram.count = 4
            good_image = telegram.image
            telegram.image = b"not a sticker"
            with self.assertRaises(export.ExportError):
                export.sync(telegram, "Sample", output)
            self.assertEqual(json.loads(manifest_path.read_text()), before)
            self.assertTrue(archive_path.is_file())

            telegram.image = good_image
            second = export.sync(telegram, "Sample", output)
            self.assertTrue(second.changed)
            self.assertNotEqual(second.files, first.files)
            self.assertTrue(archive_path.is_file())
            with zipfile.ZipFile(second.files[0]) as archive:
                self.assertIn("004.webp", archive.namelist())


if __name__ == "__main__":
    unittest.main()
