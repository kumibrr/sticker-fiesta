import { execFile } from "node:child_process";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createRequire } from "node:module";
import { crc32, gunzipSync } from "node:zlib";
import { unzipSync } from "fflate";
import { createCanvas } from "@napi-rs/canvas";
import sharp from "sharp";
import { TransferError } from "./model.ts";
import type { Sticker } from "./model.ts";

export interface RenderedFrame { width: number; height: number; rgba: Buffer; }
export interface RenderedAnimation { frames: RenderedFrame[]; durations: number[]; }

type RasterFormat = "png" | "apng" | "jpeg" | "webp" | "gif";
type Size = [number, number];

const PNG_SIGNATURE = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]);
const MAX_PIXELS = 68_000_000;
const MAX_DRAWING_BYTES = 2 * 1024 * 1024;
const TRANSPARENT = { r: 0, g: 0, b: 0, alpha: 0 };

function* pngChunks(data: Buffer) {
  for (let offset = 8; offset + 12 <= data.length;) {
    const size = data.readUInt32BE(offset);
    const end = offset + 12 + size;
    if (end > data.length) throw new TransferError("Truncated PNG chunk.");
    const kind = data.toString("ascii", offset + 4, offset + 8);
    yield { kind, payload: data.subarray(offset + 8, end - 4) };
    if (kind === "IEND") return;
    offset = end;
  }
  throw new TransferError("Missing PNG end chunk.");
}

export async function imageInfo(data: Buffer): Promise<{
  format: RasterFormat; width: number; height: number; animated: boolean; pages: number;
}> {
  try {
    const meta = await sharp(data, { limitInputPixels: MAX_PIXELS }).metadata();
    let format: string = meta.format;
    let pages = meta.pages ?? 1;
    if (format === "png") {
      for (const { kind, payload } of pngChunks(data)) {
        if (kind === "IDAT") break;
        if (kind === "acTL") {
          if (payload.length !== 8 || !payload.readUInt32BE(0)) {
            throw new TransferError("Invalid APNG animation control.");
          }
          format = "apng";
          pages = payload.readUInt32BE(0);
          break;
        }
      }
    }
    if (format !== "png" && format !== "apng" && format !== "jpeg" && format !== "webp" && format !== "gif") {
      throw new TransferError("Unsupported raster image format.");
    }
    return { format, width: meta.width, height: meta.pageHeight ?? meta.height, animated: pages > 1, pages };
  } catch (error) {
    if (error instanceof TransferError) throw error;
    throw new TransferError("Invalid raster sticker image.");
  }
}

export async function rasterFormat(data: Buffer): Promise<RasterFormat> {
  return (await imageInfo(data)).format;
}

function ffmpeg(input: Buffer | null, args: string[], maxBuffer: number): Promise<Buffer> {
  return new Promise((resolve, reject) => {
    const child = execFile("ffmpeg", ["-nostdin", "-hide_banner", "-loglevel", "error", "-filter_threads", "1", ...args], {
      encoding: "buffer", maxBuffer, timeout: 60_000,
    }, (error, stdout, stderr) => {
      if (error) reject(new TransferError(`FFmpeg failed: ${stderr.toString().trim() || error.message}`));
      else resolve(stdout);
    });
    child.stdin?.on("error", () => { /* The child exit reports decoding failures. */ });
    child.stdin?.end(input ?? undefined);
  });
}

function unpackFrames(data: Buffer, width: number, height: number): RenderedFrame[] {
  const bytes = width * height * 4;
  if (!bytes || !data.length || data.length % bytes !== 0) {
    throw new TransferError("The sticker has invalid frame data.");
  }
  return Array.from({ length: data.length / bytes }, (_, index) => ({
    width, height, rgba: data.subarray(index * bytes, (index + 1) * bytes),
  }));
}

