import { availableParallelism } from "node:os";
import { createHash } from "node:crypto";
import { writeFile } from "node:fs/promises";
import { join } from "node:path";
import { createZip, manifestData, WHATSAPP_EMOJI_COMMENT } from "./archives.ts";
import { encodeFrames, encodeStaticPng, imageInfo, packCover, promoteStillWebp, rasterFormat, renderFrames, splitPack, whatsappWebp } from "./media.ts";
import type { RenderedAnimation } from "./media.ts";
import { TransferError } from "./model.ts";
import type { Pack, Sticker } from "./model.ts";
import { mapOrdered } from "./transfer.ts";

type Size = [number, number];
type ZipFiles = Record<string, Uint8Array>;
type WhatsAppArtwork = { media: Buffer[]; cover: Buffer; animated: boolean };

const number = (value: number, digits: number) => String(value).padStart(digits, "0");
const text = (value: string) => Buffer.from(value);
const shorten = (value: string, length: number) => Array.from(value).slice(0, length).join("");
const PNG_END = Buffer.from("0000000049454e44ae426082", "hex");

// A single animated sticker can hold hundreds of MiB of decoded frames.
const STICKER_CONCURRENCY = Math.min(2, availableParallelism());

async function whatsappAssets(pack: Pack, { keepOriginalCover = false } = {}): Promise<WhatsAppArtwork> {
  const cache = new Map<string, ReturnType<typeof whatsappWebp>>();
  const converted = await mapOrdered(pack.stickers, STICKER_CONCURRENCY, async (sticker) => {
    const key = sticker.format + ":" + createHash("sha256").update(sticker.data).digest("hex");
    let asset = cache.get(key);
    if (!asset) {
      asset = whatsappWebp(sticker);
      cache.set(key, asset);
    }
    return asset;
  });
  const animated = converted.some((asset) => asset.animated);
  const promoted = new Map<Buffer, ReturnType<typeof promoteStillWebp>>();
  const media = await mapOrdered(converted, STICKER_CONCURRENCY, async ({ data, animated: isAnimated }) => {
    if (!animated || isAnimated) return data;
    let asset = promoted.get(data);
    if (!asset) {
      asset = promoteStillWebp(data);
      promoted.set(data, asset);
    }
    return asset;
  });

  if (keepOriginalCover && pack.cover && pack.cover.length <= 50_000 && pack.cover.subarray(-12).equals(PNG_END)) {
    const info = await imageInfo(pack.cover);
    // Both apps use cover bytes to decide whether an imported WhatsApp part changed.
    if (info.format === "png" && info.width === 96 && info.height === 96) {
      return { media, cover: pack.cover, animated };
    }
  }
  const cover = pack.cover ? await encodeStaticPng(pack.cover, [96, 96], 50_000) : await packCover(media[0]);
  return { media, cover, animated };
}

export async function writeWhatsapp(pack: Pack, directory: string): Promise<void> {
  await writeWhatsappParts(pack, directory, await whatsappAssets(pack));
}

export function whatsappArchiveVariant(pack: Pack): string {
  return pack.stickers.some(({ emojis }) => emojis.length) ? "emoji-zip-comment-v1" : "";
}

async function writeWhatsappParts(pack: Pack, directory: string, { media, cover }: WhatsAppArtwork): Promise<void> {
  const parts = splitPack(media.map((data, index) => ({ data, emojis: pack.stickers[index].emojis.slice(0, 3) })));
  for (const [index, part] of parts.entries()) {
    const suffix = parts.length > 1 ? ` (${index + 1}/${parts.length})` : "";
    const files: ZipFiles = {
      "title.txt": text(shorten(pack.title, 128 - suffix.length) + suffix),
      "author.txt": text(shorten(pack.publisher || "Sticker Fiesta", 128)),
      "cover.png": cover,
    };
    const tags: Record<string, readonly string[]> = {};
    for (const [position, { data, emojis }] of part.entries()) {
      const name = `${number(position + 1, 3)}.webp`;
      files[name] = data;
      if (emojis.length) tags[name] = emojis;
    }
    const comment = Object.keys(tags).length ? WHATSAPP_EMOJI_COMMENT + JSON.stringify(tags) : "";
    await writeFile(join(directory, `pack-${number(index + 1, 2)}.wastickers`), createZip(files, comment));
  }
}

