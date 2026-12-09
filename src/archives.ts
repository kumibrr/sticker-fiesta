import { createHash } from "node:crypto";
import { createReadStream } from "node:fs";
import { open, readdir, realpath, stat, writeFile } from "node:fs/promises";
import type { FileHandle } from "node:fs/promises";
import { homedir } from "node:os";
import { basename, extname, join, posix } from "node:path";
import { crc32, inflateRawSync } from "node:zlib";
import { Zip, ZipPassThrough, zipSync } from "fflate";
import type { Zippable } from "fflate";
import { encodeFrames, imageInfo, rasterFormat, renderFrames, validateMobileWebp } from "./media.ts";
import type { RenderedFrame } from "./media.ts";
import { createPack, createSticker, MAX_ASSET_BYTES, MAX_PACK_BYTES, MAX_STICKERS, TransferError, validateText } from "./model.ts";
import type { Pack, Sticker, StickerFormat } from "./model.ts";
import { mapOrdered } from "./transfer.ts";

const RASTER = new Set([".png", ".webp", ".gif", ".apng", ".jpg", ".jpeg"]);
const SPECIAL = new Map<string, StickerFormat>([[".tgs", "tgs"], [".webm", "webm"], [".was", "was"], [".lottie", "lottie"]]);
const CHAT_STICKER = /(?:^STK-|(?:^|[-_])STICKER[-_]).*\.(?:webp|was)$/i;
const CHAT_TRANSCRIPT = /^(?:_chat|whatsapp chat(?: .+)?)\.txt$/i;
const ANDROID_CHAT_MEDIA = /^(?:STK|IMG|VID|AUD|PTT|DOC)-\d{8}-WA\d+\.[a-z0-9]{2,6}$/i;
const XCODE_PACK_MANIFEST = /(?:^|\/)[^/]+\.stickerpack\/Contents\.json$/;
const CREATOR_MANIFESTS = new Set(["contents.json", "sticker_packs.wasticker"]);
const UTF8 = new TextDecoder("utf-8", { fatal: true });
export const WHATSAPP_EMOJI_COMMENT = "Sticker Fiesta emojis v1\n";
const WHATSAPP_EMOJI_PREFIX = Buffer.from(WHATSAPP_EMOJI_COMMENT);
// ZIP headers use local calendar fields. A fixed date keeps identical exports byte-for-byte stable.
const ZIP_EPOCH = new Date(1980, 0, 1);

interface ArchiveChoice { id: string; label: string; sticker_count?: number }

export class ArchiveSelectionRequired extends TransferError {
  readonly choices: readonly ArchiveChoice[];

  constructor(message: string, choices: readonly ArchiveChoice[]) {
    super(message);
    const titles = new Map<string, number>();
    for (const { label } of choices) titles.set(label, (titles.get(label) ?? 0) + 1);
    this.choices = choices.map((choice) => ({
      ...choice, label: titles.get(choice.label) === 1 ? choice.label : `${choice.label} (${choice.id})`,
    }));
  }
}

function ordered(paths: Iterable<string>): string[] {
  return [...paths].sort((left, right) => {
    const a = left.toLowerCase().split(/(\d+)/);
    const b = right.toLowerCase().split(/(\d+)/);
    for (let index = 0; index < Math.min(a.length, b.length); index++) {
      if (index % 2) {
        const first = BigInt(a[index]);
        const second = BigInt(b[index]);
        if (first !== second) return first < second ? -1 : 1;
      } else if (a[index] !== b[index]) {
        return a[index] < b[index] ? -1 : 1;
      }
    }
    return a.length - b.length;
  });
}

function wanted(path: string) {
  const extension = extname(path).toLowerCase();
  return RASTER.has(extension) || SPECIAL.has(extension);
}

function safeMember(name: unknown): string {
  if (typeof name !== "string" || !name || /[\\:\0]/.test(name)) {
    throw new TransferError("The archive contains an invalid filename.");
  }
  if (name.replace(/\/$/, "").split("/").some((part) => !part || part === "." || part === "..")) {
    throw new TransferError("The archive contains an unsafe filename.");
  }
  return name;
}

interface ZipEntry { flags: number; crc: number; size: number; compressed: number; method: number; body: number; }

