import io
import json
import tempfile
import unittest
import zipfile
from pathlib import Path

from PIL import Image

from tools.sticker_fiesta import archives, receivers
from tools.sticker_fiesta.model import Pack, Sticker, TransferError
from tools.sticker_fiesta.transfer import deliver


def png(color="red"):
    stream = io.BytesIO()
    Image.new("RGBA", (24, 16), color).save(stream, "PNG")
    return stream.getvalue()


class TransferTests(unittest.TestCase):
    def test_archive_preserves_order_metadata_and_bytes(self):
        pack = Pack("Animals", "Ada", (
            Sticker("zebra", png(), "png", ("🦓",), "A zebra"),
            Sticker("aardvark", png("blue"), "png"),
        ))
        with tempfile.TemporaryDirectory() as tmp:
            output = deliver(pack, "files", Path(tmp), archives.write)
            restored = archives.read(str(output.directory / "pack.zip"))
        self.assertEqual(restored, pack)

    def test_whatsapp_preserves_large_set_as_consistent_numbered_parts(self):
        pack = Pack("Animals", "Ada", tuple(
            Sticker(f"sticker {i}", png(), "png") for i in range(31)
        ))
        with tempfile.TemporaryDirectory() as tmp:
            result = deliver(pack, "whatsapp", Path(tmp), receivers.whatsapp)
            duplicate = deliver(pack, "whatsapp", Path(tmp), receivers.whatsapp)
            self.assertFalse(duplicate.changed)
            self.assertEqual(result.directory, duplicate.directory)
            files = sorted(result.directory.glob("*.wastickers"))
            self.assertEqual(len(files), 2)
            counts = []
            for i, path in enumerate(files, 1):
                with zipfile.ZipFile(path) as archive:
                    counts.append(sum(name.endswith(".webp") for name in archive.namelist()))
                    self.assertEqual(archive.read("author.txt"), b"Ada")
                    self.assertEqual(archive.read("title.txt").decode(), f"Animals ({i}/2)")
            self.assertEqual(counts, [28, 3])

    def test_failed_revision_leaves_previous_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            first = Pack("Original", "Ada", (Sticker("one", png(), "png"),))
            original = deliver(first, "files", root, archives.write)
            updated = Pack("Changed", "Ada", first.stickers)

            def fail(pack, stage):
                (stage / "partial").write_bytes(b"partial")
                raise TransferError("conversion failed")

            with self.assertRaisesRegex(TransferError, "conversion failed"):
                deliver(updated, "files", root, fail)
            self.assertEqual(list(root.iterdir()), [original.directory])
            self.assertTrue((original.directory / "pack.zip").exists())

    def test_watch_rebuilds_if_an_export_changes_without_changing_size(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            pack = Pack("Original", "Ada", (Sticker("one", png(), "png"),))
            first = deliver(pack, "files", root, archives.write)
            archive = first.directory / "pack.zip"
            archive.write_bytes(bytes(archive.stat().st_size))
            restored = deliver(pack, "files", root, archives.write)
            self.assertTrue(restored.changed)
            self.assertNotEqual(first.directory, restored.directory)
            self.assertEqual(archives.read(str(restored.directory / "pack.zip")), pack)

    def test_archive_rejects_paths_outside_archive(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "unsafe.zip"
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("../01.png", png())
                archive.writestr("manifest.json", json.dumps({"title": "test", "stickers": []}))
            with self.assertRaises(TransferError):
                archives.read(str(path))