async function renderWebm(data: Buffer, rejectLong: boolean): Promise<RenderedAnimation> {
  const limit = rejectLong ? 201 : 200;
  const raw = await ffmpeg(data, [
    "-threads", "1", "-f", "matroska", "-protocol_whitelist", "pipe", "-c:v", "libvpx-vp9",
    "-i", "pipe:0", "-map", "0:v:0", "-an", "-frames:v", String(limit),
    "-vf", "fps=20,scale=512:512:force_original_aspect_ratio=decrease:flags=lanczos,format=rgba,pad=512:512:(ow-iw)/2:(oh-ih)/2:color=black@0",
    "-threads", "1", "-pix_fmt", "rgba", "-f", "rawvideo", "pipe:1",
  ], 512 * 512 * 4 * limit);
  const frames = unpackFrames(raw, 512, 512);
  if (frames.length > 200) throw new TransferError("The video exceeds the renderer's 10-second limit.");
  return { frames, durations: frames.map(() => 50) };
}

interface CanvasAnimation {
  isLoaded: boolean;
  goToAndStop(frame: number, frames: boolean): void;
  destroy(): void;
}

const require = createRequire(import.meta.url);
let lottie: { loadAnimation(options: object): CanvasAnimation } | undefined;

function lottiePlayer() {
  if (!lottie) {
    const globals = globalThis as typeof globalThis & Record<string, unknown>;
    const requestAnimationFrame = () => 0;
    globals.window ??= { location: { origin: "", pathname: "/" }, requestAnimationFrame };
    globals.document ??= {
      readyState: "complete",
      createElement: (tag: string) => tag === "canvas" ? createCanvas(1, 1) : {},
      getElementsByClassName: () => [],
      getElementsByTagName: () => [],
    };
    globals.requestAnimationFrame ??= requestAnimationFrame;
    lottie = require("lottie-web/build/player/lottie_canvas.js") as NonNullable<typeof lottie>;
  }
  return lottie;
}

function renderLottie(data: Buffer, rejectLong: boolean): RenderedAnimation {
  if (data.length > MAX_DRAWING_BYTES) throw new TransferError("The Lottie drawing exceeds 2 MiB.");
  const spec = JSON.parse(data.toString("utf8"));
  const { w, h, fr, ip, op, assets = [] } = spec;
  if (![w, h].every((n) => Number.isInteger(n) && n >= 1 && n <= 512)) {
    throw new TransferError("The Lottie drawing has invalid dimensions.");
  }
  if (!Array.isArray(assets) || assets.some((asset) => asset && Object.hasOwn(asset, "p"))) {
    throw new TransferError("The Lottie drawing contains a raster image reference.");
  }
  if (spec.segments?.length) throw new TransferError("The Lottie drawing contains external animation segments.");
  const count = Math.floor(op - ip);
  if (![fr, ip, op].every(Number.isFinite) || fr < 1 || fr > 120 || count < 1) {
    throw new TransferError("The Lottie drawing has invalid timing.");
  }
  if (rejectLong && count / fr > 10) throw new TransferError("The animation exceeds the renderer's 10-second limit.");

  const canvas = createCanvas(512, 512);
  const context = canvas.getContext("2d");
  const animation = lottiePlayer().loadAnimation({
    renderer: "canvas", loop: false, autoplay: false, animationData: spec,
    rendererSettings: { context, runExpressions: false },
  });
  try {
    if (!animation.isLoaded) throw new TransferError("The Lottie drawing could not be loaded.");
    const frames = Array.from({ length: Math.ceil(Math.min(10, count / fr) * 20) }, (_, index) => {
      animation.goToAndStop(Math.min(count - 1, Math.round(index * fr / 20)), true);
      const rgba = Buffer.from(context.getImageData(0, 0, 512, 512).data);
      return { width: 512, height: 512, rgba };
    });
    return { frames, durations: frames.map(() => 50) };
  } finally {
    animation.destroy();
  }
}