function zipDirectory(data: Buffer): { entries: Map<string, ZipEntry>; end: number } {
  // Inspect the central directory before allocating output buffers.
  let end = data.length - 22;
  const earliest = Math.max(0, end - 65_535);
  while (end >= earliest && (data.readUInt32LE(end) !== 0x06054b50 ||
         end + 22 + data.readUInt16LE(end + 20) !== data.length)) end--;
  if (end < earliest || data.readUInt32LE(end + 4) !== 0 ||
      data.readUInt16LE(end + 8) !== data.readUInt16LE(end + 10)) {
    throw new TransferError("Invalid ZIP central directory.");
  }
  const count = data.readUInt16LE(end + 10);
  let offset = data.readUInt32LE(end + 16);
  const directoryStart = offset;
  if (offset + data.readUInt32LE(end + 12) !== end) throw new TransferError("Invalid ZIP directory size.");
  const entries = new Map<string, ZipEntry>();
  for (let index = 0; index < count; index++) {
    if (offset + 46 > end || data.readUInt32LE(offset) !== 0x02014b50) {
      throw new TransferError("Invalid ZIP directory entry.");
    }
    const flags = data.readUInt16LE(offset + 8);
    const method = data.readUInt16LE(offset + 10);
    const crc = data.readUInt32LE(offset + 16);
    const compressed = data.readUInt32LE(offset + 20);
    const size = data.readUInt32LE(offset + 24);
    const length = data.readUInt16LE(offset + 28);
    const next = offset + 46 + length + data.readUInt16LE(offset + 30) + data.readUInt16LE(offset + 32);
    const local = data.readUInt32LE(offset + 42);
    if (next > end || local + 30 > directoryStart || data.readUInt32LE(local) !== 0x04034b50 ||
        data.readUInt16LE(offset + 34) !== 0 || data.readUInt16LE(local + 26) !== length) {
      throw new TransferError("Invalid ZIP local entry.");
    }
    const rawName = data.subarray(offset + 46, offset + 46 + length);
    const body = local + 30 + length + data.readUInt16LE(local + 28);
    if (!rawName.equals(data.subarray(local + 30, local + 30 + length)) || body + compressed > directoryStart ||
        data.readUInt16LE(local + 6) !== flags || data.readUInt16LE(local + 8) !== method) {
      throw new TransferError("Mismatched ZIP local entry.");
    }
    const name = safeMember(flags & 0x800 ? UTF8.decode(rawName) : rawName.toString("latin1"));
    if (entries.has(name)) throw new TransferError("The archive contains duplicate entries.");
    entries.set(name, { flags, crc, size, compressed, method, body });
    offset = next;
  }
  if (offset !== end) throw new TransferError("Invalid ZIP central directory size.");
  return { entries, end };
}

function extractZip(data: Buffer, options: {
  chatExport?: boolean; detectChat?: boolean; whatsapp?: boolean; maxExpandedBytes?: number;
} = {}) {
  const { entries, end } = zipDirectory(data);
  const isXcodePack = [...entries.keys()].some((name) => XCODE_PACK_MANIFEST.test(name));
  const names = [...entries.keys()].filter((name) => !name.endsWith("/")).map((name) => posix.basename(name));
  const whatsappBundle = names.length > 0 &&
    names.every((name) => extname(name).toLowerCase() === ".wastickers");
  const hasCreatorManifest = isXcodePack || names.some((name) => CREATOR_MANIFESTS.has(name));
  const hasChatTranscript = options.detectChat && (
    names.some((name) => CHAT_TRANSCRIPT.test(name)) ||
    (names.some((name) => /whatsapp.*\.txt$/i.test(name)) && names.some((name) => ANDROID_CHAT_MEDIA.test(name)))
  );
  const chatOnly = (options.chatExport || hasChatTranscript) && !options.whatsapp && !whatsappBundle && !hasCreatorManifest &&
    !entries.has("pack.json") && !(entries.has("title.txt") && entries.has("author.txt"));
  const selected = new Map<string, ZipEntry>();
  const maxEntries = hasCreatorManifest ? 4096 : MAX_STICKERS + 16;
  const maxBytes = options.maxExpandedBytes ?? MAX_PACK_BYTES;
  let expandedBytes = 0;
  for (const [name, entry] of entries) {
    if (name.endsWith("/") || (chatOnly && !CHAT_STICKER.test(posix.basename(name)))) continue;
    if (entry.flags & 1) throw new TransferError("Encrypted ZIP archives are unsupported.");
    if (entry.size > MAX_ASSET_BYTES || (entry.method === 0 && entry.compressed !== entry.size)) {
      throw new TransferError("The archive contains an invalid entry size or a file over 16 MiB.");
    }
    expandedBytes += entry.size;
    if (expandedBytes > maxBytes || selected.size >= maxEntries) {
      throw new TransferError("The archive is too large.");
    }
    selected.set(name, entry);
  }
  const result = new Map<string, Buffer>();
  for (const [name, { size, crc, body, compressed, method }] of selected) {
    const input = data.subarray(body, body + compressed);
    if (method !== 0 && method !== 8) throw new TransferError(`Unsupported ZIP compression method for ${name}.`);
    let bytes: Buffer;
    try {
      // Copy stored members so returning a sticker never retains the original upload.
      bytes = method === 0 ? Buffer.from(input) : inflateRawSync(input, { maxOutputLength: Math.max(1, size) });
    } catch {
      throw new TransferError(`Invalid ZIP entry contents for ${name}.`);
    }
    if (bytes.length !== size || crc32(bytes) !== crc) {
      throw new TransferError(`Invalid ZIP entry contents for ${name}.`);
    }
    result.set(name, bytes);
  }
  return { files: result, chatOnly, whatsappBundle, expandedBytes, comment: data.subarray(end + 22) };
}