export async function writeMobile(
  pack: Pack, directory: string, { identity, keepOriginalCover = false }: { identity: string; keepOriginalCover?: boolean },
): Promise<void> {
  await writeMobileFile(pack, directory, identity, await whatsappAssets(pack, { keepOriginalCover }));
}

export async function writeWhatsappDownloads(pack: Pack, directory: string, identity: string): Promise<void> {
  const artwork = await whatsappAssets(pack);
  await writeMobileFile(pack, directory, identity, artwork);
  await writeWhatsappParts(pack, directory, artwork);
}

async function writeMobileFile(
  pack: Pack, directory: string, identity: string, { media, cover, animated }: WhatsAppArtwork,
): Promise<void> {
  if (media.reduce((total, data) => total + data.length, 0) > 95 * 1024 * 1024) {
    throw new TransferError("The mobile pack exceeds the 128 MiB import limit.");
  }
  const payload = {
    schema: 1, id: identity,
    title: shorten(pack.title, 128),
    publisher: shorten(pack.publisher || "Sticker Fiesta", 128),
    animated, cover: cover.toString("base64"),
    stickers: pack.stickers.map((sticker, index) => ({
      data: media[index].toString("base64"), emojis: sticker.emojis.slice(0, 3),
    })),
  };
  await writeFile(join(directory, "pack.stickerfiesta"), JSON.stringify(payload));
}

function checkSize(data: Buffer, maximum: number, name: string) {
  if (data.length >= maximum) {
    throw new TransferError(`${name} does not fit the receiver's ${Math.floor(maximum / 1000)} KB limit.`);
  }
  return data;
}

function checkStatic(sticker: Sticker, frames: RenderedAnimation["frames"]) {
  if (frames.length > 1) {
    throw new TransferError(`${sticker.name} is animated. This receiver profile requires static art.`);
  }
}

type PngAssetOptions = { staticOnly?: boolean; maxDuration?: number };

async function encodePngAsset(sticker: Sticker, { frames, durations }: RenderedAnimation, size: Size, maximum: number,
  { staticOnly, maxDuration }: PngAssetOptions,
) {
  if (staticOnly) checkStatic(sticker, frames);
  if (maxDuration !== undefined && frames.length > 1 &&
      durations.reduce((a, b) => a + b, 0) > maxDuration) {
    throw new TransferError(`${sticker.name} exceeds the receiver's ${maxDuration / 1000}-second animation limit.`);
  }
  return checkSize(await encodeFrames(frames, durations, "PNG", size), maximum, sticker.name);
}

async function pngAsset(sticker: Sticker, size: Size, maximum: number, options: PngAssetOptions = {}) {
  return encodePngAsset(sticker, await renderFrames(sticker), size, maximum, options);
}

async function coverFramePng(first: RenderedAnimation["frames"][number], size: Size, maximum: number) {
  return checkSize(await encodeFrames([first], [100], "PNG", size), maximum, "The pack cover");
}

async function coverPng(pack: Pack, size: Size, maximum: number) {
  if (pack.cover) return encodeStaticPng(pack.cover, size, maximum);
  const { frames } = await renderFrames(pack.stickers[0], { firstFrameOnly: true });
  return coverFramePng(frames[0], size, maximum);
}

export async function writeSignal(pack: Pack, directory: string): Promise<void> {
  if (pack.stickers.length > 200) throw new TransferError("Signal accepts up to 200 stickers in one pack.");
  const output: ZipFiles = {};
  const artwork = await mapOrdered(pack.stickers, STICKER_CONCURRENCY, async (sticker, index) => {
    const size: Size = [512, 512];
    const animation = await renderFrames(sticker);
    const data = await encodePngAsset(sticker, animation, size, 300_000, { maxDuration: 3000 });
    const format = await rasterFormat(data);
    const cover = index === 0 && !pack.cover
      ? format === "png" ? data : await coverFramePng(animation.frames[0], size, 300_000)
      : undefined;
    return { name: `stickers/${number(index + 1, 3)}.png`, data, format, cover };
  });
  const files: [string, string][] = artwork.map(({ name, data, format }) => {
    output[name] = data;
    return [name, format];
  });
  output["cover.png"] = artwork[0].cover ?? await coverPng(pack, [512, 512], 300_000);
  output["pack.json"] = text(manifestData(pack, files, "cover.png"));
  output["Instructions.txt"] = text(
    "Unzip this folder. Open Signal Desktop and choose File > Create/Upload Sticker Pack.\n" +
    "Drag the files from stickers/ in order. Use the title, author and emoji from pack.json.\n" +
    "Choose cover.png when asked for the pack cover.\n",
  );
  await writeFile(join(directory, "signal-creator.zip"), createZip(output));
}