async function renderRaster(data: Buffer): Promise<RenderedAnimation> {
  const { format, width, height, pages } = await imageInfo(data);
  if (pages > 240 || width * height * pages > MAX_PIXELS) {
    throw new TransferError("The sticker has too many animation pixels.");
  }
  if (format === "apng") {
    const durations: number[] = [];
    for (const { kind, payload } of pngChunks(data)) {
      if (kind === "fcTL") {
        const numerator = payload.readUInt16BE(20);
        const denominator = payload.readUInt16BE(22) || 100;
        durations.push(Math.max(1, Math.round(numerator * 1000 / denominator) || 100));
      }
    }
    if (durations.length !== pages) throw new TransferError("Invalid APNG frame count.");
    // FFmpeg's APNG demuxer seeks back to the animation control and first frame.
    const directory = await mkdtemp(join(tmpdir(), "sticker-fiesta-apng-"));
    try {
      const path = join(directory, "input.png");
      await writeFile(path, data);
      const raw = await ffmpeg(null, [
        "-threads", "1", "-protocol_whitelist", "file", "-f", "apng", "-i", path,
        "-map", "0:v:0", "-fps_mode", "passthrough", "-frames:v", String(pages),
        "-threads", "1", "-pix_fmt", "rgba", "-f", "rawvideo", "pipe:1",
      ], width * height * 4 * pages);
      const frames = unpackFrames(raw, width, height);
      if (frames.length !== pages) throw new TransferError("Invalid APNG frame count.");
      return { frames, durations };
    } finally {
      await rm(directory, { recursive: true, force: true });
    }
  }
  const input = sharp(data, { animated: true, limitInputPixels: MAX_PIXELS });
  const { delay } = await input.metadata();
  const raw = await input.toColourspace("srgb").ensureAlpha().raw().toBuffer();
  const frames = unpackFrames(raw, width, height);
  return { frames, durations: frames.map((_, index) => Math.max(1, delay?.[index] || 100)) };
}

export async function renderFrames(sticker: Sticker, options: { rejectLong?: boolean } = {}): Promise<RenderedAnimation> {
  const rejectLong = options.rejectLong ?? true;
  try {
    if (sticker.format === "webm") return await renderWebm(sticker.data, rejectLong);
    if (sticker.format === "tgs") return renderLottie(gunzipSync(sticker.data, { maxOutputLength: MAX_DRAWING_BYTES }), rejectLong);
    if (sticker.format === "lottie") return renderLottie(sticker.data, rejectLong);
    if (sticker.format === "was") {
      let found = false;
      const name = "animation/animation.json";
      const files = unzipSync(sticker.data, {
        filter(entry) {
          if (entry.name !== name) return false;
          if (found || entry.originalSize > MAX_DRAWING_BYTES || (entry.compression === 0 && entry.size !== entry.originalSize)) {
            throw new TransferError("Invalid WAS Lottie drawing entry.");
          }
          found = true;
          return true;
        },
      });
      if (!Object.hasOwn(files, name)) throw new TransferError("The WAS sticker is missing its Lottie drawing.");
      return renderLottie(Buffer.from(files[name]), rejectLong);
    }
    return await renderRaster(sticker.data);
  } catch (error) {
    throw new TransferError(`Could not render ${sticker.name}: ${error instanceof Error ? error.message : String(error)}`);
  }
}

function fitted(frame: RenderedFrame, [width, height]: Size): Promise<Buffer> {
  if (frame.width === width && frame.height === height) return Promise.resolve(frame.rgba);
  return sharp(frame.rgba, { raw: { width: frame.width, height: frame.height, channels: 4 } })
    .resize(width, height, { fit: "contain", background: TRANSPARENT }).raw().toBuffer();
}

function pngChunk(kind: string, payload: Buffer) {
  const chunk = Buffer.allocUnsafe(12 + payload.length);
  chunk.writeUInt32BE(payload.length);
  chunk.write(kind, 4, "ascii");
  payload.copy(chunk, 8);
  chunk.writeUInt32BE(crc32(chunk.subarray(4, -4)), chunk.length - 4);
  return chunk;
}

function staticPng(data: Buffer, [width, height]: Size) {
  return sharp(data, { raw: { width, height, channels: 4 } }).png({ compressionLevel: 9, adaptiveFiltering: true }).toBuffer();
}