function member(files: Map<string, Buffer>, path: unknown): Buffer {
  const name = safeMember(path);
  const file = files.get(name);
  if (!file) throw new TransferError(`The archive is missing ${name}.`);
  return file;
}

async function namedSticker(path: string, data: Buffer, options: {
  name?: string; description?: string; emojis?: readonly string[];
} = {}): Promise<Sticker> {
  const format = SPECIAL.get(posix.extname(path).toLowerCase()) ?? await rasterFormat(data);
  return createSticker({ name: options.name ?? posix.parse(path).name, description: options.description, emojis: options.emojis, data, format });
}

function manifestEntries(entries: unknown): unknown[] {
  if (!Array.isArray(entries) || entries.length < 1 || entries.length > MAX_STICKERS) {
    throw new TransferError("Invalid sticker manifest.");
  }
  return entries;
}

function manifestStickerCount(entries: unknown): number | undefined {
  return Array.isArray(entries) && entries.length >= 1 && entries.length <= MAX_STICKERS ? entries.length : undefined;
}

function archivePackSource(kind: "whatsapp-creator" | "xcode-catalog", entry: string): string {
  // Use the entry rather than the upload filename or its temporary path.
  return kind + ":" + createHash("sha256").update(entry).digest("hex");
}

function object(value: unknown): Record<string, unknown> {
  if (typeof value !== "object" || value === null || Array.isArray(value)) {
    throw new TransferError("Invalid sticker metadata.");
  }
  return value as Record<string, unknown>;
}

function xcodeFilename(value: unknown): string {
  const name = safeMember(value);
  if (name.includes("/")) throw new TransferError("Invalid Xcode sticker filename.");
  return name;
}

async function xcodeSequence(
  files: Map<string, Buffer>, directory: string, metadata: Record<string, unknown>, properties: Record<string, unknown>,
  name: string, description: string,
): Promise<Sticker> {
  const entries = manifestEntries(metadata.frames);
  if (entries.length > 240) throw new TransferError("An Xcode sticker sequence exceeds 240 frames.");
  const duration = properties.duration;
  const timing = properties["duration-type"];
  if (typeof duration !== "number" || !Number.isFinite(duration) || duration <= 0 ||
      (timing !== "fixed" && timing !== "fps")) {
    throw new TransferError("Invalid Xcode sticker sequence duration.");
  }
  const delay = Math.max(1, Math.round(1000 * (timing === "fixed" ? duration / entries.length : 1 / duration)));
  if (!Number.isSafeInteger(delay) || delay * entries.length > 65_535_000) {
    throw new TransferError("Xcode sticker sequence duration is too long to encode.");
  }
  const repetitions = properties.repetitions ?? properties.repetions ?? 0;
  if (typeof repetitions !== "number" || !Number.isInteger(repetitions) || repetitions < 0 || repetitions >= 0xffffffff) {
    throw new TransferError("Invalid Xcode sticker sequence repetition count.");
  }
  let width = 0;
  let height = 0;
  const frames: RenderedFrame[] = [];
  for (const entry of entries) {
    const file = xcodeFilename(object(entry).filename);
    const data = member(files, posix.join(directory, file));
    const info = await imageInfo(data);
    if (info.animated) throw new TransferError("Each Xcode sticker sequence frame must be a still image.");
    width = Math.max(width, info.width);
    height = Math.max(height, info.height);
    if (width * height * entries.length > 68_000_000) {
      throw new TransferError("Xcode sticker sequence images are too large.");
    }
    const frame = await renderFrames(createSticker({ name, data, format: info.format }), { firstFrameOnly: true });
    frames.push(frame.frames[0]);
  }
  const data = await encodeFrames(frames, entries.map(() => delay), "PNG", [width, height], {
    loop: repetitions ? repetitions + 1 : 0,
  });
  return createSticker({ name, description, data, format: await rasterFormat(data) });
}