async function lineInstructions(pack: Pack, directory: string, profile: "static" | "animated") {
  await writeFile(join(directory, "Instructions.txt"),
    `Create a${profile === "animated" ? "n" : ""} ${profile} pack in LINE Creators Market and upload line-${profile}.zip.\n` +
    `Pack title: ${pack.title}\nPublisher: ${pack.publisher}\n`);
}

export async function writeLine(pack: Pack, directory: string): Promise<void> {
  if (![8, 16, 24, 32, 40].includes(pack.stickers.length)) {
    throw new TransferError("The static LINE profile accepts exactly 8, 16, 24, 32, or 40 stickers.");
  }
  const files: ZipFiles = {};
  const artwork = await mapOrdered(pack.stickers, STICKER_CONCURRENCY,
    (sticker) => pngAsset(sticker, [370, 320], 1_000_000, { staticOnly: true }));
  for (const [index, data] of artwork.entries()) files[`${number(index + 1, 2)}.png`] = data;
  files["main.png"] = await coverPng(pack, [240, 240], 1_000_000);
  files["tab.png"] = await coverPng(pack, [96, 74], 1_000_000);
  const data = createZip(files);
  if (data.length >= 60_000_000) throw new TransferError("LINE accepts ZIP uploads under 60 MB.");
  await writeFile(join(directory, "line-static.zip"), data);
  await lineInstructions(pack, directory, "static");
}

async function lineAnimation({ frames, durations }: RenderedAnimation, size: Size, name: string) {
  if (frames.length < 5 || frames.length > 20 || durations.reduce((a, b) => a + b, 0) > 4000) {
    throw new TransferError(`${name} needs 5–20 frames and at most four seconds for LINE.`);
  }
  const data = await encodeFrames(frames, durations, "PNG", size, { loop: 1 });
  if ((await imageInfo(data)).pages < 5) {
    throw new TransferError(`${name} has fewer than five distinct consecutive LINE frames.`);
  }
  return checkSize(data, 1_000_000, name);
}

export async function writeLineAnimated(pack: Pack, directory: string): Promise<void> {
  if (![8, 16, 24].includes(pack.stickers.length)) {
    throw new TransferError("The animated LINE profile accepts exactly 8, 16, or 24 stickers.");
  }
  const files: ZipFiles = {};
  const artwork = await mapOrdered(pack.stickers, STICKER_CONCURRENCY, async (sticker, index) => {
    const animation = await renderFrames(sticker);
    const data = await lineAnimation(animation, [320, 270], sticker.name);
    const main = index === 0 ? await lineAnimation(animation, [240, 240], sticker.name) : undefined;
    const tab = index === 0 && !pack.cover ? await coverFramePng(animation.frames[0], [96, 74], 1_000_000) : undefined;
    return { data, main, tab };
  });
  for (const [index, { data, main }] of artwork.entries()) {
    files[`${number(index + 1, 2)}.png`] = data;
    if (main) files["main.png"] = main;
  }
  files["tab.png"] = artwork[0].tab ?? await coverPng(pack, [96, 74], 1_000_000);
  await writeFile(join(directory, "line-animated.zip"), createZip(files));
  await lineInstructions(pack, directory, "animated");
}

export async function writeImessage(pack: Pack, directory: string): Promise<void> {
  const catalog = "Stickers.xcstickers";
  const root = `${catalog}/Sticker Pack.stickerpack`;
  const info = { author: "xcode", version: 1 };
  const files: ZipFiles = { [`${catalog}/Contents.json`]: text(JSON.stringify({ info })) };
  const stickers: { filename: string }[] = [];
  const artwork = await mapOrdered(pack.stickers, STICKER_CONCURRENCY,
    (sticker) => pngAsset(sticker, [408, 408], 500_000));
  for (const [index, sticker] of pack.stickers.entries()) {
    const folder = `${number(index + 1, 3)}.sticker`;
    stickers.push({ filename: folder });
    files[`${root}/${folder}/sticker.png`] = artwork[index];
    const properties = { filename: "sticker.png", "accessibility-label": sticker.description || sticker.name };
    files[`${root}/${folder}/Contents.json`] = text(JSON.stringify({ info, properties }));
  }
  files[`${root}/Contents.json`] = text(JSON.stringify({ info, properties: { "grid-size": "regular" }, stickers }, null, 2));
  files["Instructions.txt"] = text(
    "Unzip and add the sticker catalog to an Xcode Sticker Pack App or Messages extension.\n" +
    "Build and sign the Xcode target to use it in Messages.\n",
  );
  await writeFile(join(directory, "imessage-assets.zip"), createZip(files));
}

