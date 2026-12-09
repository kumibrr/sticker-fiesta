import { execFile } from "node:child_process";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { Readable } from "node:stream";
import { pipeline } from "node:stream/promises";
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

type ImageInfo = { format: RasterFormat; width: number; height: number; animated: boolean; pages: number };

async function inspectImage(input: ReturnType<typeof sharp>, data: Buffer): Promise<{ info: ImageInfo; delay?: number[] }> {
  try {
    const meta = await input.metadata();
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
    return {
      info: { format, width: meta.width, height: meta.pageHeight ?? meta.height, animated: pages > 1, pages },
      delay: meta.delay,
    };
  } catch (error) {
    if (error instanceof TransferError) throw error;
    throw new TransferError("Invalid raster sticker image.");
  }
}

export async function imageInfo(data: Buffer): Promise<ImageInfo> {
  const { info } = await inspectImage(sharp(data, { limitInputPixels: MAX_PIXELS }), data);
  return info;
}

export async function rasterFormat(data: Buffer): Promise<RasterFormat> {
  return (await imageInfo(data)).format;
}

function ffmpeg(input: Buffer | readonly Buffer[] | null, args: string[], maxBuffer: number): Promise<Buffer> {
  return new Promise((resolve, reject) => {
    const child = execFile("ffmpeg", ["-nostdin", "-hide_banner", "-loglevel", "error", "-filter_threads", "1", ...args], {
      encoding: "buffer", maxBuffer, timeout: 60_000,
    }, (error, stdout, stderr) => {
      if (error) reject(new TransferError(`FFmpeg failed: ${stderr.toString().trim() || error.message}`));
      else resolve(stdout);
    });
    if (child.stdin && Array.isArray(input)) {
      // Stream the sampled frames with backpressure instead of building another raw video buffer.
      void pipeline(Readable.from(input, { objectMode: false }), child.stdin).catch(() => {
        // The child exit reports decoding and broken-pipe failures.
      });
    } else {
      child.stdin?.on("error", () => { /* The child exit reports decoding failures. */ });
      child.stdin?.end(Buffer.isBuffer(input) ? input : undefined);
    }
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

async function renderWebm(data: Buffer, rejectLong: boolean, firstFrameOnly: boolean): Promise<RenderedAnimation> {
  const maximum = rejectLong ? 201 : 200;
  const limit = firstFrameOnly ? 1 : maximum;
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

function renderLottie(data: Buffer, rejectLong: boolean, maxFrames = Infinity): RenderedAnimation {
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
    const length = Math.min(maxFrames, Math.ceil(Math.min(10, count / fr) * 20));
    const frames = Array.from({ length }, (_, index) => {
      animation.goToAndStop(Math.min(count - 1, Math.round(index * fr / 20)), true);
      const pixels = context.getImageData(0, 0, 512, 512).data;
      const rgba = Buffer.from(pixels.buffer, pixels.byteOffset, pixels.byteLength);
      return { width: 512, height: 512, rgba };
    });
    return { frames, durations: frames.map(() => 50) };
  } finally {
    animation.destroy();
  }
}

async function renderRaster(data: Buffer, firstFrameOnly: boolean): Promise<RenderedAnimation> {
  const input = sharp(data, { animated: !firstFrameOnly, limitInputPixels: MAX_PIXELS });
  const { info: { format, width, height, pages }, delay } = await inspectImage(input, data);
  if (pages > 240 || width * height * pages > MAX_PIXELS) {
    throw new TransferError("The sticker has too many animation pixels.");
  }
  if (format === "apng") {
    const frameCount = firstFrameOnly ? 1 : pages;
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
        "-map", "0:v:0", "-fps_mode", "passthrough", "-frames:v", String(frameCount),
        "-threads", "1", "-pix_fmt", "rgba", "-f", "rawvideo", "pipe:1",
      ], width * height * 4 * frameCount);
      const frames = unpackFrames(raw, width, height);
      if (frames.length !== frameCount) throw new TransferError("Invalid APNG frame count.");
      return { frames, durations: durations.slice(0, frameCount) };
    } finally {
      await rm(directory, { recursive: true, force: true });
    }
  }
  const raw = await input.toColourspace("srgb").ensureAlpha().raw().toBuffer();
  const frames = unpackFrames(raw, width, height);
  return { frames, durations: frames.map((_, index) => Math.max(1, delay?.[index] || 100)) };
}