async function xcodePack(files: Map<string, Buffer>, manifests: string[], selection: string): Promise<Pack> {
  const exact = selection && manifests.find((file) => selection === posix.dirname(file));
  const candidates = exact ? [exact] : selection
    ? manifests.filter((file) => selection === posix.basename(posix.dirname(file), ".stickerpack")) : manifests;
  if (!candidates.length) throw new TransferError("No Xcode sticker pack matches the selection.");
  if (candidates.length > 1) {
    throw new ArchiveSelectionRequired(
      "The ZIP contains more than one Xcode sticker pack. Select a pack in the web app or use #PACK_NAME in the CLI.",
      candidates.map((file) => {
        const id = posix.dirname(file);
        const label = posix.basename(id, ".stickerpack");
        let count: number | undefined;
        try {
          const manifest = object(JSON.parse(UTF8.decode(member(files, file))));
          count = manifestStickerCount(manifest.stickers);
        } catch { /* A damaged catalog should not block choosing a different pack. */ }
        return { id, label, ...(count !== undefined && { sticker_count: count }) };
      }),
    );
  }
  const folder = posix.dirname(candidates[0]);
  const manifest = object(JSON.parse(UTF8.decode(member(files, candidates[0]))));
  const stickers: Sticker[] = [];
  let total = 0;
  for (const entry of manifestEntries(manifest.stickers)) {
    const file = xcodeFilename(object(entry).filename);
    const type = posix.extname(file);
    if (type !== ".sticker" && type !== ".stickersequence") throw new TransferError("Unsupported Xcode sticker entry.");
    const directory = posix.join(folder, file);
    const metadata = object(JSON.parse(UTF8.decode(member(files, posix.join(directory, "Contents.json")))));
    const properties = object(metadata.properties);
    const name = posix.basename(file, type);
    const description = text(properties["accessibility-label"], "");
    let sticker: Sticker;
    if (type === ".stickersequence") {
      sticker = await xcodeSequence(files, directory, metadata, properties, name, description);
    } else {
      const path = posix.join(directory, xcodeFilename(properties.filename));
      const data = member(files, path);
      sticker = createSticker({ name, description, data, format: await rasterFormat(data) });
    }
    total += sticker.data.length;
    if (total > MAX_PACK_BYTES) throw new TransferError("The Xcode sticker pack exceeds 128 MiB.");
    stickers.push(sticker);
  }
  const source = manifests.length > 1 ? archivePackSource("xcode-catalog", folder) : undefined;
  return createPack({ title: posix.basename(folder, ".stickerpack"), source, stickers });
}

function text(value: unknown, fallback?: string): string {
  if (value === undefined && fallback !== undefined) return fallback;
  if (typeof value !== "string") throw new TransferError("Invalid sticker metadata text.");
  return value;
}

function emojiList(value: unknown, maximum = 32): string[] {
  if (value === undefined) return [];
  if (!Array.isArray(value) || value.length > maximum) throw new TransferError("Invalid sticker emoji list.");
  return value.map((emoji) => text(emoji));
}

async function portable(files: Map<string, Buffer>): Promise<Pack> {
  const metadata = object(JSON.parse(UTF8.decode(member(files, "pack.json"))));
  if (metadata.schema !== 1) throw new TransferError("Unsupported Sticker Fiesta pack schema.");
  const stickers = await mapOrdered(manifestEntries(metadata.stickers), 4, async (value) => {
    const entry = object(value);
    const path = safeMember(entry.file);
    const sticker = await namedSticker(path, member(files, path), {
      name: text(entry.name), emojis: emojiList(entry.emojis), description: text(entry.description, ""),
    });
    if (sticker.format !== entry.format) throw new TransferError("A sticker's format does not match the manifest.");
    return sticker;
  });
  const cover = metadata.cover ? member(files, metadata.cover) : null;
  if (cover) await rasterFormat(cover);
  return createPack({ title: text(metadata.title), publisher: text(metadata.publisher), source: text(metadata.source, ""), stickers, cover });
}

