"""File-based handoffs for receivers that rely on a user or creator app."""

import base64
import io
import json
from dataclasses import dataclass
from zipfile import ZIP_DEFLATED, ZipFile

from PIL import Image

from tools import export_wastickers as legacy

from .archives import manifest_data
from .media import encode, frames, raster_format, whatsapp_webp
from .model import TransferError


def whatsapp_assets(pack):
    assets = {}
    converted = []
    for sticker in pack.stickers:
        key = (sticker.format, sticker.data)
        if key not in assets:
            assets[key] = whatsapp_webp(sticker)
        converted.append(assets[key])
    animated = any(is_animated for _, is_animated in converted)
    try:
        media = [
            legacy.promote_still_webp(data) if animated and not is_animated else data
            for data, is_animated in converted
        ]
        if pack.cover:
            cover = cover_png(pack, (96, 96), 50_000)
        else:
            cover = legacy.pack_cover(media[0])
        return media, cover, animated
    except (legacy.ExportError, OSError, ValueError) as error:
        raise TransferError(f"Could not convert the WhatsApp pack: {error}") from None


def whatsapp(pack, directory):
    media, cover, _ = whatsapp_assets(pack)
    try:
        parts = legacy.split_pack(media)
        for index, part in enumerate(parts, 1):
            suffix = f" ({index}/{len(parts)})" if len(parts) > 1 else ""
            title = pack.title[:128 - len(suffix)] + suffix
            legacy.write_pack(directory / f"pack-{index:02d}.wastickers", title, part,
                              author=(pack.publisher or "Sticker Fiesta")[:128], cover=cover)
    except (legacy.ExportError, OSError, ValueError) as error:
        raise TransferError(f"Could not create the WhatsApp packs: {error}") from None


def mobile(pack, directory, *, identity):
    media, cover, animated = whatsapp_assets(pack)
    if sum(len(data) for data in media) > 95 * 1024 * 1024:
        raise TransferError("The mobile pack exceeds the 128 MiB import limit.")
    payload = {
        "schema": 1,
        "id": identity,
        "title": pack.title[:128],
        "publisher": (pack.publisher or "Sticker Fiesta")[:128],
        "animated": animated,
        "cover": base64.b64encode(cover).decode(),
        "stickers": [{"data": base64.b64encode(data).decode(), "emojis": sticker.emojis[:3]}
                     for sticker, data in zip(pack.stickers, media)],
    }
    with (directory / "pack.stickerfiesta").open("w", encoding="utf-8") as file:
        json.dump(payload, file, ensure_ascii=False, separators=(",", ":"))


def check_size(data, maximum, name):
    if len(data) >= maximum:
        raise TransferError(f"{name} does not fit the receiver's {maximum // 1000} KB limit.")
    return data


def png_asset(sticker, size, maximum, *, static_only=False, max_duration=None):
    images, durations = frames(sticker)
    if static_only and len(images) > 1:
        raise TransferError(f"{sticker.name} is animated. This receiver profile requires static art.")
    if max_duration is not None and len(images) > 1 and sum(durations) > max_duration:
        raise TransferError(f"{sticker.name} exceeds the receiver's {max_duration / 1000:g}-second animation limit.")
    return check_size(encode(images, durations, "PNG", size), maximum, sticker.name)


def cover_png(pack, size, maximum):
    if pack.cover:
        with Image.open(io.BytesIO(pack.cover)) as image:
            image = image.convert("RGBA")
    else:
        images, _ = frames(pack.stickers[0])
        image = images[0]
    return check_size(encode([image], [100], "PNG", size), maximum, "The pack cover")


def signal(pack, directory):
    if len(pack.stickers) > 200:
        raise TransferError("Signal accepts up to 200 stickers in one pack.")
    with ZipFile(directory / "signal-creator.zip", "w", compression=ZIP_DEFLATED) as archive:
        files = []
        for index, sticker in enumerate(pack.stickers, 1):
            asset = png_asset(sticker, (512, 512), 300_000, max_duration=3000)
            name = f"stickers/{index:03d}.png"
            archive.writestr(name, asset)
            files.append((name, raster_format(asset)))
        archive.writestr("cover.png", cover_png(pack, (512, 512), 300_000))
        archive.writestr("pack.json", manifest_data(pack, files, "cover.png"))
        archive.writestr("Instructions.txt",
                         "Unzip this folder. Open Signal Desktop and choose File > Create/Upload Sticker Pack.\n"
                         "Drag the files from stickers/ in order. Use the title, author and emoji from pack.json.\n"
                         "Choose cover.png when asked for the pack cover.\n")


def line(pack, directory):
    if len(pack.stickers) not in {8, 16, 24, 32, 40}:
        raise TransferError("The static LINE profile accepts exactly 8, 16, 24, 32, or 40 stickers.")
    with ZipFile(directory / "line-static.zip", "w", compression=ZIP_DEFLATED) as archive:
        for index, sticker in enumerate(pack.stickers, 1):
            asset = png_asset(sticker, (370, 320), 1_000_000, static_only=True)
            archive.writestr(f"{index:02d}.png", asset)
        archive.writestr("main.png", cover_png(pack, (240, 240), 1_000_000))
        archive.writestr("tab.png", cover_png(pack, (96, 74), 1_000_000))
    if (directory / "line-static.zip").stat().st_size >= 60_000_000:
        raise TransferError("LINE accepts ZIP uploads under 60 MB.")
    (directory / "Instructions.txt").write_text(
        f"Create a static pack in LINE Creators Market and upload line-static.zip.\n"
        f"Pack title: {pack.title}\nPublisher: {pack.publisher}\n", encoding="utf-8"
    )


