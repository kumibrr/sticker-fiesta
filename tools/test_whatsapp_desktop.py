import io
import json
import sqlite3
import tempfile
import unittest
from contextlib import closing
from pathlib import Path

from PIL import Image

from tools.sticker_fiesta import whatsapp_desktop
from tools.sticker_fiesta.model import TransferError


class WhatsAppDesktopTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.database = self.root / "Sticker #1.sqlite"
        self.assets = self.root / "stickers"
        self.assets.mkdir()
        (self.assets / "nested").mkdir()
        self.reference = self.root / "pack.json"
        self.select_pack("fixture-pack")

        red = Image.new("RGBA", (16, 16), "red")
        blue = Image.new("RGBA", (16, 16), "blue")
        self.still = self.image_file("z.webp", red, "WEBP")
        self.animated = self.image_file("nested/a.webp", blue, "WEBP", save_all=True,
                                        append_images=[red], duration=[100, 100])
        self.cover = self.image_file("tray.png", blue, "PNG")

        with closing(sqlite3.connect(self.database)) as database, database:
            database.executescript("""
                CREATE TABLE ZWACDABSTRACTSTICKERPACK (
                    Z_PK INTEGER PRIMARY KEY, ZSTICKERPACKID TEXT,
                    ZNAME TEXT, ZPUBLISHER TEXT, ZSTICKERCOUNT INTEGER,
                    ZTRAYIMAGEFILEPATH TEXT, ZTRAYFILELENGTH INTEGER
                );
                CREATE TABLE ZWACDSTICKER (
                    Z_PK INTEGER PRIMARY KEY, ZSTICKERPACK INTEGER, ZSORT INTEGER,
                    ZRELATIVEIMAGEPATH TEXT, ZACCESSIBILITYTEXT TEXT, ZFILELENGTH INTEGER
                );
            """)
            database.executemany("INSERT INTO ZWACDABSTRACTSTICKERPACK VALUES (?, ?, ?, ?, ?, ?, ?)", [
                (1, "fixture-pack", "Synthetic pack", "Example creator", 2, "tray.png", len(self.cover)),
                (2, "other-pack", "Other pack", None, 1, None, None),
            ])
            database.executemany("INSERT INTO ZWACDSTICKER VALUES (?, ?, ?, ?, ?, ?)", [
                (1, 1, 9, "nested/a.webp", "Blue then red", len(self.animated)),
                (2, 1, 3, "z.webp", "Red square", len(self.still)),
                (3, 2, 0, "missing.webp", "Other pack", None),
            ])

    def image_file(self, name, image, format_name, **options):
        stream = io.BytesIO()
        image.save(stream, format_name, **options)
        data = stream.getvalue()
        (self.assets / name).write_bytes(data)
        return data

    def select_pack(self, pack_id):
        self.reference.write_text(json.dumps({
            "database": self.database.name,
            "assets": "stickers",
            "pack_id": pack_id,
        }), encoding="utf-8")

    def edit(self, query, parameters=()):
        with closing(sqlite3.connect(self.database)) as database, database:
            database.execute(query, parameters)

    def test_reads_only_the_selected_pack_in_recorded_order(self):
        before = self.database.read_bytes()
        pack = whatsapp_desktop.read(self.reference)
        self.assertEqual((pack.title, pack.publisher), ("Synthetic pack", "Example creator"))
        self.assertEqual(pack.source, "whatsapp-desktop:fixture-pack")
        self.assertEqual(pack.cover, self.cover)
        self.assertEqual([(item.name, item.description, item.format) for item in pack.stickers], [
            ("z", "Red square", "webp"), ("a", "Blue then red", "webp"),
        ])
        self.assertEqual([item.data for item in pack.stickers], [self.still, self.animated])
        self.assertEqual(self.database.read_bytes(), before)
        self.assertEqual(sorted(path.name for path in self.root.iterdir()),
                         ["Sticker #1.sqlite", "pack.json", "stickers"])

    def test_rejects_a_pack_with_a_missing_sticker_file(self):
        (self.assets / "z.webp").unlink()
        with self.assertRaisesRegex(TransferError, "missing.*sticker|sticker.*missing"):
            whatsapp_desktop.read(self.reference)

    def test_rejects_a_pack_with_fewer_rows_than_advertised(self):
        self.edit("DELETE FROM ZWACDSTICKER WHERE Z_PK = 2")
        with self.assertRaisesRegex(TransferError, "sticker count"):
            whatsapp_desktop.read(self.reference)

    def test_rejects_a_missing_referenced_tray(self):
        (self.assets / "tray.png").unlink()
        with self.assertRaisesRegex(TransferError, "missing.*tray|tray.*missing"):
            whatsapp_desktop.read(self.reference)

    def test_allows_pack_without_a_local_tray_reference(self):
        self.edit("UPDATE ZWACDABSTRACTSTICKERPACK SET ZTRAYIMAGEFILEPATH = NULL, ZTRAYFILELENGTH = NULL")
        self.assertIsNone(whatsapp_desktop.read(self.reference).cover)

    def test_rejects_a_duplicate_sort_position(self):
        self.edit("UPDATE ZWACDSTICKER SET ZSORT = 3 WHERE Z_PK = 1")
        with self.assertRaisesRegex(TransferError, "sticker order"):
            whatsapp_desktop.read(self.reference)

    def test_rejects_paths_outside_the_assets_root(self):
        outside = self.root / "external.webp"
        outside.write_bytes(self.still)
        symbolic = self.assets / "link.webp"
        try:
            symbolic.symlink_to(outside)
        except (NotImplementedError, OSError):
            paths = ("../external.webp", str(outside), "https://example.invalid/sticker.webp")
        else:
            paths = ("../external.webp", str(outside), "https://example.invalid/sticker.webp", "link.webp")
        for invalid_path in paths:
            with self.subTest(path=invalid_path):
                self.edit("UPDATE ZWACDSTICKER SET ZRELATIVEIMAGEPATH = ? WHERE Z_PK = 2", (invalid_path,))
                with self.assertRaisesRegex(TransferError, "unsafe.*path"):
                    whatsapp_desktop.read(self.reference)

    def test_checks_expected_asset_length(self):
        self.edit("UPDATE ZWACDSTICKER SET ZFILELENGTH = 1 WHERE Z_PK = 2")
        with self.assertRaisesRegex(TransferError, "sticker.*length"):
            whatsapp_desktop.read(self.reference)

    def test_rejects_a_non_webp_sticker_using_a_webp_filename(self):
        (self.assets / "z.webp").write_bytes(self.cover)
        self.edit("UPDATE ZWACDSTICKER SET ZFILELENGTH = NULL WHERE Z_PK = 2")
        with self.assertRaisesRegex(TransferError, "WebP"):
            whatsapp_desktop.read(self.reference)

    def test_rejects_an_unrecognized_schema(self):
        self.edit("ALTER TABLE ZWACDSTICKER RENAME COLUMN ZSORT TO REMOVED_ORDER")
        with self.assertRaisesRegex(TransferError, "schema"):
            whatsapp_desktop.read(self.reference)

    def test_pack_id_is_exact_and_used_as_a_query_parameter(self):
        for pack_id in ("FIXTURE-PACK", "' OR 1=1 --"):
            with self.subTest(pack_id=pack_id):
                self.select_pack(pack_id)
                with self.assertRaisesRegex(TransferError, "exactly one"):
                    whatsapp_desktop.read(self.reference)

    def test_rejects_duplicate_pack_ids(self):
        self.edit("UPDATE ZWACDABSTRACTSTICKERPACK SET ZSTICKERPACKID = 'fixture-pack' WHERE Z_PK = 2")
        with self.assertRaisesRegex(TransferError, "exactly one"):
            whatsapp_desktop.read(self.reference)

    def test_requires_a_checkpointed_snapshot(self):
        with closing(sqlite3.connect(self.database)) as database:
            database.execute("PRAGMA journal_mode=WAL")
            with database:
                database.execute("UPDATE ZWACDABSTRACTSTICKERPACK SET ZNAME = 'Updated pack' WHERE Z_PK = 1")
            with self.assertRaisesRegex(TransferError, "checkpointed"):
                whatsapp_desktop.read(self.reference)


if __name__ == "__main__":
    unittest.main()