async function staticCover(cover: Buffer | null) {
  if (cover && await rasterFormat(cover) !== "png") throw new TransferError("The pack cover must be a static PNG.");
  return cover;
}

function whatsAppEmojis(comment: Buffer): ReadonlyMap<string, string[]> {
  if (comment.length > 16_384 || !comment.subarray(0, WHATSAPP_EMOJI_PREFIX.length).equals(WHATSAPP_EMOJI_PREFIX)) {
    return new Map();
  }
  try {
    const entries = Object.entries(object(JSON.parse(UTF8.decode(comment.subarray(WHATSAPP_EMOJI_PREFIX.length)))));
    if (entries.length > 30) return new Map();
    return new Map(entries.map(([name, value]) => {
      const emojis = emojiList(value, 3);
      if (!emojis.length) throw new TransferError("Invalid sticker emoji list.");
      return [name, emojis.map((emoji) => validateText(emoji, "sticker emoji", { maximum: 32 }))];
    }));
  } catch {
    // The ZIP comment is optional metadata. Unreadable tags must not hide the pack.
    return new Map();
  }
}

async function whatsAppArchive(files: Map<string, Buffer>, comment: Buffer): Promise<Pack> {
  const names = ordered([...files.keys()].filter((name) => !name.includes("/") && extname(name).toLowerCase() === ".webp"));
  const cover = await staticCover(files.get("cover.png") ?? null);
  return createPack({
    title: UTF8.decode(member(files, "title.txt")).trim(),
    publisher: UTF8.decode(member(files, "author.txt")).trim(),
    stickers: await stickersFrom(files, names, whatsAppEmojis(comment)), cover,
  });
}

async function whatsAppBundle(files: Map<string, Buffer>): Promise<Pack> {
  if (files.size > Math.floor(MAX_STICKERS / 3)) {
    throw new TransferError("The archive contains too many WhatsApp parts.");
  }
  const parts: { title: string; pack: Pack }[] = [];
  let maxExpandedBytes = MAX_PACK_BYTES;
  for (const data of files.values()) {
    // Each part draws from the same uncompressed byte budget.
    const extracted = extractZip(data, { whatsapp: true, maxExpandedBytes });
    maxExpandedBytes -= extracted.expandedBytes;
    const pack = await whatsAppArchive(extracted.files, extracted.comment);
    const position = /^(.+) \(([1-9]\d*)\/([1-9]\d*)\)$/.exec(pack.title);
    if (files.size === 1 && !position) return pack;
    const number = Number(position?.[2]);
    if (!position || Number(position[3]) !== files.size || number > files.size || parts[number - 1]) {
      throw new TransferError("Use a complete set of numbered WhatsApp parts with each part included once.");
    }
    if (pack.stickers.length < 3 || pack.stickers.length > 30) {
      throw new TransferError("Each numbered WhatsApp part must contain between 3 and 30 stickers.");
    }
    parts[number - 1] = { title: position[1], pack };
  }
  const { title, pack: first } = parts[0];
  const titleLimit = 128;
  const titleCharacters = Array.from(title);
  const titleAtLimit = Array.from(first.title).length === titleLimit;
  const inconsistent = parts.some(({ title: name, pack }, index) => {
    // Exports reserve room for the part number, which can gain digits later in the bundle.
    const suffix = ` (${index + 1}/${parts.length})`;
    const sameTitle = name === title || (titleAtLimit &&
      name === titleCharacters.slice(0, titleLimit - suffix.length).join(""));
    const sameCover = pack.cover === first.cover || (pack.cover && first.cover && pack.cover.equals(first.cover));
    return !sameTitle || pack.publisher !== first.publisher || !sameCover;
  });
  if (inconsistent) {
    throw new TransferError("The numbered parts must belong to the same WhatsApp collection.");
  }
  const stickers = parts.flatMap(({ pack }) => pack.stickers)
    .map((sticker, index) => ({ ...sticker, name: `Sticker ${index + 1}` }));
  return createPack({ title, publisher: first.publisher, cover: first.cover, stickers });
}

