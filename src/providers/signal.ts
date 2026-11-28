import crypto from "node:crypto";
import sharp from "sharp";
import { httpRequest } from "../http.ts";
import { rasterFormat } from "../media.ts";
import { createPack, createSticker, MAX_PACK_BYTES, MAX_STICKERS, TransferError } from "../model.ts";
import type { Pack, Sticker } from "../model.ts";

const CDN = "https://cdn-ca.signal.org/stickers";
const OBJECT_LIMIT = 1024 * 1024;

function linkParts(reference: string): [string, Buffer] {
  const link = /^(https:\/\/signal\.art)(\/addstickers\/?)#([^\r\n]+)$/i.exec(reference.trim());
  if (link && /^\/addstickers\/?$/.test(link[2])) {
    const fields = link[3].split("&");
    if (fields.length <= 8 && fields.every((field) => field.includes("="))) {
      const params = new URLSearchParams(link[3]);
      const ids = params.getAll("pack_id");
      const keys = params.getAll("pack_key");
      if (ids.length === 1 && /^[\da-f]{32}$/i.test(ids[0]) &&
          keys.length === 1 && /^[\da-f]{64}$/i.test(keys[0])) {
        return [ids[0].toLowerCase(), Buffer.from(keys[0], "hex")];
      }
    }
  }
  throw new TransferError("Enter a Signal sticker pack share link with its full fragment.");
}

function decrypt(payload: Buffer, keys: Buffer): Buffer {
  const invalid = "Signal returned an invalid encrypted pack object.";
  if (payload.length < 64 || payload.length % 16) throw new TransferError(invalid);
  const body = payload.subarray(0, -32);
  const mac = crypto.createHmac("sha256", keys.subarray(32)).update(body).digest();
  if (!crypto.timingSafeEqual(mac, payload.subarray(-32))) {
    throw new TransferError("Could not authenticate Signal pack data. Check the pack link.");
  }
  try {
    const decipher = crypto.createDecipheriv("aes-256-cbc", keys.subarray(0, 32), body.subarray(0, 16));
    return Buffer.concat([decipher.update(body.subarray(16)), decipher.final()]);
  } catch {
    throw new TransferError(invalid);
  }
}

const INVALID_MANIFEST = "Signal returned an invalid sticker manifest.";

function varint(data: Buffer, offset: number): [bigint, number] {
  let value = 0n;
  for (let shift = 0n; shift < 64n && offset < data.length; shift += 7n) {
    const byte = data[offset++];
    if (shift === 63n && byte > 1) break;
    value |= BigInt(byte & 127) << shift;
    if (byte < 128) return [value, offset];
  }
  throw new TransferError(INVALID_MANIFEST);
}

type Field = [number, 0, bigint] | [number, 2, Buffer];

function* fields(data: Buffer): Generator<Field> {
  let offset = 0;
  while (offset < data.length) {
    const [key, next] = varint(data, offset);
    offset = next;
    const number = Number(key >> 3n);
    const wire = Number(key & 7n);
    if (number < 1 || number >= 2 ** 29) throw new TransferError(INVALID_MANIFEST);
    if (wire === 0) {
      const [value, end] = varint(data, offset);
      offset = end;
      yield [number, wire, value];
      continue;
    }

    let length: bigint;
    if (wire === 2) [length, offset] = varint(data, offset);
    else if (wire === 1) length = 8n;
    else if (wire === 5) length = 4n;
    else throw new TransferError(INVALID_MANIFEST);
    if (length > BigInt(data.length - offset)) throw new TransferError(INVALID_MANIFEST);
    const end = offset + Number(length);
    if (wire === 2) yield [number, wire, data.subarray(offset, end)];
    offset = end;
  }
}

const decoder = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true });

function manifestText(data: Buffer): string {
  try {
    return decoder.decode(data);
  } catch {
    throw new TransferError("Signal returned invalid text in the sticker manifest.");
  }
}

function stickerMetadata(data: Buffer): [number, string] {
  let id: bigint | undefined;
  let emoji = "";
  for (const [number, wire, value] of fields(data)) {
    if (number === 1 && wire === 0) id = value;
    if (number === 2 && wire === 2) emoji = manifestText(value);
  }
  if (id === undefined || id >= 2n ** 32n) {
    throw new TransferError("Signal returned a sticker manifest with an invalid sticker ID.");
  }
  return [Number(id), emoji];
}

function manifest(data: Buffer) {
  let title = "";
  let publisher = "";
  let coverId: number | undefined;
  const stickers: [number, string][] = [];
  for (const [number, wire, value] of fields(data)) {
    if (wire !== 2) continue;
    switch (number) {
      case 1:
        title = manifestText(value);
        break;
      case 2:
        publisher = manifestText(value);
        break;
      case 3:
        [coverId] = stickerMetadata(value);
        break;
      case 4:
        if (stickers.length === MAX_STICKERS) {
          throw new TransferError(`The Signal pack exceeds ${MAX_STICKERS} stickers.`);
        }
        stickers.push(stickerMetadata(value));
        break;
    }
  }
  if (!stickers.length) throw new TransferError("The Signal pack contains no stickers.");
  return { title: title || "Signal stickers", publisher, stickers, coverId: coverId ?? stickers[0][0] };
}

export async function readSignal(reference: string): Promise<Pack> {
  const [packId, packKey] = linkParts(reference);
  const keys = Buffer.from(crypto.hkdfSync("sha256", packKey, Buffer.alloc(32), Buffer.from("Sticker Pack"), 64));
  const base = `${CDN}/${packId}`;
  const get = async (path: string) => decrypt(await httpRequest(base + path, { limit: OBJECT_LIMIT }), keys);
  const metadata = manifest(await get("/manifest.proto"));
  const assets = new Map<number, { data: Buffer; format: Sticker["format"] }>();
  async function asset(id: number) {
    const cached = assets.get(id);
    if (cached) return cached;
    const data = await get(`/full/${id}`);
    try {
      const format = await rasterFormat(data);
      if (format === "png" || format === "apng") await sharp(data, { failOn: "warning" }).stats();
      const result = { data, format };
      assets.set(id, result);
      return result;
    } catch {
      throw new TransferError("Signal returned an unsupported or invalid sticker image.");
    }
  }
  const { data: cover } = await asset(metadata.coverId);
  const stickers: Sticker[] = [];
  let size = cover.length;
  for (const [id, emoji] of metadata.stickers) {
    const { data, format } = await asset(id);
    size += data.length;
    if (size > MAX_PACK_BYTES) throw new TransferError("The collection exceeds 128 MiB.");
    stickers.push(createSticker({ name: `sticker-${id}`, data, format, emojis: emoji ? [emoji] : [] }));
  }
  return createPack({ title: metadata.title, publisher: metadata.publisher, stickers, source: "signal", cover });
}