interface AssetProfile {
  instructions: string;
  size: Size;
  maximum?: number;
  batch?: number;
  format?: "GIF";
  staticOnly?: boolean;
}

const ASSET_PROFILES: Record<string, AssetProfile> = {
  viber: { instructions: "Create a pack in Viber and add the files in each numbered folder.", size: [490, 490], batch: 24, staticOnly: true },
  kakao: { instructions: "Use these PNG assets as artwork in Kakao Emoticon Studio. Check the selected submission category's count and size requirements.", size: [360, 360] },
  wechat: { instructions: "Use these PNG assets as artwork in the Weixin Sticker Open Platform. Prepare the album icon and required previews in the creator tool.", size: [240, 240], batch: 24 },
  slack: { instructions: "Add each PNG or GIF as a custom emoji in workspace settings. Each upload is separate.", size: [128, 128], maximum: 128_000, format: "GIF" },
  teams: { instructions: "Add each PNG or GIF through Teams custom emoji, if your organization enables uploads.", size: [128, 128], maximum: 256_000, format: "GIF" },
  snapchat: { instructions: "Choose each image separately in Snap's sticker creation flow.", size: [512, 512], staticOnly: true },
  instagram: { instructions: "Choose an individual source image for a Cutout in Stories or Reels.", size: [512, 512], staticOnly: true },
  tiktok: { instructions: "Choose an individual image or GIF in the custom sticker editor in direct messages.", size: [512, 512], format: "GIF" },
  "google-messages": { instructions: "Choose an individual PNG from Photos to create a Photomoji.", size: [512, 512], staticOnly: true },
  giphy: { instructions: "Use the GIF media as creator material in GIPHY's uploader. Publish each sticker separately.", size: [512, 512], maximum: 15_000_000, format: "GIF" },
};

function assetProfile(receiver: string): AssetProfile {
  if (!Object.hasOwn(ASSET_PROFILES, receiver)) throw new TransferError(`Unsupported artwork receiver: ${receiver}.`);
  return ASSET_PROFILES[receiver];
}

export function artworkInstructions(receiver: string): string {
  return assetProfile(receiver).instructions;
}

export async function preparedArtwork(pack: Pack, receiver: string): Promise<Array<{
  sticker: Sticker; name: string; data: Buffer; format: string;
}>> {
  const profile = assetProfile(receiver);
  return mapOrdered(pack.stickers, STICKER_CONCURRENCY, async (sticker, index) => {
    const { frames, durations } = await renderFrames(sticker);
    if (profile.staticOnly) checkStatic(sticker, frames);
    const kind = frames.length === 1 && receiver !== "giphy" ? "PNG" : profile.format ?? "PNG";
    const data = checkSize(await encodeFrames(frames, durations, kind, profile.size), profile.maximum ?? 4_000_000, sticker.name);
    const info = await imageInfo(data);
    if (receiver === "slack" && kind === "GIF" && info.pages > 50) {
      throw new TransferError(`${sticker.name} exceeds Slack's 50-frame GIF limit.`);
    }
    const batch = Math.floor(index / (profile.batch ?? 500)) + 1;
    const name = `stickers-${number(batch, 2)}/${number(index + 1, 3)}.${kind.toLowerCase()}`;
    return { sticker, name, data, format: info.format };
  });
}

export async function writeAssets(pack: Pack, directory: string, receiver: string): Promise<void> {
  const profile = assetProfile(receiver);
  const artwork = await preparedArtwork(pack, receiver);
  const files: ZipFiles = {
    "pack.json": text(manifestData(pack, artwork.map(({ name, format }) => [name, format]))),
    "Instructions.txt": text(profile.instructions + "\n"),
  };
  for (const { name, data } of artwork) files[name] = data;
  await writeFile(join(directory, `${receiver}-artwork.zip`), createZip(files));
}
