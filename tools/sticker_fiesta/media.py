"""Normalize sticker assets with the same renderers used by the desktop exporter."""

import gzip
import io
import subprocess
import tempfile
import zipfile
from pathlib import Path

from PIL import Image, UnidentifiedImageError

from tools import export_wastickers as legacy

from .model import TransferError


RASTER_FORMATS = {
    "PNG": "png",
    "JPEG": "jpeg",
    "WEBP": "webp",
    "GIF": "gif",
}
MIME_TYPES = {
    "png": "image/png",
    "apng": "image/png",
    "jpeg": "image/jpeg",
    "webp": "image/webp",
    "gif": "image/gif",
    "webm": "video/webm",
    "tgs": "application/x-tgsticker",
    "was": "application/was",
    "lottie": "application/json",
}


def raster_format(data):
    try:
        with Image.open(io.BytesIO(data)) as image:
            format_name = RASTER_FORMATS.get(image.format)
            if format_name is None:
                raise TransferError("Unsupported raster image format.")
            if format_name == "png" and image.is_animated:
                return "apng"
            return format_name
    except (UnidentifiedImageError, Image.DecompressionBombError, OSError, ValueError):
        raise TransferError("Invalid raster sticker image.") from None


def frames(sticker):
    try:
        if sticker.format == "tgs":
            return legacy.render_tgs(sticker.data, reject_long=True)
        if sticker.format == "webm":
            return legacy.render_webm(sticker.data, reject_long=True)
        if sticker.format in {"was", "lottie"}:
            document = sticker.data
            if sticker.format == "was":
                with zipfile.ZipFile(io.BytesIO(sticker.data)) as archive:
                    info = archive.getinfo("animation/animation.json")
                    if info.file_size > legacy.MAX_DOWNLOAD_BYTES:
                        raise TransferError("The Lottie drawing exceeds 2 MiB.")
                    document = archive.read(info)
            return legacy.render_tgs(gzip.compress(document, mtime=0), reject_long=True)
        with Image.open(io.BytesIO(sticker.data)) as image:
            count = getattr(image, "n_frames", 1)
            if count > 240 or image.width * image.height * count > 68_000_000:
                raise TransferError("The sticker has too many animation pixels.")
            first = 1 if image.info.get("default_image") and count > 1 else 0
            result, durations = [], []
            for index in range(first, count):
                image.seek(index)
                result.append(image.convert("RGBA"))
                durations.append(max(1, round(image.info.get("duration") or 100)))
            return result, durations
    except (legacy.ExportError, zipfile.BadZipFile, OSError, KeyError, ValueError,
            Image.DecompressionBombError, UnidentifiedImageError) as error:
        raise TransferError(f"Could not render {sticker.name}: {error}") from None


def fitted(image, size):
    return legacy.square(image, size[0]) if size[0] == size[1] else fitted_rectangle(image, size)


def fitted_rectangle(image, size):
    scale = min(size[0] / image.width, size[1] / image.height)
    resized = image.resize((max(1, round(image.width * scale)), max(1, round(image.height * scale))),
                           Image.Resampling.LANCZOS)
    canvas = Image.new("RGBA", size)
    canvas.paste(resized, ((size[0] - resized.width) // 2, (size[1] - resized.height) // 2))
    return canvas


def encode(images, durations, format_name, size, *, loop=0):
    images = [fitted(image, size) for image in images]
    out = io.BytesIO()
    options = {"optimize": True} if format_name == "PNG" else {}
    if len(images) > 1:
        options.update(save_all=True, append_images=images[1:], duration=durations, loop=loop)
        if format_name == "PNG":
            options.update(disposal=[0] * len(images), blend=[0] * len(images))
        elif format_name == "GIF":
            options["disposal"] = 2
    images[0].save(out, format_name, **options)
    return out.getvalue()


def whatsapp_webp(sticker):
    images, durations = frames(sticker)
    try:
        if len(images) == 1:
            return legacy.static_webp(fitted(images[0], (512, 512))), False
        normalized_durations = [max(8, duration) for duration in durations]
        if sum(normalized_durations) > 10_000:
            raise TransferError(f"{sticker.name} exceeds WhatsApp's 10-second animation limit.")
        if (sticker.format == "webp" and len(sticker.data) <= legacy.MAX_ANIMATED_BYTES
                and all(image.size == (512, 512) for image in images)
                and durations == normalized_durations):
            return sticker.data, True
        return legacy.animated_webp([fitted(image, (512, 512)) for image in images], normalized_durations,
                                    strides=(1, 2, 3, 5, 8, 12, 20, 32))
    except legacy.ExportError as error:
        raise TransferError(f"{sticker.name}: {error}") from None


def telegram_video(sticker, images, durations):
    """Encode a bounded frame sequence as a silent VP9 WebM with alpha."""
    total = sum(durations)
    if total > 3000:
        raise TransferError(f"{sticker.name} exceeds Telegram's 3-second video limit.")
    with tempfile.TemporaryDirectory(prefix="sticker-fiesta-vp9-") as directory:
        raw = Path(directory) / "frames.rgba"
        output = Path(directory) / "sticker.webm"
        elapsed = 0
        samples = 0
        with raw.open("wb") as stream:
            for image, duration in zip(images, durations):
                elapsed += duration
                end = (elapsed * 30 + 999) // 1000
                if end > samples:
                    stream.write(fitted(image, (512, 512)).tobytes() * (end - samples))
                    samples = end
        for quality in (27, 35, 43, 51, 58):
            try:
                subprocess.run([
                    "ffmpeg", "-nostdin", "-loglevel", "error", "-y", "-f", "rawvideo",
                    "-pixel_format", "rgba", "-video_size", "512x512", "-framerate", "30", "-i", str(raw),
                    "-an", "-c:v", "libvpx-vp9", "-pix_fmt", "yuva420p", "-crf", str(quality), "-b:v", "0",
                    "-auto-alt-ref", "0", "-deadline", "good", "-cpu-used", "4", "-threads", "2", str(output),
                ], check=True, timeout=45, capture_output=True)
            except FileNotFoundError:
                raise TransferError("Telegram video output needs FFmpeg with the libvpx-vp9 encoder.") from None
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
                raise TransferError(f"Could not encode {sticker.name} as VP9 WebM.") from None
            if output.stat().st_size <= 256_000:
                return output.read_bytes()
    raise TransferError(f"{sticker.name} does not fit Telegram's 256 KB WebM limit.")
