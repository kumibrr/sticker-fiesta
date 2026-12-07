import { createDecipheriv, createHash, createHmac, hkdfSync, timingSafeEqual } from "node:crypto";
import { unzipSync } from "fflate";
import { readArchive } from "../archives.ts";
import { httpRequest, jsonRequest } from "../http.ts";
import { rasterFormat } from "../media.ts";
import { createPack, createSticker, MAX_PACK_BYTES, MAX_STICKERS, TransferError, validateText } from "../model.ts";
import type { Pack, Sticker } from "../model.ts";

export const WHATSAPP_PACK_LINK = /^(?:(https?):\/\/)?(?:wa\.me|(?:api|www)\.whatsapp\.com)\/stickerpack\/([a-z0-9_-]{1,128})\/?(?:\?[^\s#]*)?$/i;
const PACK_ID = /^[a-zA-Z0-9_-]{1,128}$/;
export const MEDIA_TYPES: Record<string, "webp" | "was"> = Object.freeze({
  "image/webp": "webp",
  "application/was": "was",
});

export function isRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

export function parseWhatsappLink(value: string): string {
  const match = WHATSAPP_PACK_LINK.exec(value.trim());
  if (!match || match[1]?.toLowerCase() === "http") {
    throw new TransferError("Enter a WhatsApp https://wa.me/stickerpack/ link.");
  }
  return match[2];
}

export function isWhatsappCatalogReference(reference: string): boolean {
  return /^https?:\/\//i.test(reference) || WHATSAPP_PACK_LINK.test(reference);
}

function catalogItems(metadata: Record<string, unknown>): unknown[] {
  const items = metadata.stickers;
  if (!Array.isArray(items) || items.length < 1 || items.length > MAX_STICKERS) {
    throw new TransferError("WhatsApp did not return a valid sticker list.");
  }
  return items;
}

export async function catalog(packId: string): Promise<Record<string, unknown>> {
  if (!PACK_ID.test(packId)) throw new TransferError("Invalid WhatsApp pack ID.");
  const response = await jsonRequest("https://static.whatsapp.net/sticker", {
    query: { lottie: 1, cat: "sticker_pack_data", id: packId, lg: "en" },
  });
  if (!Array.isArray(response) || response.length !== 1 || !isRecord(response[0])) {
    throw new TransferError("WhatsApp did not return a single public catalog pack.");
  }
  const metadata = response[0];
  if (metadata["sticker-pack-id"] !== packId) throw new TransferError("WhatsApp returned a different catalog pack.");
  catalogItems(metadata);
  return metadata;
}

function binaryField(value: unknown): Buffer {
  if (typeof value !== "string" || !/^[A-Za-z0-9+/]{43}=$/.test(value)) {
    throw new TransferError("WhatsApp did not supply valid media integrity metadata.");
  }
  return Buffer.from(value, "base64");
}

function digest(data: Buffer): Buffer {
  return createHash("sha256").update(data).digest();
}

async function download(item: Record<string, unknown>): Promise<{ data: Buffer; format: "webp" | "was" }> {
  const path = item["direct-path"];
  if (typeof path !== "string" || !path.startsWith("/v/") || /[#\\\x00-\x20]/.test(path)) {
    throw new TransferError("WhatsApp did not provide a usable catalog media path.");
  }
  const mime = item.mimetype;
  if (typeof mime !== "string" || !Object.hasOwn(MEDIA_TYPES, mime)) {
    throw new TransferError("WhatsApp returned an unsupported sticker format.");
  }
  const format = MEDIA_TYPES[mime];
  const mediaKey = binaryField(item["media-key"]);
  const fileHash = binaryField(item["file-hash"]);
  const encryptedHash = binaryField(item["enc-file-hash"]);
  const encrypted = await httpRequest("https://mmg.whatsapp.net" + path);
  if (encrypted.length <= 10 || !timingSafeEqual(digest(encrypted), encryptedHash)) {
    throw new TransferError("WhatsApp sticker ciphertext did not pass its integrity check.");
  }
  const keys = Buffer.from(hkdfSync("sha256", mediaKey, Buffer.alloc(0), "WhatsApp Image Keys", 80));
  const iv = keys.subarray(0, 16);
  const ciphertext = encrypted.subarray(0, -10);
  const tag = createHmac("sha256", keys.subarray(48)).update(iv).update(ciphertext).digest().subarray(0, 10);
  if (!timingSafeEqual(tag, encrypted.subarray(-10))) {
    throw new TransferError("WhatsApp sticker authentication failed.");
  }
  let data: Buffer;
  try {
    const decipher = createDecipheriv("aes-256-cbc", keys.subarray(16, 48), iv);
    data = Buffer.concat([decipher.update(ciphertext), decipher.final()]);
  } catch {
    throw new TransferError("WhatsApp returned invalid encrypted sticker data.");
  }
  if (!timingSafeEqual(digest(data), fileHash)) {
    throw new TransferError("WhatsApp sticker did not pass its plaintext integrity check.");
  }
  if (format === "webp" && await rasterFormat(data) !== "webp") {
    throw new TransferError("WhatsApp returned a different media format.");
  }
  return { data, format };
}

export async function packFromCatalog(metadata: Record<string, unknown>): Promise<Pack> {
  const id = metadata["sticker-pack-id"];
  if (typeof id !== "string" || !PACK_ID.test(id)) throw new TransferError("Invalid WhatsApp pack ID.");
  const stickers: Sticker[] = [];
  let total = 0;
  for (const item of catalogItems(metadata)) {
    if (!isRecord(item)) throw new TransferError("WhatsApp returned an invalid sticker entry.");
    const { data, format } = await download(item);
    total += data.length;
    if (total > MAX_PACK_BYTES) throw new TransferError("WhatsApp catalog pack exceeds 128 MiB.");
    const emojis = item.emojis ?? [];
    if (!Array.isArray(emojis)) throw new TransferError("WhatsApp returned an invalid emoji list.");
    stickers.push(createSticker({
      name: `Sticker ${stickers.length + 1}`, data, format, emojis,
      description: validateText(item["accessibility-text"] ?? "", "sticker description", { maximum: 1024, allowEmpty: true }),
    }));
  }
  return createPack({
    title: validateText(metadata.name, "pack title"),
    publisher: validateText(metadata.publisher ?? "", "pack publisher", { allowEmpty: true }),
    stickers, source: `https://wa.me/stickerpack/${id}`,
  });
}

export async function readWhatsapp(reference: string, options: { selection?: string } = {}): Promise<Pack> {
  if (isWhatsappCatalogReference(reference.trim())) return packFromCatalog(await catalog(parseWhatsappLink(reference)));
  return readArchive(reference, { ...options, chatExport: true });
}

function tiffMetadata(exif: Buffer): Record<string, unknown> {
  if (exif.subarray(0, 6).equals(Buffer.from("Exif\0\0"))) exif = exif.subarray(6);
  if (exif.length < 8) return {};
  const order = exif.toString("ascii", 0, 2);
  if (order !== "II" && order !== "MM") return {};
  const word = (at: number) => order === "II" ? exif.readUInt16LE(at) : exif.readUInt16BE(at);
  const long = (at: number) => order === "II" ? exif.readUInt32LE(at) : exif.readUInt32BE(at);
  const start = long(4);
  if (word(2) !== 42 || start < 8 || start + 2 > exif.length) return {};
  const count = word(start);
  const end = start + 2 + count * 12;
  if (count > 128 || end > exif.length) return {};
  for (let at = start + 2; at < end; at += 12) {
    if (word(at) !== 0x5741) continue;
    const size = long(at + 4);
    if (![1, 2, 7].includes(word(at + 2)) || size < 1 || size > 4096) return {};
    const offset = size <= 4 ? at + 8 : long(at + 8);
    if (offset + size > exif.length) return {};
    const parsed: unknown = JSON.parse(exif.toString("utf8", offset, offset + size).replace(/\0+$/, ""));
    return isRecord(parsed) ? parsed : {};
  }
  return {};
}

export function metadataFromWebp(data: Buffer): Record<string, unknown> {
  if (data.length < 12 || data.toString("ascii", 0, 4) !== "RIFF" ||
      data.toString("ascii", 8, 12) !== "WEBP") return {};
  const end = data.readUInt32LE(4) + 8;
  if (end > data.length) return {};
  try {
    for (let at = 12; at + 8 <= end;) {
      const size = data.readUInt32LE(at + 4);
      const next = at + 8 + size;
      if (next + size % 2 > end) return {};
      if (data.toString("ascii", at, at + 4) === "EXIF") return tiffMetadata(data.subarray(at + 8, next));
      at = next + size % 2;
    }
  } catch {
    return {};
  }
  return {};
}

export function metadataFromWas(data: Buffer): Record<string, unknown> {
  const animation = "animation/animation.json";
  const override = animation + ".overridden_metadata";
  try {
    let hasOverride = false;
    const entries = unzipSync(data, {
      filter(file) {
        if (file.name === override) hasOverride = true;
        return (file.name === animation || file.name === override) && file.originalSize <= 2 * 1024 * 1024;
      },
    });
    const entry = entries[hasOverride ? override : animation];
    if (!entry) return {};
    const parsed: unknown = JSON.parse(Buffer.from(entry).toString("utf8"));
    if (!isRecord(parsed)) return {};
    if (hasOverride) return parsed;
    const props = isRecord(parsed.metadata) ? parsed.metadata.customProps : null;
    return isRecord(props) ? props : {};
  } catch {
    return {};
  }
}

export async function identifyPublicPack(data: Buffer, fmt: string): Promise<Pack | null> {
  const metadata = fmt === "webp" ? metadataFromWebp(data) : fmt === "was" ? metadataFromWas(data) : {};
  const id = metadata["sticker-pack-id"];
  if (typeof id !== "string" || !PACK_ID.test(id)) return null;
  let matched: Record<string, unknown>;
  try {
    matched = await catalog(id);
  } catch (error) {
    if (error instanceof TransferError) return null;
    throw error;
  }
  const hash = digest(data);
  for (const item of catalogItems(matched)) {
    if (isRecord(item) && timingSafeEqual(binaryField(item["file-hash"]), hash)) return packFromCatalog(matched);
  }
  return null;
}