async function encodeApng(frames: Buffer[], durations: number[], size: Size, loop: number) {
  const distinct: Buffer[] = [];
  const timing: number[] = [];
  for (const [index, frame] of frames.entries()) {
    if (distinct.at(-1)?.equals(frame)) timing[timing.length - 1] += durations[index];
    else {
      distinct.push(frame);
      timing.push(durations[index]);
    }
  }
  if (distinct.length === 1) return staticPng(distinct[0], size);
  const control = Buffer.alloc(8);
  control.writeUInt32BE(distinct.length);
  control.writeUInt32BE(loop, 4);
  const result = [PNG_SIGNATURE];
  let sequence = 0;
  for (const [index, frame] of distinct.entries()) {
    const png = await staticPng(frame, size);
    const header = Buffer.alloc(26);
    header.writeUInt32BE(sequence++);
    header.writeUInt32BE(size[0], 4);
    header.writeUInt32BE(size[1], 8);
    const unit = timing[index] > 65_535 ? 1000 : 1;
    header.writeUInt16BE(Math.min(65_535, Math.round(timing[index] / unit)), 20);
    header.writeUInt16BE(1000 / unit, 22);
    let started = false;
    for (const { kind, payload } of pngChunks(png)) {
      if (kind === "IHDR" && index === 0) result.push(pngChunk(kind, payload), pngChunk("acTL", control));
      if (kind === "IDAT") {
        if (!started) {
          result.push(pngChunk("fcTL", header));
          started = true;
        }
        if (index === 0) result.push(pngChunk("IDAT", payload));
        else {
          const number = Buffer.alloc(4);
          number.writeUInt32BE(sequence++);
          result.push(pngChunk("fdAT", Buffer.concat([number, payload])));
        }
      }
    }
  }
  return Buffer.concat([...result, pngChunk("IEND", Buffer.alloc(0))]);
}

async function encodeFitted(
  frames: Buffer[], durations: number[], format: "PNG" | "GIF" | "WEBP",
  size: Size, { loop = 0, quality }: { loop?: number; quality?: number },
): Promise<Buffer> {
  if (format === "PNG") {
    return frames.length === 1 ? staticPng(frames[0], size) : encodeApng(frames, durations, size, loop);
  }
  const [width, height] = size;
  const input = sharp(Buffer.concat(frames), { raw: { width, height: height * frames.length, pageHeight: height, channels: 4 } });
  const timing = frames.length > 1 ? { loop, delay: durations } : {};
  return format === "GIF" ? input.gif(timing).toBuffer() : input.webp({ ...timing, quality }).toBuffer();
}

function checkTiming(frames: RenderedFrame[], durations: number[]) {
  if (!frames.length || frames.length !== durations.length || durations.some((d) => !Number.isFinite(d) || d <= 0)) {
    throw new TransferError("Invalid sticker frame timing.");
  }
}

export async function encodeFrames(
  frames: RenderedFrame[], durations: number[], format: "PNG" | "GIF" | "WEBP",
  size: Size, options: { loop?: number; quality?: number } = {},
): Promise<Buffer> {
  checkTiming(frames, durations);
  const resized: Buffer[] = [];
  for (const frame of frames) resized.push(await fitted(frame, size));
  return encodeFitted(resized, durations.map((duration) => Math.max(1, Math.round(duration))), format, size, options);
}

export async function encodeStaticPng(data: Buffer, size: Size, maxBytes?: number): Promise<Buffer> {
  const info = await imageInfo(data);
  const rgba = await sharp(data).toColourspace("srgb").ensureAlpha().raw().toBuffer();
  const result = await encodeFrames([{ width: info.width, height: info.height, rgba }], [100], "PNG", size);
  if (maxBytes !== undefined && result.length >= maxBytes) {
    throw new TransferError(`The PNG does not fit the receiver's ${Math.floor(maxBytes / 1000)} KB limit.`);
  }
  return result;
}

