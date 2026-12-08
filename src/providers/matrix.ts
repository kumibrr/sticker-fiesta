import { createHash } from "node:crypto";
import { isIP } from "node:net";
import sharp from "sharp";
import { httpRequest, jsonRequest, splitHttps } from "../http.ts";
import { encodeFrames, imageInfo, renderFrames } from "../media.ts";
import { createPack, createSticker, MAX_PACK_BYTES, MAX_STICKERS, TransferError, validateText } from "../model.ts";
import type { Pack, Sticker } from "../model.ts";

const EVENT_TYPE = "m.room.image_pack";
const IMAGE_ORDER = "dev.stickerfiesta.stickers.image_order";
const EVENT_SIZE = 65_536;
const MEDIA_TYPE = new Map([
  ["png", "image/png"], ["apng", "image/apng"], ["jpeg", "image/jpeg"],
  ["webp", "image/webp"], ["gif", "image/gif"],
]);
const MXC = /^mxc:\/\/(\[[A-Fa-f0-9:.]+\](?::[0-9]+)?|[A-Za-z0-9.-]+(?::[0-9]+)?)\/([A-Za-z0-9_-]+)$/;

function record(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function quote(value: string): string {
  return encodeURIComponent(value).replace(/[!'()*]/g, (char) => `%${char.charCodeAt(0).toString(16).toUpperCase()}`);
}

function room(reference: string) {
  const value = reference.replace(/^matrix:/, "");
  const hash = value.indexOf("#");
  let roomId: string;
  let stateKey: string;
  try {
    roomId = decodeURIComponent((hash < 0 ? value : value.slice(0, hash)).replace(/%(?![a-f\d]{2})/gi, "%25"));
    stateKey = decodeURIComponent((hash < 0 ? "" : value.slice(hash + 1)).replace(/%(?![a-f\d]{2})/gi, "%25"));
    quote(roomId);
    quote(stateKey);
  } catch {
    throw new TransferError("Matrix room or state key is not valid UTF-8.");
  }
  if (!roomId.startsWith("!") || roomId.length === 1 || Buffer.byteLength(roomId) > 255 || /[\s\x1c-\x1f\x85]/.test(roomId)) {
    throw new TransferError("Use a Matrix room ID starting with !, followed by an optional #state-key.");
  }
  if (Buffer.byteLength(stateKey) > 255 || /[\x00-\x1f\x7f]/.test(roomId + stateKey)) {
    throw new TransferError("Matrix state keys are limited to 255 UTF-8 bytes and must be printable.");
  }
  // WHATWG URL parsing normalizes both literal and percent-encoded dot segments.
  if (stateKey === "." || stateKey === "..") {
    throw new TransferError("Matrix dot-only state keys cannot be addressed by the HTTPS client.");
  }
  const roomPath = `/_matrix/client/v3/rooms/${quote(roomId)}/state/`;
  return { roomId, stateKey, roomPath, eventPath: `${roomPath}${EVENT_TYPE}/${quote(stateKey)}` };
}

export function normalizeMatrixReference(reference: string): string {
  const { roomId, stateKey } = room(reference.trim());
  const id = quote(roomId.slice(1)).replaceAll("%3A", ":");
  return `matrix:!${id}${stateKey ? "#" + quote(stateKey) : ""}`;
}

function config() {
  const server = (process.env.MATRIX_HOMESERVER ?? "").replace(/\/+$/, "");
  const token = process.env.MATRIX_ACCESS_TOKEN ?? "";
  try {
    if (splitHttps(server).port === "0" || !/^https:\/\/[^/]+/i.test(server) || /[?#\s\\]/.test(server)) throw new Error();
  } catch {
    throw new TransferError("Set MATRIX_HOMESERVER to the HTTPS URL for your Matrix account's homeserver.");
  }
  if (!/^[!-~]+$/.test(token)) {
    throw new TransferError("Set MATRIX_ACCESS_TOKEN to your Matrix account's access token.");
  }
  return { server, headers: { Authorization: `Bearer ${token}` } };
}

function mediaPath(uri: unknown): string {
  const match = typeof uri === "string" ? MXC.exec(uri) : null;
  if (match) {
    const [, serverName, mediaId] = match;
    const port = /:(\d+)$/.exec(serverName);
    const bracket = /^\[(.+)\]/.exec(serverName);
    if ((!bracket || isIP(bracket[1]) === 6) && (!port || (Number(port[1]) > 0 && Number(port[1]) <= 65535))) {
      return `/_matrix/client/v1/media/download/${quote(serverName)}/${mediaId}`;
    }
  }
  throw new TransferError("Matrix image packs require valid mxc:// media URLs.");
}

async function inspectImage(data: Buffer) {
  try {
    const { format, width, height, animated } = await imageInfo(data);
    await sharp(data, { failOn: "warning" }).stats();
    return { format, info: { mimetype: MEDIA_TYPE.get(format)!, size: data.length, w: width, h: height, is_animated: animated } };
  } catch {
    throw new TransferError("Matrix supports valid PNG, APNG, JPEG, WebP and GIF images.");
  }
}

export async function readMatrix(reference: string): Promise<Pack> {
  const { roomId, stateKey, roomPath, eventPath } = room(reference);
  const { server, headers } = config();
  const state = await jsonRequest(server + eventPath, { headers });
  if (!record(state) || !record(state.images)) {
    throw new TransferError(`A Matrix room image pack must contain between 1 and ${MAX_STICKERS} images for transfer.`);
  }
  const { images } = state;
  const shortcodes = Object.keys(images);
  if (!shortcodes.length || shortcodes.length > MAX_STICKERS) {
    throw new TransferError(`A Matrix room image pack must contain between 1 and ${MAX_STICKERS} images for transfer.`);
  }
  const metadata = "pack" in state ? state.pack : {};
  if (!record(metadata)) throw new TransferError("Matrix returned invalid room image pack metadata.");
  // Canonical Matrix JSON sorts map keys, so preserve order separately for packs we publish.
  const order = state[IMAGE_ORDER];
  const names = Array.isArray(order) && order.length === shortcodes.length && new Set(order).size === shortcodes.length &&
    order.every((name): name is string => typeof name === "string" && Object.hasOwn(images, name)) ? order : shortcodes;
  const entries = names.map((name) => {
    const item = images[name];
    if (!record(item)) throw new TransferError("Matrix returned an invalid room image pack entry.");
    validateText(name, "sticker name");
    const description = validateText("body" in item ? item.body : "", "sticker description", { maximum: 1024, allowEmpty: true });
    return { name, path: mediaPath(item.url), description };
  });

  async function roomDefault(event: string, key: string) {
    try {
      const value = await jsonRequest(server + roomPath + event, { headers });
      return record(value) ? value[key] : undefined;
    } catch (error) {
      if (!(error instanceof TransferError)) throw error;
    }
  }
  const title = validateText(metadata.display_name || await roomDefault("m.room.name", "name") || roomId, "pack title");
  const publisher = validateText("attribution" in metadata ? metadata.attribution : "", "pack publisher", { allowEmpty: true });
  const avatar = metadata.avatar_url || await roomDefault("m.room.avatar", "url");
  const coverPath = avatar ? mediaPath(avatar) : null;

  const cache = new Map<string, { data: Buffer; format: Sticker["format"] }>();
  async function get(path: string) {
    const cached = cache.get(path);
    if (cached) return cached;
    const data = await httpRequest(server + path, { headers, followRedirects: true });
    const { format } = await inspectImage(data);
    const value = { data, format };
    cache.set(path, value);
    return value;
  }
  let size = 0;
  const stickers: Sticker[] = [];
  for (const { name, path, description } of entries) {
    const { data, format } = await get(path);
    size += data.length;
    if (size > MAX_PACK_BYTES) throw new TransferError("The collection exceeds 128 MiB.");
    stickers.push(createSticker({ name, data, format, description }));
  }
  const cover = coverPath ? (await get(coverPath)).data : null;
  return createPack({ title, publisher, stickers, source: `matrix:${roomId}${stateKey ? "#" + stateKey : ""}`, cover });
}

function shortcode(name: string, images: Record<string, unknown>): string {
  const base = ((/^[A-Za-z0-9_-]+$/.test(name) ? name : name.replace(/[^A-Za-z0-9_-]+/g, "-").replace(/^-+|-+$/g, "")) || "sticker").slice(0, 100);
  let candidate = base;
  for (let index = 2; Object.hasOwn(images, candidate); index += 1) {
    const suffix = `-${index}`;
    candidate = base.slice(0, 100 - suffix.length) + suffix;
  }
  return candidate;
}

function checkEventSize(content: unknown) {
  if (Buffer.byteLength(JSON.stringify(content)) >= EVENT_SIZE) {
    throw new TransferError("The pack metadata is too large for a Matrix room state event. Use a smaller pack.");
  }
}

export async function writeMatrix(pack: Pack, target: string): Promise<string> {
  const { eventPath } = room(target);
  const { server, headers } = config();
  const images: Record<string, { url: string; info: Awaited<ReturnType<typeof inspectImage>>["info"]; body: string }> = Object.create(null);
  const metadata: { display_name: string; usage: string[]; attribution?: string; avatar_url?: string } =
    { display_name: pack.title, usage: ["sticker"] };
  if (pack.publisher) metadata.attribution = pack.publisher;
  const order: string[] = [];
  const content = { images, pack: metadata, [IMAGE_ORDER]: order };
  const assets: { data: Buffer; filename: string; mimeType: string; setUrl: (uri: string) => void }[] = [];
  for (const sticker of pack.stickers) {
    let data = sticker.data;
    if (!MEDIA_TYPE.has(sticker.format)) {
      const { frames, durations } = await renderFrames(sticker, { rejectLong: true });
      data = await encodeFrames(frames, durations, "PNG", [512, 512]);
    }
    const { format, info } = await inspectImage(data);
    const name = shortcode(sticker.name, images);
    const entry = { url: "mxc://s/a", info, body: sticker.description || sticker.name };
    images[name] = entry;
    order.push(name);
    assets.push({ data, filename: `${name}.${format}`, mimeType: info.mimetype, setUrl: (uri) => { entry.url = uri; } });
  }
  if (pack.cover !== null) {
    const { format, info } = await inspectImage(pack.cover);
    metadata.avatar_url = "mxc://s/a";
    assets.push({ data: pack.cover, filename: `cover.${format}`, mimeType: info.mimetype, setUrl: (uri) => { metadata.avatar_url = uri; } });
  }
  checkEventSize(content);
  const settings = await jsonRequest(server + "/_matrix/client/v1/media/config", { headers });
  if (!record(settings)) throw new TransferError("Matrix returned invalid media settings.");
  const maximum = settings["m.upload.size"];
  if (typeof maximum === "number" && Number.isInteger(maximum) && assets.some(({ data }) => data.length > maximum)) {
    throw new TransferError(`An image exceeds the Matrix homeserver's upload limit of ${maximum} bytes.`);
  }
  const uploaded = new Map<string, { data: Buffer; uri: string }[]>();
  for (const { data, filename, mimeType, setUrl } of assets) {
    const key = createHash("sha256").update(data).digest("hex");
    const bucket = uploaded.get(key) ?? [];
    let uri = bucket.find((asset) => asset.data.equals(data))?.uri;
    if (uri === undefined) {
      const response = await jsonRequest(server + "/_matrix/media/v3/upload", {
        method: "POST", headers: { ...headers, "Content-Type": mimeType }, data, query: { filename },
      });
      const value = record(response) ? response.content_uri : undefined;
      mediaPath(value);
      uri = value as string;
      bucket.push({ data, uri });
      uploaded.set(key, bucket);
    }
    setUrl(uri);
  }
  checkEventSize(content);
  const response = await jsonRequest(server + eventPath, { method: "PUT", headers, payload: content });
  const eventId = record(response) ? response.event_id : undefined;
  if (typeof eventId !== "string" || !eventId.startsWith("$")) {
    throw new TransferError("Matrix did not return the published room image pack's event ID.");
  }
  return eventId;
}
