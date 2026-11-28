"""Tests for the Sticker Fiesta web application and shared tracker."""

import http.client
import io
import json
import os
from pathlib import Path
import signal as os_signal
import socket
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch
from zipfile import ZipFile

from PIL import Image

from tools.sticker_fiesta import registry, webapp
from tools.sticker_fiesta.model import Pack, Sticker
from tools.sticker_fiesta.tracker import FiestaStore


def make_png(color=(19, 108, 84, 255), size=(512, 512)) -> bytes:
    buf = io.BytesIO()
    Image.new("RGBA", size, color).save(buf, "PNG")
    return buf.getvalue()


def make_pack(title="Web Pack", count=3) -> Pack:
    stickers = tuple(
        Sticker(
            name=f"Sticker {i}",
            data=make_png((30 + (i * 5) % 180, 140, 100 + (i * 3) % 120, 255)),
            format="png",
            emojis=("✨",),
        )
        for i in range(1, count + 1)
    )
    return Pack(title=title, publisher="Telegram", stickers=stickers, source="https://t.me/addstickers/WebPack")


class WebAppTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = FiestaStore(Path(self.tmp.name))
        self.server = webapp.create_server(self.store, host="127.0.0.1", port=0)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)
        self.tmp.cleanup()

    def request(self, method, path, body=None, headers=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        hdrs = dict(headers or {})
        if isinstance(body, dict):
            raw = json.dumps(body).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json")
        elif isinstance(body, bytes):
            raw = body
        else:
            raw = None
        conn.request(method, path, body=raw, headers=hdrs)
        res = conn.getresponse()
        data = res.read()
        resp_headers = dict(res.getheaders())
        conn.close()
        return res.status, resp_headers, data

    def test_index_and_providers_endpoint(self):
        status, headers, body = self.request("GET", "/")
        self.assertEqual(status, 200)
        self.assertIn("text/html", headers.get("Content-Type", ""))
        self.assertIn(b"Sticker Fiesta", body)
        self.assertIn(b".wastickers", body)

        with patch.dict(os.environ, {"TELEGRAM_BOT_TOKEN": "123:secret-value-never-exposed"}, clear=False):
            status, _, data = self.request("GET", "/api/providers")
        self.assertEqual(status, 200)
        payload = json.loads(data)
        self.assertTrue(payload["env"]["TELEGRAM_BOT_TOKEN"])
        self.assertNotIn(b"secret-value-never-exposed", data)
        receiver_ids = {r["id"] for r in payload["receivers"]}
        self.assertTrue({"whatsapp", "signal", "imessage", "line", "discord", "matrix", "slack", "viber"}.issubset(receiver_ids))

    def test_convert_large_telegram_pack_to_wastickers_with_previews_and_bundle(self):
        pack = make_pack("Holiday Set", count=31)
        with patch.object(registry, "read_pack", return_value=pack):
            status, _, data = self.request(
                "POST",
                "/api/convert",
                {"source": "telegram", "reference": "https://t.me/addstickers/HolidaySet", "receiver": "whatsapp"},
            )
        self.assertEqual(status, 200)
        result = json.loads(data)
        self.assertEqual(result["sticker_count"], 31)
        self.assertEqual(result["part_count"], 2)
        self.assertEqual(len(result["files"]), 2)
        self.assertTrue(result["files"][0]["download_name"].endswith("-part-01.wastickers"))
        self.assertIsNotNone(result["bundle_url"])
        self.assertEqual(len(result["previews"]), 31)

        # Download individual .wastickers part
        st, hdrs, part_bytes = self.request("GET", result["files"][0]["url"])
        self.assertEqual(st, 200)
        self.assertIn(".wastickers", hdrs.get("Content-Disposition", ""))
        with ZipFile(io.BytesIO(part_bytes)) as archive:
            self.assertIn("title.txt", archive.namelist())

        # Download combined bundle zip
        st, _, bundle_bytes = self.request("GET", result["bundle_url"])
        self.assertEqual(st, 200)
        with ZipFile(io.BytesIO(bundle_bytes)) as archive:
            self.assertEqual(len(archive.namelist()), 2)

        # Fetch sticker thumbnail preview
        st, hdrs, png_bytes = self.request("GET", result["previews"][0])
        self.assertEqual(st, 200)
        self.assertEqual(hdrs.get("Content-Type"), "image/png")
        self.assertTrue(png_bytes.startswith(b"\x89PNG"))

    def test_upload_local_image_and_export_to_signal_and_whatsapp(self):
        png = make_png()
        status, _, data = self.request(
            "POST",
            "/api/upload?filename=cat.png&receiver=whatsapp&title=My%20Cat",
            body=png,
            headers={"Content-Type": "application/octet-stream"},
        )
        self.assertEqual(status, 200)
        result = json.loads(data)
        self.assertEqual(result["title"], "My Cat")
        self.assertTrue(result["files"][0]["download_name"].endswith(".wastickers"))

        status, _, data = self.request(
            "POST",
            "/api/upload?filename=cat.png&receiver=signal&title=My%20Cat",
            body=png,
            headers={"Content-Type": "application/octet-stream"},
        )
        self.assertEqual(status, 200)
        result = json.loads(data)
        self.assertTrue(result["files"][0]["download_name"].endswith("-signal.zip"))

    def test_tracked_pack_lifecycle_and_csrf_guard(self):
        pack_v1 = make_pack("Tracked Set", count=3)
        pack_v2 = make_pack("Tracked Set", count=4)

        # Cross-origin POST is rejected
        status, _, _ = self.request(
            "POST",
            "/api/tracked",
            {"source": "telegram", "reference": "TrackedSet", "receiver": "whatsapp"},
            headers={"Origin": "https://evil.example"},
        )
        self.assertEqual(status, 403)

        with patch.object(registry, "read_pack", return_value=pack_v1):
            status, _, data = self.request(
                "POST",
                "/api/tracked",
                {"source": "telegram", "reference": "TrackedSet", "receiver": "whatsapp"},
            )
        self.assertEqual(status, 200)
        created = json.loads(data)
        self.assertTrue(created["changed"])
        tracked_id = created["tracked"]["id"]

        # Unchanged sync
        with patch.object(registry, "read_pack", return_value=pack_v1):
            status, _, data = self.request("POST", f"/api/tracked/{tracked_id}/sync")
        self.assertEqual(status, 200)
        self.assertFalse(json.loads(data)["changed"])

        # Changed sync via sync-all
        with patch.object(registry, "read_pack", return_value=pack_v2):
            status, _, data = self.request("POST", "/api/tracked/sync-all")
        self.assertEqual(status, 200)
        summary = json.loads(data)
        self.assertEqual(summary, {"checked": 1, "updated": 1, "failed": 0})

        # Delete tracked pack
        status, _, _ = self.request("DELETE", f"/api/tracked/{tracked_id}")
        self.assertEqual(status, 200)
        status, _, data = self.request("GET", "/api/tracked")
        self.assertEqual(json.loads(data)["items"], [])

    def test_cli_web_subcommand_starts_and_exits_cleanly(self):
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        with tempfile.TemporaryDirectory() as directory:
            with subprocess.Popen(
                [sys.executable, "-m", "tools.sticker_fiesta", "web", "--data", directory, "--port", str(port)],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            ) as proc:
                try:
                    line = proc.stdout.readline().strip()
                    self.assertEqual(line, f"Sticker Fiesta web app listening on http://127.0.0.1:{port}")
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
                    conn.request("GET", "/api/health")
                    res = conn.getresponse()
                    self.assertEqual((res.status, json.loads(res.read())), (200, {"ok": True}))
                    conn.close()
                finally:
                    if proc.poll() is None:
                        proc.send_signal(os_signal.SIGINT)
                self.assertEqual(proc.wait(timeout=5), 130)


if __name__ == "__main__":
    unittest.main()