async function creator(files: Map<string, Buffer>, name: string, selection: string): Promise<Pack> {
  const metadata = object(JSON.parse(UTF8.decode(member(files, name))));
  if (!Array.isArray(metadata.sticker_packs)) throw new TransferError("Invalid creator manifest.");
  const packs = metadata.sticker_packs.map(object).filter((pack) => !selection || pack.identifier === selection);
  if (!selection && packs.length > 1) {
    const choices = packs.map((pack) => {
      const count = manifestStickerCount(pack.stickers);
      return { id: text(pack.identifier), label: text(pack.name), ...(count !== undefined && { sticker_count: count }) };
    });
    if (choices.some(({ id }) => !id) || new Set(choices.map(({ id }) => id)).size !== choices.length) {
      throw new TransferError("Creator packs must have distinct, nonempty IDs.");
    }
    throw new ArchiveSelectionRequired("Select one creator pack in the web app or use ZIP_PATH#PACK_ID in the CLI.", choices);
  }
  if (packs.length !== 1) throw new TransferError("Select exactly one creator pack with ZIP_PATH#PACK_ID.");
  const [pack] = packs;
  const directory = posix.dirname(name);
  const identifier = typeof pack.identifier === "string" ? pack.identifier : "";
  const packDirectory = identifier && !/[/\\:\x00]/.test(identifier) && identifier !== "." && identifier !== ".."
    ? posix.join(directory, identifier) : "";
  const asset = (filename: unknown) => {
    const path = safeMember(filename);
    const shared = posix.join(directory, path);
    const scoped = packDirectory && posix.join(packDirectory, path);
    if (!scoped || !files.has(scoped)) return shared;
    if (files.has(shared)) throw new TransferError(`More than one ZIP entry matches the creator asset ${path}.`);
    return scoped;
  };
  const stickers = await mapOrdered(manifestEntries(pack.stickers), 4, (value) => {
    const entry = object(value);
    const path = asset(entry.image_file);
    return namedSticker(path, member(files, path), {
      emojis: emojiList(entry.emojis), description: text(entry.accessibility_text, ""),
    });
  });
  const cover = await staticCover(pack.tray_image_file ? member(files, asset(pack.tray_image_file)) : null);
  const source = metadata.sticker_packs.length > 1 ? archivePackSource("whatsapp-creator", identifier) : undefined;
  return createPack({ title: text(pack.name), publisher: text(pack.publisher, ""), source, stickers, cover });
}

async function stickersFrom(files: Map<string, Buffer>, names: string[], emojis?: ReadonlyMap<string, string[]>) {
  if (names.length > MAX_STICKERS) throw new TransferError("The archive contains too many stickers.");
  return mapOrdered(names, 4, (name) => namedSticker(name, member(files, name), { emojis: emojis?.get(name) }));
}

function expandHome(path: string) {
  return path === "~" || path.startsWith("~/") ? join(homedir(), path.slice(1)) : path;
}

async function readLimited(path: string, max: number, message: string) {
  const handle = await open(path, "r");
  try {
    const info = await handle.stat();
    if (!info.isFile() || info.size > max) throw new TransferError(message);
    const data = Buffer.allocUnsafe(info.size);
    let offset = 0;
    while (offset < data.length) {
      const { bytesRead } = await handle.read(data, offset, data.length - offset);
      if (!bytesRead) break;
      offset += bytesRead;
    }
    const extra = await handle.read(Buffer.alloc(1), 0, 1);
    // FileHandle.read with an explicit buffer reads from the current position.
    if (extra.bytesRead) throw new TransferError(message);
    return data.subarray(0, offset);
  } finally {
    await handle.close();
  }
}

function readAsset(path: string) {
  return readLimited(path, MAX_ASSET_BYTES, "A sticker exceeds 16 MiB.");
}