function riffChunk(kind: string, payload: Buffer): Buffer {
  const chunk = Buffer.alloc(8 + payload.length + payload.length % 2);
  chunk.write(kind, 0, "ascii");
  chunk.writeUInt32LE(payload.length, 4);
  payload.copy(chunk, 8);
  return chunk;
}

export async function promoteStillWebp(data: Buffer): Promise<Buffer> {
  const meta = await sharp(data).metadata();
  if (meta.format !== "webp" || (meta.pages ?? 1) > 1 || data.toString("ascii", 0, 4) !== "RIFF") {
    throw new TransferError("Expected a static WebP.");
  }
  const chunks: Buffer[] = [];
  let profile = Buffer.alloc(0);
  const end = data.readUInt32LE(4) + 8;
  for (let offset = 12; offset + 8 <= end;) {
    const kind = data.toString("ascii", offset, offset + 4);
    const size = data.readUInt32LE(offset + 4);
    const next = offset + 8 + size + size % 2;
    if (next > Math.min(end, data.length)) throw new TransferError("The static WebP has a truncated chunk.");
    if (["ALPH", "VP8 ", "VP8L"].includes(kind)) chunks.push(data.subarray(offset, next));
    if (kind === "ICCP") profile = Buffer.from(data.subarray(offset, next));
    offset = next;
  }
  if (!chunks.some((chunk) => ["VP8 ", "VP8L"].includes(chunk.toString("ascii", 0, 4)))) {
    throw new TransferError("The static WebP has no image payload.");
  }
  const extended = Buffer.alloc(10);
  extended[0] = 0x02 | (meta.hasAlpha ? 0x10 : 0) | (profile.length ? 0x20 : 0);
  extended.writeUIntLE(meta.width - 1, 4, 3);
  extended.writeUIntLE(meta.height - 1, 7, 3);
  const header = Buffer.alloc(16);
  extended.copy(header, 6, 4);
  header.writeUIntLE(100, 12, 3);
  header[15] = 0x02;
  const frame = riffChunk("ANMF", Buffer.concat([header, ...chunks]));
  return riffChunk("RIFF", Buffer.concat([
    Buffer.from("WEBP"), riffChunk("VP8X", extended), profile, riffChunk("ANIM", Buffer.alloc(6)), frame, frame,
  ]));
}

async function staticWebp(frame: RenderedFrame, size: Size, name: string) {
  const rgba = await fitted(frame, size);
  for (const quality of [90, 75, 60, 45, 30, 15]) {
    const data = await encodeFitted([rgba], [100], "WEBP", size, { quality });
    if (data.length <= 100_000) return { data, animated: false };
  }
  throw new TransferError(`${name} does not fit WhatsApp's 100 KB limit.`);
}

export async function whatsappWebp(sticker: Sticker): Promise<{ data: Buffer; animated: boolean }> {
  const { frames, durations } = await renderFrames(sticker);
  const size: Size = [512, 512];
  const normalized = durations.map((duration) => Math.max(8, duration));
  if (frames.length > 1 && normalized.reduce((a, b) => a + b, 0) > 10_000) {
    throw new TransferError(`${sticker.name} exceeds WhatsApp's 10-second animation limit.`);
  }
  if (frames.length > 1 && sticker.format === "webp" && sticker.data.length <= 500_000 &&
      frames[0].width === 512 && frames[0].height === 512 &&
      durations.every((duration, index) => duration === normalized[index])) {
    return { data: sticker.data, animated: true };
  }
  if (frames.every((frame) => frame.rgba.equals(frames[0].rgba))) {
    return staticWebp(frames[0], size, sticker.name);
  }

  const resized: Buffer[] = [];
  for (const frame of frames) resized.push(await fitted(frame, size));
  for (const stride of [1, 2, 3, 5, 8, 12, 20, 32]) {
    const selected = resized.filter((_, index) => index % stride === 0);
    if (selected.length < 2) break;
    const timing = selected.map((_, index) => normalized.slice(index * stride, (index + 1) * stride).reduce((a, b) => a + b, 0));
    for (const quality of [82, 65, 48, 30, 14]) {
      const data = await encodeFitted(selected, timing, "WEBP", size, { quality });
      if (data.length > 500_000) continue;
      if ((await imageInfo(data)).animated) return { data, animated: true };
      if (stride === 1) return staticWebp(frames[0], size, sticker.name);
    }
  }
  throw new TransferError(`${sticker.name} does not fit WhatsApp's 500 KB limit.`);
}