def line_animated(pack, directory):
    if len(pack.stickers) not in {8, 16, 24}:
        raise TransferError("The animated LINE profile accepts exactly 8, 16, or 24 stickers.")

    def animation(images, durations, size, name):
        if not 5 <= len(images) <= 20 or sum(durations) > 4000:
            raise TransferError(f"{name} needs 5–20 frames and at most four seconds for LINE.")
        content = encode(images, durations, "PNG", size, loop=1)
        with Image.open(io.BytesIO(content)) as result:
            if result.n_frames < 5:
                raise TransferError(f"{name} has fewer than five distinct consecutive LINE frames.")
        return check_size(content, 1_000_000, name)

    with ZipFile(directory / "line-animated.zip", "w", compression=ZIP_DEFLATED) as archive:
        for index, sticker in enumerate(pack.stickers, 1):
            images, durations = frames(sticker)
            archive.writestr(f"{index:02d}.png", animation(images, durations, (320, 270), sticker.name))
            if index == 1:
                archive.writestr("main.png", animation(images, durations, (240, 240), sticker.name))
        archive.writestr("tab.png", cover_png(pack, (96, 74), 1_000_000))
    (directory / "Instructions.txt").write_text(
        f"Create an animated pack in LINE Creators Market and upload line-animated.zip.\n"
        f"Pack title: {pack.title}\nPublisher: {pack.publisher}\n", encoding="utf-8"
    )


def imessage(pack, directory):
    catalog = "Stickers.xcstickers"
    root = f"{catalog}/Sticker Pack.stickerpack"
    info = {"author": "xcode", "version": 1}
    folders = []
    with ZipFile(directory / "imessage-assets.zip", "w", compression=ZIP_DEFLATED) as archive:
        archive.writestr(f"{catalog}/Contents.json", json.dumps({"info": info}))
        for index, sticker in enumerate(pack.stickers, 1):
            folder = f"{index:03d}.sticker"
            folders.append({"filename": folder})
            archive.writestr(f"{root}/{folder}/sticker.png", png_asset(sticker, (408, 408), 500_000))
            properties = {"filename": "sticker.png", "accessibility-label": sticker.description or sticker.name}
            archive.writestr(f"{root}/{folder}/Contents.json", json.dumps({"info": info, "properties": properties}))
        metadata = {"info": info, "properties": {"grid-size": "regular"}, "stickers": folders}
        archive.writestr(f"{root}/Contents.json", json.dumps(metadata, indent=2))
        archive.writestr("Instructions.txt",
                         "Unzip and add the sticker catalog to an Xcode Sticker Pack App or Messages extension.\n"
                         "Build and sign the Xcode target to use it in Messages.\n")


@dataclass(frozen=True)
class AssetProfile:
    instructions: str
    size: tuple[int, int]
    maximum: int = 4_000_000
    batch: int = 500
    format: str = "PNG"
    static_only: bool = False


ASSET_PROFILES = {
    "viber": AssetProfile("Create a pack in Viber and add the files in each numbered folder.", (490, 490),
                          batch=24, static_only=True),
    "kakao": AssetProfile("Use these PNG assets as artwork in Kakao Emoticon Studio. Check the selected submission category's count and size requirements.", (360, 360)),
    "wechat": AssetProfile("Use these PNG assets as artwork in the Weixin Sticker Open Platform. Prepare the album icon and required previews in the creator tool.", (240, 240), batch=24),
    "slack": AssetProfile("Add each PNG or GIF as a custom emoji in workspace settings; each upload is separate.", (128, 128), maximum=128_000, format="GIF"),
    "teams": AssetProfile("Add each PNG or GIF through Teams custom emoji, if your organization enables uploads.", (128, 128), maximum=256_000, format="GIF"),
    "snapchat": AssetProfile("Choose each image separately in Snap's sticker creation flow.", (512, 512), static_only=True),
    "instagram": AssetProfile("Choose an individual source image for a Cutout in Stories or Reels.", (512, 512), static_only=True),
    "tiktok": AssetProfile("Choose an individual image or GIF in the custom sticker editor in direct messages.", (512, 512), format="GIF"),
    "google-messages": AssetProfile("Choose an individual PNG from Photos to create a Photomoji.", (512, 512), static_only=True),
    "giphy": AssetProfile("Use the GIF media as creator material in GIPHY's uploader. Publish each sticker separately.", (512, 512), maximum=15_000_000, format="GIF"),
}


def prepared_artwork(pack, receiver):
    profile = ASSET_PROFILES[receiver]
    for index, sticker in enumerate(pack.stickers, 1):
        images, durations = frames(sticker)
        if profile.static_only and len(images) > 1:
            raise TransferError(f"{sticker.name} is animated. This receiver profile requires static art.")
        format_name = "PNG" if len(images) == 1 and receiver != "giphy" else profile.format
        data = check_size(encode(images, durations, format_name, profile.size), profile.maximum, sticker.name)
        if receiver == "slack" and format_name == "GIF":
            with Image.open(io.BytesIO(data)) as gif:
                if gif.n_frames > 50:
                    raise TransferError(f"{sticker.name} exceeds Slack's 50-frame GIF limit.")
        batch = (index - 1) // profile.batch + 1
        name = f"stickers-{batch:02d}/{index:03d}.{format_name.lower()}"
        yield sticker, name, data, raster_format(data)


def assets(pack, directory, receiver):
    profile = ASSET_PROFILES[receiver]
    with ZipFile(directory / f"{receiver}-artwork.zip", "w", compression=ZIP_DEFLATED) as archive:
        files = []
        for _, name, data, kind in prepared_artwork(pack, receiver):
            archive.writestr(name, data)
            files.append((name, kind))
        archive.writestr("pack.json", manifest_data(pack, files))
        archive.writestr("Instructions.txt", profile.instructions + "\n")
