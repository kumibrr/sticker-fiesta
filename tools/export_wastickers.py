#!/usr/bin/env python3
"""Mirror Telegram sets into versioned Sticker Maker archives."""

import argparse
import getpass
import gzip
import hashlib
import io
import json
import math
import os
import re
import subprocess
import sys
import tempfile
import time
import uuid
import zipfile
import zlib
from dataclasses import dataclass
from http.client import HTTPException
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import parse_qs, quote, urlencode, urlsplit
from urllib.request import urlopen

from PIL import Image, UnidentifiedImageError


TELEGRAM_API = "https://api.telegram.org"
MAX_DOWNLOAD_BYTES = 2 * 1024 * 1024
MAX_STATIC_BYTES = 100_000
MAX_ANIMATED_BYTES = 500_000
FRAME_RATE = 20
MAX_SECONDS = 10
EXPORT_FORMAT_VERSION = 2
WINDOWS_DEVICE = re.compile(r"CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]", re.IGNORECASE)


class ExportError(Exception):
    pass


def parse_name(value):
    value = value.strip()
    if "/" in value:
        parsed = urlsplit(value if "://" in value else "https://" + value)
        if parsed.scheme == "tg" and parsed.netloc in ("addstickers", "addemoji"):
            value = parse_qs(parsed.query).get("set", [""])[0]
        elif parsed.scheme in ("https", "http") and parsed.netloc.lower() in ("t.me", "telegram.me", "telegram.dog"):
            match = re.fullmatch(r"/(?:addstickers|addemoji)/([a-zA-Z0-9_]+)/?", parsed.path)
            value = match[1] if match else ""
        else:
            value = ""
    if not re.fullmatch(r"[a-zA-Z][a-zA-Z0-9_]{0,63}", value) or WINDOWS_DEVICE.fullmatch(value):
        raise ExportError("Enter a Telegram t.me/addstickers link or the set's short name.")
    return value


def split_pack(stickers):
    if not stickers:
        return []
    if len(stickers) < 3:
        return [stickers + [stickers[-1]] * (3 - len(stickers))]
    parts = [stickers[i:i + 30] for i in range(0, len(stickers), 30)]
    missing = 3 - len(parts[-1])
    if missing > 0:
        parts[-1][:0] = parts[-2][-missing:]
        del parts[-2][-missing:]
    return parts


class Telegram:
    def __init__(self, token):
        if not re.fullmatch(r"[0-9]+:[a-zA-Z0-9_-]{20,}", token):
            raise ExportError("Enter the bot token provided by Telegram's @BotFather.")
        self.token = token

    def fetch(self, path, action):
        try:
            with urlopen(TELEGRAM_API + path, timeout=30) as response:
                data = response.read(MAX_DOWNLOAD_BYTES + 1)
        except HTTPError as error:
            with error:
                if error.code in (401, 404) and action == "getStickerSet":
                    raise ExportError("Telegram rejected the bot token. Check it with @BotFather.") from None
                if error.code == 400 and action == "getStickerSet":
                    raise ExportError("Telegram could not find this sticker set. Check its current link.") from None
                raise ExportError(f"Telegram returned HTTP {error.code} while trying to {action}.") from None
        except (OSError, HTTPException):
            raise ExportError(f"Could not reach Telegram to {action}. Check your connection and retry.") from None
        if len(data) > MAX_DOWNLOAD_BYTES:
            raise ExportError(f"Telegram returned too much data while trying to {action}.")
        return data

    def request(self, method, **params):
        data = self.fetch(f"/bot{self.token}/{method}?{urlencode(params)}", method)
        try:
            result = json.loads(data)
        except (ValueError, UnicodeError):
            raise ExportError(f"Telegram returned an invalid response for {method}.") from None
        if not isinstance(result, dict) or not result.get("ok") or not isinstance(result.get("result"), dict):
            raise ExportError(f"Telegram did not provide the requested data for {method}.")
        return result["result"]

    def sticker_set(self, name):
        return self.request("getStickerSet", name=name)

    def download(self, file_id):
        path = self.request("getFile", file_id=file_id).get("file_path")
        if not isinstance(path, str) or not re.fullmatch(r"[a-zA-Z0-9_./-]+", path):
            raise ExportError("Telegram did not provide a sticker download.")
        if any(segment in ("", ".", "..") for segment in path.split("/")):
            raise ExportError("Telegram returned an invalid sticker file path.")
        return self.fetch(f"/file/bot{self.token}/{quote(path, safe='/')}", "download a sticker")