async function readMobile(path: string): Promise<Pack> {
  const raw = await readLimited(path, MAX_PACK_BYTES, "The mobile pack exceeds 128 MiB.");
  const pack = object(JSON.parse(UTF8.decode(raw)));
  const id = text(pack.id);
  if (pack.schema !== 1 || !/^[a-f0-9]{64}$/.test(id) || typeof pack.animated !== "boolean") {
    throw new TransferError("Invalid Sticker Fiesta mobile pack schema.");
  }
  function decode(value: unknown, max: number): Buffer {
    const encoded = text(value);
    if (encoded.length > 4 * Math.ceil(max / 3)) throw new TransferError("A mobile sticker or cover is too large.");
    if (!/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/.test(encoded)) {
      throw new TransferError("The mobile pack contains invalid base64.");
    }
    const data = Buffer.from(encoded, "base64");
    if (!data.length || data.length > max) throw new TransferError("A mobile sticker or cover is empty or too large.");
    return data;
  }
  const cover = decode(pack.cover, 50_000);
  const coverInfo = await imageInfo(cover);
  if (coverInfo.format !== "png" || coverInfo.width !== 96 || coverInfo.height !== 96) {
    throw new TransferError("The mobile pack cover must be a 96×96 static PNG.");
  }
  const stickers = await mapOrdered(manifestEntries(pack.stickers), 4, async (value, index) => {
    const entry = object(value);
    const data = decode(entry.data, pack.animated ? 500_000 : 100_000);
    const info = await imageInfo(data);
    if (info.format !== "webp" || info.width !== 512 || info.height !== 512) {
      throw new TransferError("Mobile pack stickers must be 512×512 WebP files.");
    }
    if (info.animated !== pack.animated) throw new TransferError("A mobile sticker does not match the pack's animation flag.");
    validateMobileWebp(data, pack.animated);
    return createSticker({ name: `Sticker ${index + 1}`, format: "webp", data, emojis: emojiList(entry.emojis, 3) });
  });
  return createPack({ title: text(pack.title), publisher: text(pack.publisher, ""), stickers, source: `mobile:${id}`, cover });
}

export async function readArchive(reference: string, options: { chatExport?: boolean; selection?: string } = {}): Promise<Pack> {
  let path = expandHome(reference);
  let selection = options.selection ?? "";
  try {
    const index = reference.lastIndexOf("#");
    const info = await stat(path).catch((error: NodeJS.ErrnoException) => {
      if (options.selection !== undefined || index < 0 || error.code !== "ENOENT") throw error;
      selection = reference.slice(index + 1);
      path = expandHome(reference.slice(0, index));
      return stat(path);
    });
    if (selection && (info.isDirectory() || wanted(path) || extname(path).toLowerCase() === ".stickerfiesta")) {
      throw new TransferError("The selected pack is not in this archive.");
    }
    if (info.isDirectory()) {
      const names = ordered((await readdir(path)).filter(wanted));
      const stickers: Sticker[] = [];
      let total = 0;
      for (const name of names) {
        const file = join(path, name);
        if (!(await stat(file)).isFile()) continue;
        const data = await readAsset(file);
        total += data.length;
        if (total > MAX_PACK_BYTES || stickers.length >= MAX_STICKERS) throw new TransferError("The sticker folder is too large.");
        stickers.push(await namedSticker(name, data));
      }
      return createPack({ title: basename(await realpath(path)), stickers });
    }
    const extension = extname(path);
    const stem = basename(path, extension);
    if (wanted(path)) return createPack({ title: stem, stickers: [await namedSticker(basename(path), await readAsset(path))] });
    if (extension.toLowerCase() === ".stickerfiesta") return await readMobile(path);
    const whatsapp = extension.toLowerCase() === ".wastickers";
    const data = await readLimited(path, options.chatExport ? 0x7fffffff : MAX_PACK_BYTES, "The ZIP file exceeds the archive size limit.");
    const { files, chatOnly, whatsappBundle, comment } = extractZip(data, { ...options, whatsapp, detectChat: true });
    if (!selection) {
      if (files.has("pack.json")) return await portable(files);
      if (whatsappBundle) return await whatsAppBundle(files);
    }
    const manifests = [...files.keys()].filter((name) => CREATOR_MANIFESTS.has(posix.basename(name)));
    if (manifests.length > 1) throw new TransferError("The archive contains more than one creator manifest.");
    if (manifests.length) return await creator(files, manifests[0], selection);
    if (!selection && (whatsapp || (files.has("title.txt") && files.has("author.txt")))) {
      return await whatsAppArchive(files, comment);
    }
    const xcodeManifests = [...files.keys()].filter((name) => XCODE_PACK_MANIFEST.test(name));
    if (xcodeManifests.length) return await xcodePack(files, xcodeManifests, selection);
    if (selection) throw new TransferError("The selected pack is not in this archive.");
    const names = ordered([...files.keys()].filter(wanted));
    if (!names.length && chatOnly) throw new TransferError("The chat export contains no recognizable WhatsApp sticker attachments.");
    return createPack({ title: stem, stickers: await stickersFrom(files, names) });
  } catch (error) {
    if (error instanceof TransferError) throw error;
    throw new TransferError("Could not read the selected sticker file, folder, or archive.");
  }
}

