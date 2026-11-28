import hmac
import io
import unittest
from unittest.mock import patch

from cryptography.hazmat.primitives import padding
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from PIL import Image

from tools.sticker_fiesta import signal
from tools.sticker_fiesta.model import TransferError


PACK_ID = "0102030405060708090a0b0c0d0e0f10"
PACK_KEY = bytes(range(32)).hex()
LINK = f"https://signal.art/addstickers/#pack_id={PACK_ID}&pack_key={PACK_KEY}"
CDN = f"https://cdn-ca.signal.org/stickers/{PACK_ID}/"

# Computed separately using OpenSSL HKDF with the fixture key.
AES_KEY = bytes.fromhex("64f46fd204462c27c05dd6f5db863edd9f286af100e5e9704efdd36ce89583ff")
MAC_KEY = bytes.fromhex("c483e5dfa58b86e9a7a2245b775677f5f6864b94f2302dcec6636f713de6de65")

MANIFEST = (
    b"\x0a\x06Signal\x12\x03Ada"  # title and author
    b"\x1a\x02\x08\x09"  # cover-only sticker 9
    b"\x22\x08\x08\x07\x12\x04\xf0\x9f\x90\xb1"  # sticker 7, cat emoji
    b"\x22\x02\x08\x00"  # sticker 0, no emoji
    b"\x2d\x01\x02\x03\x04"  # unknown fixed-width field
)


def encrypted(data):
    iv = bytes(16)
    padder = padding.PKCS7(128).padder()
    encryptor = Cipher(algorithms.AES(AES_KEY), modes.CBC(iv)).encryptor()
    body = iv + encryptor.update(padder.update(data) + padder.finalize()) + encryptor.finalize()
    return body + hmac.digest(MAC_KEY, body, "sha256")


def picture(color, *, animated=False):
    stream = io.BytesIO()
    image = Image.new("RGBA", (8, 8), color)
    if animated:
        image.save(stream, "PNG", save_all=True,
                   append_images=[Image.new("RGBA", (8, 8), "yellow")], duration=100)
    else:
        image.save(stream, "PNG")
    return stream.getvalue()


class SignalTransferTests(unittest.TestCase):
    def setUp(self):
        self.first = picture("red", animated=True)
        self.second = picture("blue")
        self.cover = picture("green")
        self.bodies = {
            CDN + "manifest.proto": encrypted(MANIFEST),
            CDN + "full/7": encrypted(self.first),
            CDN + "full/0": encrypted(self.second),
            CDN + "full/9": encrypted(self.cover),
        }
        patcher = patch("tools.sticker_fiesta.signal.request", side_effect=self.download)
        self.request = patcher.start()
        self.addCleanup(patcher.stop)

    def download(self, url, *, limit):
        return self.bodies[url]

    def test_restores_metadata_order_animation_and_separate_cover(self):
        pack = signal.read(LINK)

        self.assertEqual((pack.title, pack.publisher, pack.source), ("Signal", "Ada", "signal"))
        self.assertEqual([sticker.data for sticker in pack.stickers], [self.first, self.second])
        self.assertEqual([sticker.emojis for sticker in pack.stickers], [("🐱",), ()])
        self.assertEqual([sticker.format for sticker in pack.stickers], ["apng", "png"])
        self.assertEqual(pack.cover, self.cover)

    def test_uses_first_sticker_as_implicit_cover(self):
        self.bodies[CDN + "manifest.proto"] = encrypted(b"\x0a\x06Signal\x22\x02\x08\x07")
        pack = signal.read(LINK)

        self.assertEqual(pack.cover, self.first)
        self.assertEqual(len(pack.stickers), 1)
        self.assertEqual(self.request.call_count, 2)

    def test_rejects_tampered_encrypted_manifest_or_sticker(self):
        for suffix in ("manifest.proto", "full/7"):
            with self.subTest(suffix=suffix):
                url = CDN + suffix
                original = self.bodies[url]
                self.bodies[url] = original[:-1] + bytes((original[-1] ^ 1,))
                with self.assertRaisesRegex(TransferError, "authenticate") as failure:
                    signal.read(LINK)
                self.assertNotIn(PACK_KEY, str(failure.exception))
                self.bodies[url] = original

    def test_rejects_truncated_manifest_fields(self):
        self.bodies[CDN + "manifest.proto"] = encrypted(b"\x22\x05\x08\x07")
        with self.assertRaisesRegex(TransferError, "manifest"):
            signal.read(LINK)
        self.assertEqual(self.request.call_count, 1)

    def test_rejects_malformed_links_before_requesting_assets(self):
        for link in (
            LINK.replace("signal.art", "signal.art.invalid"),
            LINK.replace("/#", "/?"),
            LINK + "&pack_key=" + PACK_KEY,
            LINK[:-1],
        ):
            with self.subTest():
                with self.assertRaises(TransferError) as failure:
                    signal.read(link)
                self.assertNotIn(PACK_KEY, str(failure.exception))
        self.request.assert_not_called()