export async function renderFrames(
  sticker: Sticker, { rejectLong = true, firstFrameOnly = false }: { rejectLong?: boolean; firstFrameOnly?: boolean } = {},
): Promise<RenderedAnimation> {
  try {
    // First-frame rendering is for thumbnails and cover art.
    const vectorLimit = firstFrameOnly ? 1 : undefined;
    if (sticker.format === "webm") return await renderWebm(sticker.data, rejectLong, firstFrameOnly);
    if (sticker.format === "tgs") return renderLottie(gunzipSync(sticker.data, { maxOutputLength: MAX_DRAWING_BYTES }), rejectLong, vectorLimit);
    if (sticker.format === "lottie") return renderLottie(sticker.data, rejectLong, vectorLimit);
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
      const bytes = files[name];
      return renderLottie(Buffer.from(bytes.buffer, bytes.byteOffset, bytes.byteLength), rejectLong, vectorLimit);
    }
    return await renderRaster(sticker.data, firstFrameOnly);
  } catch (error) {
    throw new TransferError(`Could not render ${sticker.name}: ${error instanceof Error ? error.message : String(error)}`);
  }
}

function fitted(frame: RenderedFrame, [width, height]: Size): Promise<Buffer> {
  if (frame.width === width && frame.height === height) return Promise.resolve(frame.rgba);
  return sharp(frame.rgba, { raw: { width: frame.width, height: frame.height, channels: 4 } })
    .resize(width, height, { fit: "contain", background: TRANSPARENT }).raw().toBuffer();
}

function pngChunk(kind: string, payload: Buffer, sequence?: number) {
  const offset = sequence === undefined ? 8 : 12;
  const chunk = Buffer.allocUnsafe(offset + 4 + payload.length);
  chunk.writeUInt32BE(chunk.length - 12);
  chunk.write(kind, 4, "ascii");
  if (sequence !== undefined) chunk.writeUInt32BE(sequence, 8);
  payload.copy(chunk, offset);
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
        else result.push(pngChunk("fdAT", payload, sequence++));
      }
    }
  }
  return Buffer.concat([...result, pngChunk("IEND", Buffer.alloc(0))]);
}

function frameStrip(frames: Buffer[], [width, height]: Size) {
  // A decoder may already have returned adjacent views of the complete frame strip.
  const first = frames[0];
  const frameBytes = width * height * 4;
  const contiguous = frames.every((frame, index) => frame.buffer === first.buffer &&
    frame.byteLength === frameBytes && frame.byteOffset === first.byteOffset + index * frameBytes);
  const pixels = contiguous
    ? Buffer.from(first.buffer, first.byteOffset, frameBytes * frames.length)
    : Buffer.concat(frames);
  return sharp(pixels, { raw: { width, height: height * frames.length, pageHeight: height, channels: 4 } });
}

function webpEncoder(frames: Buffer[], durations: number[], size: Size, effort?: number) {
  const input = frameStrip(frames, size);
  const timing = frames.length > 1 ? { loop: 0, delay: durations } : {};
  return (quality: number) => input.clone().webp({ ...timing, quality, effort }).toBuffer();
}