export async function readLineArchive(reference: string, options: { selection?: string } = {}): Promise<Pack> {
  if (options.selection) return readArchive(reference, options);
  const path = expandHome(reference);
  if (extname(path).toLowerCase() !== ".zip" || !(await stat(path).catch(() => null))?.isFile()) return readArchive(reference);
  try {
    const data = await readLimited(path, MAX_PACK_BYTES, "The ZIP file exceeds 128 MiB.");
    const { files } = extractZip(data);
    if (files.has("main.png") && files.has("tab.png") && !files.has("pack.json")) {
      const names = ordered([...files.keys()].filter((name) => /^[0-9]{2}\.png$/.test(name)));
      if (!names.length) throw new TransferError("The LINE ZIP does not contain numbered sticker artwork.");
      const cover = member(files, "main.png");
      await rasterFormat(cover);
      return createPack({ title: basename(path, extname(path)), stickers: await stickersFrom(files, names), cover });
    }
  } catch (error) {
    if (error instanceof TransferError) throw error;
    throw new TransferError("Could not read the LINE creator ZIP.");
  }
  return readArchive(reference);
}

export function manifestData(pack: Pack, files: readonly [string, string][], cover?: string | null): string {
  if (pack.stickers.length !== files.length) throw new TransferError("Sticker files do not match the pack manifest.");
  return JSON.stringify({
    schema: 1, title: pack.title, publisher: pack.publisher, source: pack.source,
    stickers: pack.stickers.map((sticker, index) => ({
      file: files[index][0], name: sticker.name, format: files[index][1], emojis: sticker.emojis, description: sticker.description,
    })),
    ...(cover ? { cover } : {}),
  }, null, 2) + "\n";
}

export function createZip(files: Zippable, comment = ""): Uint8Array {
  const zip = zipSync(files, { mtime: ZIP_EPOCH });
  if (!comment) return zip;
  const metadata = Buffer.from(comment);
  const result = Buffer.allocUnsafe(zip.length + metadata.length);
  result.set(zip);
  result.writeUInt16LE(metadata.length, zip.length - 2);
  result.set(metadata, zip.length);
  return result;
}

export function streamZipSize(files: ReadonlyMap<string, number>): number {
  let total = 22; // End of central directory.
  for (const [name, size] of files) {
    // ZipPassThrough writes a local header, data descriptor and central header.
    // The UTF-8 filename appears in both headers.
    total += size + 30 + 16 + 46 + 2 * Buffer.byteLength(name, "utf8");
  }
  return total;
}

export async function* streamZipFiles(files: ReadonlyMap<string, string | FileHandle>): AsyncGenerator<Uint8Array> {
  const pending: Uint8Array[] = [];
  const zip = new Zip((error, chunk) => {
    if (error) throw error;
    if (chunk.length) pending.push(chunk);
  });
  try {
    for (const [name, source] of files) {
      // Sticker exports are already compressed. Feed one part at a time so ZIP
      // output can be drained after each input chunk.
      const entry = new ZipPassThrough(name);
      entry.mtime = ZIP_EPOCH;
      zip.add(entry);
      const read = typeof source === "string" ? createReadStream(source) : source.createReadStream({ autoClose: false });
      for await (const chunk of read) {
        entry.push(chunk as Buffer);
        yield* pending.splice(0);
      }
      entry.push(new Uint8Array(0), true);
      yield* pending.splice(0);
    }
    zip.end();
    yield* pending.splice(0);
  } finally {
    zip.terminate();
  }
}

export async function writePortableZip(pack: Pack, directory: string): Promise<void> {
  const output: Record<string, Uint8Array> = {};
  const files: [string, string][] = pack.stickers.map((sticker, index) => {
    const file = `stickers/${String(index + 1).padStart(3, "0")}.${sticker.format}`;
    output[file] = sticker.data;
    return [file, sticker.format];
  });
  const cover = pack.cover ? `cover.${await rasterFormat(pack.cover)}` : null;
  if (cover && pack.cover) output[cover] = pack.cover;
  output["pack.json"] = Buffer.from(manifestData(pack, files, cover));
  await writeFile(join(directory, "pack.zip"), createZip(output));
}