export async function telegramVideo(sticker: Sticker, frames: RenderedFrame[], durations: number[]): Promise<Buffer> {
  checkTiming(frames, durations);
  if (durations.reduce((a, b) => a + b, 0) > 3000) {
    throw new TransferError(`${sticker.name} exceeds Telegram's 3-second video limit.`);
  }
  const samples: Buffer[] = [];
  let elapsed = 0;
  for (const [index, frame] of frames.entries()) {
    elapsed += durations[index];
    const end = Math.ceil(elapsed * 30 / 1000);
    if (end <= samples.length) continue;
    const rgba = await fitted(frame, [512, 512]);
    while (samples.length < end) samples.push(rgba);
  }
  const raw = Buffer.concat(samples);
  for (const quality of [27, 35, 43, 51, 58]) {
    const data = await ffmpeg(raw, [
      "-f", "rawvideo", "-pixel_format", "rgba", "-video_size", "512x512", "-framerate", "30", "-i", "pipe:0",
      "-an", "-c:v", "libvpx-vp9", "-pix_fmt", "yuva420p", "-crf", String(quality), "-b:v", "0",
      "-auto-alt-ref", "0", "-deadline", "good", "-cpu-used", "4", "-threads", "2", "-f", "webm", "pipe:1",
    ], 16 * 1024 * 1024);
    if (data.length <= 256_000) return data;
  }
  throw new TransferError(`${sticker.name} does not fit Telegram's 256 KB WebM limit.`);
}

export function splitPack<T>(stickers: readonly T[]): T[][] {
  if (!stickers.length) return [];
  if (stickers.length < 3) return [[...stickers, ...Array<T>(3 - stickers.length).fill(stickers[stickers.length - 1])]];
  const parts: T[][] = [];
  for (let index = 0; index < stickers.length; index += 30) parts.push(stickers.slice(index, index + 30));
  const last = parts[parts.length - 1];
  if (last.length < 3) last.unshift(...parts[parts.length - 2].splice(last.length - 3));
  return parts;
}

export async function packCover(stickerWebp: Buffer): Promise<Buffer> {
  const { frames } = await renderRaster(stickerWebp);
  const frame = frames.find(({ rgba }) => rgba.some((value, index) => index % 4 === 3 && value > 0)) ?? frames[0];
  return encodeFrames([frame], [100], "PNG", [96, 96]);
}

export function parseTelegramName(input: string): string {
  let value = input.trim();
  if (value.includes("/")) {
    // Parse the raw authority and path so URL normalization cannot accept dot segments or credentials.
    const url = /^(?:([a-z][a-z0-9+.-]*):\/\/)?([^/?#]+)([^?#]*)(?:\?([^#]*))?(?:#.*)?$/i.exec(value);
    const scheme = url?.[1]?.toLowerCase() ?? "https";
    const host = url?.[2] ?? "";
    value = "";
    if (scheme === "tg" && ["addstickers", "addemoji"].includes(host)) {
      value = new URLSearchParams(url?.[4]).getAll("set").find(Boolean) ?? "";
    } else if (["http", "https"].includes(scheme) && ["t.me", "telegram.me", "telegram.dog"].includes(host.toLowerCase())) {
      value = /^\/(?:addstickers|addemoji)\/([a-zA-Z0-9_]+)\/?$/.exec(url?.[3] ?? "")?.[1] ?? "";
    }
  }
  if (!/^[a-zA-Z][a-zA-Z0-9_]{0,63}$/.test(value) || /^(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$/i.test(value)) {
    throw new TransferError("Enter a Telegram t.me/addstickers link or the set's short name.");
  }
  return value;
}