async function encodeFitted(
  frames: Buffer[], durations: number[], format: "PNG" | "GIF" | "WEBP",
  size: Size, { loop = 0, quality }: { loop?: number; quality?: number },
): Promise<Buffer> {
  if (format === "PNG") {
    return frames.length === 1 ? staticPng(frames[0], size) : encodeApng(frames, durations, size, loop);
  }
  const input = frameStrip(frames, size);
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
  const input = sharp(data, { limitInputPixels: MAX_PIXELS });
  const { info } = await inspectImage(input, data);
  const rgba = await input.toColourspace("srgb").ensureAlpha().raw().toBuffer();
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
  let profile: Buffer = Buffer.alloc(0);
  const end = data.readUInt32LE(4) + 8;
  for (let offset = 12; offset + 8 <= end;) {
    const kind = data.toString("ascii", offset, offset + 4);
    const size = data.readUInt32LE(offset + 4);
    const next = offset + 8 + size + size % 2;
    if (next > Math.min(end, data.length)) throw new TransferError("The static WebP has a truncated chunk.");
    if (["ALPH", "VP8 ", "VP8L"].includes(kind)) chunks.push(data.subarray(offset, next));
    if (kind === "ICCP") profile = data.subarray(offset, next);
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

const WHATSAPP_STATIC_LIMIT = 100_000;

interface WebpChunk { type: string; start: number; length: number }

function webpChunks(data: Buffer, start: number, end: number): WebpChunk[] | null {
  const chunks: WebpChunk[] = [];
  for (let offset = start; offset < end;) {
    if (offset + 8 > end) return null;
    const type = data.toString("latin1", offset, offset + 4);
    const length = data.readUInt32LE(offset + 4);
    const payload = offset + 8;
    const next = payload + length + length % 2;
    if (next > end || (length % 2 !== 0 && data[next - 1] !== 0)) return null;
    chunks.push({ type, start: payload, length });
    offset = next;
  }
  return chunks;
}

function webpContainer(data: Buffer): WebpChunk[] | null {
  if (data.length < 20 || data.toString("latin1", 0, 4) !== "RIFF" ||
      data.toString("latin1", 8, 12) !== "WEBP" || data.readUInt32LE(4) !== data.length - 8) return null;
  return webpChunks(data, 12, data.length);
}

function isWebpImage({ type, length }: WebpChunk): boolean {
  return length > 0 && (type === "VP8 " || type === "VP8L");
}

function validWhatsAppAnimation(data: Buffer, chunks: WebpChunk[]): boolean {
  const [canvas, ...body] = chunks;
  if (canvas?.type !== "VP8X" || canvas.length !== 10 || !(data[canvas.start] & 0x02) ||
      data.readUIntLE(canvas.start + 4, 3) !== 511 || data.readUIntLE(canvas.start + 7, 3) !== 511) return false;
  let hasAnimation = false;
  let frames = 0;
  let duration = 0;
  for (const { type, start, length } of body) {
    if (type === "ANIM") {
      if (hasAnimation || length !== 6) return false;
      hasAnimation = true;
    } else if (type === "ANMF") {
      if (!hasAnimation || length < 24) return false;
      const readFrame = (offset: number) => data.readUIntLE(start + offset, 3);
      if (2 * readFrame(0) + readFrame(6) >= 512 || 2 * readFrame(3) + readFrame(9) >= 512) return false;
      const delay = readFrame(12);
      if (delay < 8 || delay > 10_000 - duration) return false;
      const frameChunks = webpChunks(data, start + 16, start + length);
      if (!frameChunks || frameChunks.filter(isWebpImage).length !== 1) return false;
      duration += delay;
      frames++;
    }
  }
  return frames >= 2;
}

export function validateMobileWebp(data: Buffer, animated: boolean) {
  const chunks = webpContainer(data);
  if (!chunks || !chunks.length) throw new TransferError("A mobile sticker has an invalid WebP container.");
  if (animated) {
    if (!validWhatsAppAnimation(data, chunks)) {
      throw new TransferError("A mobile sticker has invalid WebP animation timing or frame data.");
    }
  } else if (chunks.filter(isWebpImage).length !== 1 || chunks.some(({ type }) => type === "ANIM" || type === "ANMF")) {
    throw new TransferError("A mobile sticker has an invalid static WebP container.");
  }
}

function isImageOnlyStillWebp(data: Buffer): boolean {
  const chunks = webpContainer(data);
  if (!chunks) return false;
  let extendedAlpha = false;
  for (const { type, start, length } of chunks) {
    if (length === 0) return false;
    if (type === "VP8X") {
      if (length !== 10 || (data.readUInt32LE(start) & ~0x10) !== 0) return false;
      extendedAlpha = data[start] === 0x10;
    }
  }
  const layout = chunks.map(({ type }) => type).join("/");
  return layout === "VP8 " || layout === "VP8L" || layout === "VP8X/VP8L" ||
    layout === (extendedAlpha ? "VP8X/ALPH/VP8 " : "VP8X/VP8 ");
}

async function staticWebp(frame: RenderedFrame, size: Size, name: string) {
  const rgba = await fitted(frame, size);
  const encode = webpEncoder([rgba], [100], size);
  for (const quality of [90, 75, 60, 45, 30, 15]) {
    const data = await encode(quality);
    if (data.length <= WHATSAPP_STATIC_LIMIT) return { data, animated: false };
  }
  throw new TransferError(`${name} does not fit WhatsApp's 100 KB limit.`);
}

const WHATSAPP_ANIMATION_LIMIT = 500_000;
const WHATSAPP_ANIMATION_STRIDES = [1, 2, 3, 5, 8, 12, 20, 32];

function sampleAnimation(frames: Buffer[], durations: number[], stride: number) {
  if (stride === 1) return { sampled: frames, timing: durations };
  const sampled: Buffer[] = [];
  const timing: number[] = [];
  for (let index = 0; index < frames.length; index += stride) {
    sampled.push(frames[index]);
    let duration = 0;
    for (let frame = index; frame < Math.min(index + stride, frames.length); frame++) duration += durations[frame];
    timing.push(duration);
  }
  return { sampled, timing };
}

async function encodeWasForWhatsApp(frames: Buffer[], durations: number[], size: Size): Promise<Buffer | null> {
  let minimumStride = 1;
  for (const stride of WHATSAPP_ANIMATION_STRIDES) {
    if (stride < minimumStride) continue;
    const { sampled, timing } = sampleAnimation(frames, durations, stride);
    if (sampled.length < 2) break;
    const encode = webpEncoder(sampled, timing, size, 2);
    const fullQuality = await encode(82);
    if (fullQuality.length <= WHATSAPP_ANIMATION_LIMIT) return fullQuality;
    const smallest = await encode(14);
    if (smallest.length > WHATSAPP_ANIMATION_LIMIT) {
      // Fewer frames can bring complex catalog animations under the cap without repeating every quality trial.
      minimumStride = Math.ceil(stride * smallest.length / WHATSAPP_ANIMATION_LIMIT);
      continue;
    }

    const medium = await encode(48);
    if (medium.length <= WHATSAPP_ANIMATION_LIMIT) {
      const higher = await encode(65);
      return higher.length <= WHATSAPP_ANIMATION_LIMIT ? higher : medium;
    }
    const lower = await encode(30);
    return lower.length <= WHATSAPP_ANIMATION_LIMIT ? lower : smallest;
  }
  return null;
}

export async function whatsappWebp(sticker: Sticker): Promise<{ data: Buffer; animated: boolean }> {
  const { frames, durations } = await renderFrames(sticker);
  const size: Size = [512, 512];
  if (frames.length === 1 && sticker.format === "webp" && sticker.data.length <= WHATSAPP_STATIC_LIMIT &&
      frames[0].width === size[0] && frames[0].height === size[1] && isImageOnlyStillWebp(sticker.data)) {
    return { data: sticker.data, animated: false };
  }
  const normalized = durations.map((duration) => Math.max(8, duration));
  if (frames.length > 1 && normalized.reduce((a, b) => a + b, 0) > 10_000) {
    throw new TransferError(`${sticker.name} exceeds WhatsApp's 10-second animation limit.`);
  }
  if (frames.length > 1 && sticker.format === "webp" && sticker.data.length <= WHATSAPP_ANIMATION_LIMIT &&
      frames[0].width === 512 && frames[0].height === 512 &&
      durations.every((duration, index) => duration === normalized[index])) {
    const chunks = webpContainer(sticker.data);
    if (chunks && validWhatsAppAnimation(sticker.data, chunks)) return { data: sticker.data, animated: true };
  }
  if (frames.every((frame) => frame.rgba.equals(frames[0].rgba))) {
    return staticWebp(frames[0], size, sticker.name);
  }

  const resized: Buffer[] = [];
  for (const frame of frames) resized.push(await fitted(frame, size));
  if (sticker.format === "was") {
    const data = await encodeWasForWhatsApp(resized, normalized, size);
    if (data && (await imageInfo(data)).animated) return { data, animated: true };
  }
  for (const stride of WHATSAPP_ANIMATION_STRIDES) {
    const { sampled, timing } = sampleAnimation(resized, normalized, stride);
    if (sampled.length < 2) break;
    const encode = webpEncoder(sampled, timing, size);
    for (const quality of [82, 65, 48, 30, 14]) {
      const data = await encode(quality);
      if (data.length > WHATSAPP_ANIMATION_LIMIT) continue;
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
  for (const quality of [27, 35, 43, 51, 58]) {
    const data = await ffmpeg(samples, [
      "-f", "rawvideo", "-pixel_format", "rgba", "-video_size", "512x512", "-framerate", "30", "-i", "pipe:0",
      "-an", "-c:v", "libvpx-vp9", "-pix_fmt", "yuva420p", "-crf", String(quality), "-b:v", "0",
      "-auto-alt-ref", "0", "-deadline", "good", "-cpu-used", "4", "-row-mt", "1", "-threads", "2", "-f", "webm", "pipe:1",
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
  const isVisible = ({ rgba }: RenderedFrame) => rgba.some((value, index) => index % 4 === 3 && value > 0);
  const { frames: [first] } = await renderRaster(stickerWebp, true);
  let frame = first;
  if (!isVisible(first)) {
    const { frames } = await renderRaster(stickerWebp, false);
    frame = frames.find(isVisible) ?? first;
  }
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