def square(image, size):
    image = image.convert("RGBA")
    factor = size / max(image.size)
    dimensions = tuple(max(1, round(side * factor)) for side in image.size)
    image = image.resize(dimensions, Image.Resampling.LANCZOS)
    canvas = Image.new("RGBA", (size, size))
    canvas.paste(image, ((size - image.width) // 2, (size - image.height) // 2))
    return canvas


def static_webp(image):
    for quality in (90, 75, 60, 45, 30, 15):
        data = io.BytesIO()
        image.save(data, "WEBP", quality=quality, method=4)
        if data.tell() <= MAX_STATIC_BYTES:
            return data.getvalue()
    raise ExportError("This static sticker could not fit WhatsApp's 100 KB limit.")


def riff_chunk(tag, payload):
    return tag + len(payload).to_bytes(4, "little") + payload + bytes(len(payload) % 2)


def promote_still_webp(data):
    """Wrap a still image in two matching frames without lossy re-encoding."""
    with Image.open(io.BytesIO(data)) as image:
        width, height = image.size
        has_alpha = image.mode == "RGBA"
    frame_chunks = []
    icc_profile = b""
    offset = 12
    end = int.from_bytes(data[4:8], "little") + 8
    while offset + 8 <= end:
        tag = data[offset:offset + 4]
        size = int.from_bytes(data[offset + 4:offset + 8], "little")
        next_offset = offset + 8 + size + size % 2
        if next_offset > min(end, len(data)):
            raise ExportError("The static WebP has a truncated image chunk.")
        if tag in (b"ALPH", b"VP8 ", b"VP8L"):
            frame_chunks.append(data[offset:next_offset])
        elif tag == b"ICCP":
            icc_profile = data[offset:next_offset]
        offset = next_offset

    if not any(chunk[:4] in (b"VP8 ", b"VP8L") for chunk in frame_chunks):
        raise ExportError("The static WebP has no image payload.")
    dimensions = (width - 1).to_bytes(3, "little") + (height - 1).to_bytes(3, "little")
    flags = 0x02 | (0x10 if has_alpha else 0) | (0x20 if icc_profile else 0)
    extended = riff_chunk(b"VP8X", bytes([flags, 0, 0, 0]) + dimensions)
    animation = riff_chunk(b"ANIM", bytes(6))
    # Frame starts at (0, 0), lasts 100 ms, and replaces the previous frame.
    frame_header = bytes(6) + dimensions + (100).to_bytes(3, "little") + b"\x02"
    frame = riff_chunk(b"ANMF", frame_header + b"".join(frame_chunks))
    return riff_chunk(b"RIFF", b"WEBP" + extended + icc_profile + animation + frame * 2)


def animated_webp(frames, durations, *, strides=(1, 2, 3)):
    if len(frames) == 1:
        return static_webp(frames[0]), False
    for stride in strides:
        selected = frames[::stride]
        if len(selected) < 2:
            break
        timing = [sum(durations[i:i + stride]) for i in range(0, len(frames), stride)]
        for quality in (82, 65, 48, 30, 14):
            data = io.BytesIO()
            selected[0].save(
                data, "WEBP", save_all=True, append_images=selected[1:],
                duration=timing, loop=0, quality=quality, method=4,
            )
            if data.tell() > MAX_ANIMATED_BYTES:
                continue
            with Image.open(data) as decoded:
                if decoded.is_animated:
                    return data.getvalue(), True
            if stride == 1:
                return static_webp(selected[0]), False
    raise ExportError("This animated sticker could not fit WhatsApp's 500 KB limit.")


def render_tgs(data, *, reject_long=False):
    try:
        from rlottie_python import LottieAnimation
    except ImportError:
        raise ExportError("TGS stickers need rlottie-python from tools/requirements.txt.") from None
    try:
        with gzip.GzipFile(fileobj=io.BytesIO(data)) as source:
            document = source.read(MAX_DOWNLOAD_BYTES + 1)
        if len(document) > MAX_DOWNLOAD_BYTES:
            raise ExportError("The TGS drawing is too large to render.")
        spec = json.loads(document)
        if not isinstance(spec, dict):
            raise ExportError("The TGS sticker does not contain a Lottie object.")
        width, height = int(spec["w"]), int(spec["h"])
        if not all(1 <= dimension <= 512 for dimension in (width, height)):
            raise ExportError("The TGS sticker has invalid dimensions.")
        if any(isinstance(asset, dict) and "p" in asset for asset in spec.get("assets", [])):
            raise ExportError("The TGS sticker contains a raster image reference.")
        with tempfile.TemporaryDirectory(prefix="wussat-tgs-") as directory:
            # rlottie-python gives every from_data() call the same model cache key.
            source = Path(directory) / "animation.json"
            source.write_bytes(document)
            with LottieAnimation.from_file(str(source)) as animation:
                fps = animation.lottie_animation_get_framerate()
                count = animation.lottie_animation_get_totalframe()
                if not count or not 1 <= fps <= 120:
                    raise ExportError("The TGS sticker has invalid timing.")
                if reject_long and count / fps > MAX_SECONDS:
                    raise ExportError("The animation exceeds the renderer's 10-second limit.")
                scale = 512 / max(width, height)
                duration = min(MAX_SECONDS, count / fps)
                frames = []
                for i in range(math.ceil(duration * FRAME_RATE)):
                    frame = min(count - 1, round(i * fps / FRAME_RATE))
                    rgba = animation.render_pillow_frame(
                        frame_num=frame, width=max(1, round(width * scale)), height=max(1, round(height * scale)),
                    )
                    # The renderer supplies premultiplied channels; WebP needs straight alpha.
                    frames.append(square(Image.frombytes("RGBa", rgba.size, rgba.tobytes()), 512))
    except (OSError, EOFError, zlib.error, RuntimeError, KeyError, ValueError, TypeError, OverflowError) as error:
        raise ExportError("Could not render the TGS sticker.") from error
    return frames, [1000 // FRAME_RATE] * len(frames)


def render_webm(data, *, reject_long=False):
    with tempfile.TemporaryDirectory(prefix="wussat-video-") as directory:
        work = Path(directory)
        source = work / "input.webm"
        source.write_bytes(data)
        filters = (
            f"fps={FRAME_RATE},scale=512:512:force_original_aspect_ratio=decrease:flags=lanczos,"
            "format=rgba,pad=512:512:(ow-iw)/2:(oh-ih)/2:color=black@0"
        )
        duration = MAX_SECONDS + 1 / FRAME_RATE if reject_long else MAX_SECONDS
        try:
            subprocess.run(
                ["ffmpeg", "-nostdin", "-loglevel", "error", "-filter_threads", "1",
                 "-threads", "1", "-f", "matroska", "-protocol_whitelist", "file", "-c:v", "libvpx-vp9",
                 "-i", str(source), "-map", "0:v:0", "-an",
                 "-t", str(duration), "-vf", filters, "-threads", "1", str(work / "%03d.png")],
                check=True, timeout=60, capture_output=True,
            )
        except FileNotFoundError:
            raise ExportError("WebM stickers need FFmpeg with the libvpx-vp9 decoder on PATH.") from None
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            raise ExportError("Could not decode the WebM sticker with FFmpeg's libvpx-vp9 decoder.") from None
        outputs = sorted(work.glob("*.png"))
        if reject_long and len(outputs) > MAX_SECONDS * FRAME_RATE:
            raise ExportError("The video exceeds the renderer's 10-second limit.")
        frames = []
        for file in outputs:
            with Image.open(file) as image:
                frames.append(image.convert("RGBA"))
    if not frames:
        raise ExportError("The WebM sticker has no video frames.")
    return frames, [1000 // FRAME_RATE] * len(frames)


def convert_sticker(data, sticker):
    try:
        if sticker.get("is_animated"):
            return animated_webp(*render_tgs(data))
        if sticker.get("is_video"):
            return animated_webp(*render_webm(data))
        with Image.open(io.BytesIO(data)) as image:
            if image.format == "WEBP" and image.size == (512, 512) and not image.is_animated and len(data) <= MAX_STATIC_BYTES:
                image.load()
                return data, False
            return static_webp(square(image, 512)), False
    except (UnidentifiedImageError, Image.DecompressionBombError, OSError, ValueError):
        raise ExportError("The sticker image could not be read or encoded.") from None


def pack_cover(sticker):
    with Image.open(io.BytesIO(sticker)) as image:
        cover = image.convert("RGBA")
        for i in range(1, image.n_frames):
            if cover.getbbox():
                break
            image.seek(i)
            cover = image.convert("RGBA")
    buffer = io.BytesIO()
    square(cover, 96).save(buffer, "PNG", optimize=True)
    return buffer.getvalue()


def write_pack(path, title, stickers, *, author="Telegram", cover=None):
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("title.txt", title)
        archive.writestr("author.txt", author)
        archive.writestr("cover.png", cover if cover is not None else pack_cover(stickers[0]))
        for i, sticker in enumerate(stickers, 1):
            archive.writestr(f"{i:03d}.webp", sticker)


@dataclass(frozen=True)
class ExportResult:
    changed: bool
    files: tuple[Path, ...]


def previous_files(root, digest):
    try:
        manifest = json.loads((root / "manifest.json").read_text(encoding="utf-8"))
        if manifest.get("digest") != digest:
            return ()
        files = manifest["files"]
        if not isinstance(files, list) or not all(
            isinstance(path, str) and re.fullmatch(r"v-[a-f0-9-]+/[a-z0-9_-]+\.wastickers", path)
            for path in files
        ):
            return ()
        archives = tuple(root / path for path in files)
        return archives if all(path.is_file() for path in archives) else ()
    except (OSError, AttributeError, KeyError, UnicodeError, ValueError):
        return ()


def sync(telegram, name, output):
    name = parse_name(name)
    source = telegram.sticker_set(name)
    title = source.get("title")
    stickers = source.get("stickers")
    if not isinstance(title, str) or not title.strip() or not isinstance(stickers, list) or not stickers:
        raise ExportError("Telegram did not return a sticker set with a name and stickers.")
    if any(not isinstance(s, dict) or not isinstance(s.get("file_id"), str) for s in stickers):
        raise ExportError("Telegram returned a sticker without a download ID.")
    title = " ".join(title.split())
    source_identity = [[s.get("file_unique_id") or s["file_id"], s.get("is_animated"), s.get("is_video")]
                       for s in stickers]
    digest = hashlib.sha256(
        json.dumps([EXPORT_FORMAT_VERSION, name.lower(), title, source_identity]).encode()
    ).hexdigest()
    root = output / name.lower()
    cached = previous_files(root, digest)
    if cached:
        return ExportResult(False, cached)

    use_animation = any(s.get("is_animated") or s.get("is_video") for s in stickers)
    media = []
    for i, sticker in enumerate(stickers, 1):
        try:
            data, is_animated = convert_sticker(telegram.download(sticker["file_id"]), sticker)
            if use_animation and not is_animated:
                data = promote_still_webp(data)
        except ExportError as error:
            raise ExportError(f"Sticker {i} of {len(stickers)}: {error}") from None
        media.append(data)
    parts = split_pack(media)
    root.mkdir(parents=True, exist_ok=True)
    revision = f"v-{digest[:12]}-{uuid.uuid4().hex[:8]}"
    result = root / revision
    with tempfile.TemporaryDirectory(prefix=".export-", dir=root) as directory:
        stage = Path(directory) / "pack"
        stage.mkdir()
        files = []
        for i, part in enumerate(parts, 1):
            suffix = f" ({i}/{len(parts)})" if len(parts) > 1 else ""
            filename = f"{name.lower()}-{digest[:12]}-{i:02d}.wastickers"
            write_pack(stage / filename, title[:128 - len(suffix)] + suffix, part)
            files.append(f"{revision}/{filename}")
        link_type = "addemoji" if source.get("sticker_type") == "custom_emoji" else "addstickers"
        manifest = {
            "source": f"https://t.me/{link_type}/{name}",
            "digest": digest,
            "sticker_count": len(stickers),
            "files": files,
        }
        manifest_stage = Path(directory) / "manifest.json"
        manifest_stage.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
        stage.replace(result)
        manifest_stage.replace(root / "manifest.json")
    return ExportResult(True, tuple(root / file for file in files))


def positive_minutes(value):
    minutes = float(value)
    if not math.isfinite(minutes) or minutes < 1:
        raise argparse.ArgumentTypeError("use an interval of one minute or longer")
    return minutes


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("links", nargs="+", metavar="LINK", help="Telegram sticker set links or short names")
    parser.add_argument("--output", type=Path, default=Path("exports"), help="export directory (default: %(default)s)")
    parser.add_argument("--watch", type=positive_minutes, metavar="MINUTES", help="repeat the checks at this interval until stopped")
    args = parser.parse_args()
    try:
        names = {}
        for link in args.links:
            name = parse_name(link)
            names.setdefault(name.lower(), name)
        token = os.environ.get("TELEGRAM_BOT_TOKEN", "").strip()
        if not token and sys.stdin.isatty():
            token = getpass.getpass("Telegram bot token from @BotFather: ").strip()
        if not token:
            raise ExportError("Set TELEGRAM_BOT_TOKEN or run interactively to enter the token.")
        telegram = Telegram(token)
    except (ExportError, ValueError) as error:
        parser.error(str(error))
    try:
        while True:
            failed = False
            for name in names.values():
                try:
                    result = sync(telegram, name, args.output)
                    status = "Exported" if result.changed else "Unchanged"
                    print(f"{name}: {status}", flush=True)
                    if result.changed or not args.watch:
                        for archive in result.files:
                            print(f"  {archive.resolve()}", flush=True)
                except (ExportError, OSError) as error:
                    print(f"{name}: {error}", file=sys.stderr, flush=True)
                    failed = True
            if not args.watch:
                return int(failed)
            time.sleep(args.watch * 60)
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    sys.exit(main())
