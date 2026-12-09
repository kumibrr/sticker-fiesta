import crypto from "node:crypto";
import { gunzipSync } from "node:zlib";
import sharp from "sharp";
import { httpRequest, jsonRequest, multipart } from "../http.ts";
import type { MultipartFile, RequestOptions } from "../http.ts";
import { encodeFrames, imageInfo, parseTelegramName, renderFrames, telegramVideo } from "../media.ts";
import { createPack, createSticker, TransferError } from "../model.ts";
import type { Pack, Sticker } from "../model.ts";

const API = "https://api.telegram.org";
const DOWNLOAD_CONCURRENCY = 6;
const STATIC_LIMIT = 512 * 1024;
const CANVAS = 512;
const MAX_INITIAL = 50;
const MAX_STICKERS = 120;
const MAX_LOTTIE_JSON = 2 * 1024 * 1024;
const PNG_SIGNATURE = Buffer.from([0x89, 0x50, 0x4e, 0x47, 13, 10, 26, 10]);
const WEBM_SIGNATURE = Buffer.from([0x1a, 0x45, 0xdf, 0xa3]);

function record(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

export function getTelegramToken(): string {
  const token = (process.env.TELEGRAM_BOT_TOKEN ?? "").trim();
  if (!/^\d+:[a-zA-Z0-9_-]{20,}$/.test(token)) {
    throw new TransferError("Set TELEGRAM_BOT_TOKEN to the bot token from Telegram's @BotFather.");
  }
  return token;
}

export async function telegramCall<T = unknown>(token: string, action: string, options?: RequestOptions): Promise<T> {
  const response = await jsonRequest(`${API}/bot${token}/${action}`, options);
  if (!record(response) || response.ok !== true || !("result" in response)) {
    throw new TransferError(`Telegram did not confirm ${action}.`);
  }
  return response.result as T;
}

async function download(token: string, entry: Record<string, unknown>): Promise<Buffer> {
  const fileId = entry.file_id;
  if (typeof fileId !== "string" || !fileId) throw new TransferError("Telegram did not provide a sticker file ID.");
  const result = await telegramCall(token, "getFile", { query: { file_id: fileId } });
  const path = record(result) ? result.file_path : undefined;
  if (typeof path !== "string" || !/^[a-zA-Z0-9_./-]+$/.test(path) ||
      path.split("/").some((segment) => segment === "" || segment === "." || segment === "..")) {
    throw new TransferError("Telegram returned an invalid sticker file path.");
  }
  return httpRequest(`${API}/file/bot${token}/${path}`, { limit: STATIC_LIMIT });
}

async function cover(token: string, thumbnail: unknown): Promise<Buffer | null> {
  if (!record(thumbnail)) return null;
  const data = await download(token, thumbnail);
  try {
    const info = await imageInfo(data);
    if (info.animated || !["png", "webp", "jpeg"].includes(info.format)) return null;
    return await sharp(data).toColourspace("srgb").ensureAlpha().png().toBuffer();
  } catch {
    return null;
  }
}

export interface RawTelegramSticker {
  file_id: string;
  file_unique_id: string;
  emoji: string;
  is_animated: boolean;
  is_video: boolean;
}

export interface RawTelegramStickerSet {
  title: string;
  stickers: RawTelegramSticker[];
}

export async function fetchTelegramBotUsername(token = getTelegramToken()): Promise<string> {
  const me = await telegramCall(token, "getMe", { method: "GET" });
  const username = record(me) ? me.username : undefined;
  if (typeof username !== "string" || !/^[a-zA-Z0-9_]+$/.test(username)) {
    throw new TransferError("Telegram did not identify the bot username.");
  }
  return username;
}

export async function fetchTelegramStickerSetRaw(reference: string, token = getTelegramToken()): Promise<RawTelegramStickerSet> {
  let name: string;
  try {
    name = parseTelegramName(reference);
  } catch {
    throw new TransferError("Use a Telegram sticker set short name or t.me/addstickers link.");
  }
  const result = await telegramCall(token, "getStickerSet", { query: { name } });
  if (!record(result) || !Array.isArray(result.stickers)) throw new TransferError("Telegram did not provide a valid sticker set.");
  const entries = result.stickers;
  if (!entries.length || entries.length > 200 || !entries.every(record)) {
    throw new TransferError("Telegram returned an invalid sticker list.");
  }
  const stickers: RawTelegramSticker[] = entries.map((entry) => {
    const fileId = entry.file_id;
    const uniqueId = entry.file_unique_id;
    if (typeof fileId !== "string" || !fileId || fileId.length > 512 ||
        typeof uniqueId !== "string" || !uniqueId || uniqueId.length > 96) {
      throw new TransferError("Telegram returned incomplete sticker information.");
    }
    return {
      file_id: fileId,
      file_unique_id: uniqueId,
      emoji: typeof entry.emoji === "string" ? entry.emoji : "",
      is_animated: entry.is_animated === true,
      is_video: entry.is_video === true,
    };
  });
  const rawTitle = typeof result.title === "string" ? result.title.trim() : "";
  return { title: rawTitle || name, stickers };
}

export async function fetchTelegramFileRaw(fileId: string, token = getTelegramToken()): Promise<Buffer> {
  if (!fileId || fileId.length > 512) throw new TransferError("Telegram did not provide a valid sticker file ID.");
  const result = await telegramCall(token, "getFile", { query: { file_id: fileId } });
  const path = record(result) ? result.file_path : undefined;
  if (typeof path !== "string" || !/^[a-zA-Z0-9_./-]+$/.test(path) ||
      path.split("/").some((segment) => segment === "" || segment === "." || segment === "..")) {
    throw new TransferError("Telegram returned an invalid sticker file path.");
  }
  return httpRequest(`${API}/file/bot${token}/${path}`, { limit: 2 * 1024 * 1024 });
}

export async function readTelegram(reference: string): Promise<Pack> {
  let name: string;
  try {
    name = parseTelegramName(reference);
  } catch {
    throw new TransferError("Use a Telegram sticker set short name or t.me/addstickers link.");
  }
  const token = getTelegramToken();
  const result = await telegramCall(token, "getStickerSet", { query: { name } });
  if (!record(result) || !Array.isArray(result.stickers)) throw new TransferError("Telegram did not provide a valid sticker set.");
  const entries = result.stickers;
  if (!entries.length || entries.length > 200 || !entries.every(record)) {
    throw new TransferError("Telegram returned an invalid sticker list.");
  }
  const stickers = [];
  for (let start = 0; start < entries.length; start += DOWNLOAD_CONCURRENCY) {
    const batch = await Promise.all(entries.slice(start, start + DOWNLOAD_CONCURRENCY).map(async (entry, offset) => {
      const data = await download(token, entry);
      const format = entry.is_animated ? "tgs" : entry.is_video ? "webm" :
        data.subarray(0, PNG_SIGNATURE.length).equals(PNG_SIGNATURE) ? "png" : "webp";
      const emoji = entry.emoji;
      return createSticker({ name: `Sticker ${start + offset + 1}`, data, format,
        emojis: typeof emoji === "string" && emoji ? [emoji] : [] });
    }));
    stickers.push(...batch);
  }
  const endpoint = result.sticker_type === "custom_emoji" ? "addemoji" : "addstickers";
  const title = result.title || name;
  if (typeof title !== "string") throw new TransferError("Invalid pack title.");
  return createPack({ title, publisher: "Telegram", stickers, source: `https://t.me/${endpoint}/${name}`,
    cover: await cover(token, result.thumbnail) });
}

type Prepared = { format: "static" | "animated" | "video"; file: MultipartFile };

function staticResult(data: Buffer): Prepared {
  return { format: "static", file: { filename: "sticker.webp", contentType: "image/webp", data } };
}

async function staticFile(sticker: Sticker, data = sticker.data, kind = sticker.format,
  info?: Awaited<ReturnType<typeof imageInfo>>): Promise<Prepared> {
  const unreadable = `'${sticker.name}' is not a readable ${kind.toUpperCase()} file.`;
  try {
    info ??= await imageInfo(data);
  } catch {
    throw new TransferError(unreadable);
  }
  if (info.format !== kind && !(kind === "png" && info.format === "apng")) throw new TransferError(unreadable);
  if (info.animated) {
    throw new TransferError(`'${sticker.name}' is animated ${kind.toUpperCase()}. Telegram needs TGS or WEBM.`);
  }
  try {
    const { width, height } = info;
    const scale = CANVAS / Math.max(width, height);
    const rounded = (value: number) => Math.max(1, value % 1 === 0.5 ? Math.round(value / 2) * 2 : Math.round(value));
    if (kind === "webp" && Math.max(width, height) === CANVAS && data.length <= STATIC_LIMIT) {
      await sharp(data).raw().toBuffer();
      return staticResult(data);
    }
    const image = sharp(data).toColourspace("srgb").ensureAlpha().resize(rounded(width * scale), rounded(height * scale), { fit: "fill" });
    for (const quality of [90, 75, 55]) {
      const output = await image.clone().webp({ quality, effort: 4 }).toBuffer();
      if (output.length <= STATIC_LIMIT) return staticResult(output);
    }
  } catch {
    throw new TransferError(unreadable);
  }
  throw new TransferError(`'${sticker.name}' exceeds Telegram's 512 KiB static sticker limit after resizing.`);
}

function checkTgs(sticker: Sticker) {
  try {
    const raw = gunzipSync(sticker.data, { maxOutputLength: MAX_LOTTIE_JSON });
    const animation: unknown = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(raw));
    if (!record(animation)) throw new Error();
    const number = (value: unknown) => {
      if (typeof value === "number" || typeof value === "boolean") return Number(value);
      if (typeof value !== "string") return NaN;
      const literal = value.trim();
      if (!/^[+-]?(?:[0-9](?:_?[0-9])*(?:\.(?:[0-9](?:_?[0-9])*)?)?|\.[0-9](?:_?[0-9])*)(?:e[+-]?[0-9](?:_?[0-9])*)?$/i.test(literal)) {
        return NaN;
      }
      return Number(literal.replaceAll("_", ""));
    };
    const rate = number(animation.fr);
    const duration = (number(animation.op) - number(animation.ip)) / rate;
    const assets = "assets" in animation ? animation.assets : [];
    if (animation.w !== CANVAS || animation.h !== CANVAS || (rate !== 30 && rate !== 60) ||
        !(duration > 0 && duration <= 3) || !Array.isArray(animation.layers) ||
        !(Array.isArray(assets) || typeof assets === "string" || record(assets)) ||
        (Array.isArray(assets) && assets.some((asset) => record(asset) && "p" in asset))) throw new Error();
  } catch {
    throw new TransferError(`'${sticker.name}' needs a valid 512×512 TGS animation up to 3 seconds.`);
  }
}

async function prepare(sticker: Sticker): Promise<Prepared> {
  const { data, format: kind } = sticker;
  if (kind === "jpeg") return staticFile(sticker);
  if (kind === "webp" || kind === "png") {
    let info;
    try {
      info = await imageInfo(data);
      if (info.format !== kind && !(kind === "png" && info.format === "apng")) throw new Error();
    } catch {
      throw new TransferError(`'${sticker.name}' is not a readable ${kind.toUpperCase()} file.`);
    }
    if (!info.animated) return staticFile(sticker, data, kind, info);
  }
  if (kind === "tgs" || kind === "webm") {
    const limit = kind === "tgs" ? 64 : 256;
    if (data.length > limit * 1024) {
      throw new TransferError(`'${sticker.name}' exceeds Telegram's ${limit} KiB ${kind.toUpperCase()} limit.`);
    }
    if (kind === "tgs") checkTgs(sticker);
    else if (!data.subarray(0, WEBM_SIGNATURE.length).equals(WEBM_SIGNATURE)) {
      throw new TransferError(`'${sticker.name}' is not a valid WEBM file.`);
    }
    return kind === "tgs" ?
      { format: "animated", file: { filename: "sticker.tgs", contentType: "application/x-tgsticker", data } } :
      { format: "video", file: { filename: "sticker.webm", contentType: "video/webm", data } };
  }

  const { frames, durations } = await renderFrames(sticker, { rejectLong: true });
  if (frames.length === 1) {
    const png = await encodeFrames(frames, durations, "PNG", [CANVAS, CANVAS]);
    return staticFile(sticker, png, "png");
  }
  return { format: "video", file: { filename: "sticker.webm", contentType: "video/webm",
    data: await telegramVideo(sticker, frames, durations) } };
}

type InputSticker = { sticker: string; format: Prepared["format"]; emoji_list: string[] };

async function stage(token: string, owner: number, sticker: Sticker, { format, file }: Prepared) {
  const { body, contentType } = multipart({ user_id: String(owner), sticker_format: format }, { sticker: file });
  try {
    const result = await telegramCall(token, "uploadStickerFile", { method: "POST", headers: { "Content-Type": contentType }, data: body });
    if (!record(result) || typeof result.file_id !== "string" || !result.file_id) {
      throw new TransferError("Telegram did not provide the staged sticker file ID.");
    }
    const emojis = [...new Set(sticker.emojis)].slice(0, 20);
    const input: InputSticker = { sticker: result.file_id, format, emoji_list: emojis.length ? emojis : ["🙂"] };
    return { input, id: result.file_unique_id };
  } catch (error) {
    if (!(error instanceof TransferError)) throw error;
    throw new TransferError(`Telegram could not stage '${sticker.name}'. ${error.message}`);
  }
}

async function managedTarget(pack: Pack, target: string) {
  const match = /^([1-9][0-9]{0,15})\/([a-zA-Z][a-zA-Z0-9_]{0,63})$/.exec(target.trim());
  if (!match || Number(match[1]) >= 2 ** 52) {
    throw new TransferError("Use Telegram destination OWNER_ID/SET_SHORT_NAME with a numeric user ID.");
  }
  const owner = Number(match[1]);
  const name = match[2];
  if (name.includes("__")) throw new TransferError("Telegram sticker set short names cannot contain consecutive underscores.");
  if (pack.stickers.length > MAX_STICKERS) {
    throw new TransferError(`A regular Telegram sticker set accepts at most ${MAX_STICKERS} stickers.`);
  }
  const token = getTelegramToken();
  const prepared = [];
  for (const sticker of pack.stickers) prepared.push(await prepare(sticker));
  const identity = await telegramCall(token, "getMe", { method: "GET" });
  const username = record(identity) ? identity.username : undefined;
  if (typeof username !== "string" || !/^[a-zA-Z0-9_]+$/.test(username)) {
    throw new TransferError("Telegram did not identify the bot username.");
  }
  if (!name.toLowerCase().endsWith(`_by_${username.toLowerCase()}`)) {
    throw new TransferError(`The Telegram destination short name must end in _by_${username}.`);
  }
  return { token, owner, name, prepared, common: { user_id: owner, name }, url: `https://t.me/addstickers/${name}`,
    title: [...pack.title.trim()].slice(0, 64).join("") };
}

export async function writeTelegram(pack: Pack, target: string): Promise<string> {
  const { token, owner, name, prepared, common, url, title } = await managedTarget(pack, target);
  const inputs = [];
  for (const [index, sticker] of pack.stickers.entries()) {
    inputs.push((await stage(token, owner, sticker, prepared[index])).input);
  }
  try {
    const result = await telegramCall(token, "createNewStickerSet", {
      method: "POST", payload: { ...common, title, stickers: inputs.slice(0, MAX_INITIAL) },
    });
    if (result !== true) throw new TransferError("Telegram did not confirm the new set.");
  } catch (error) {
    if (!(error instanceof TransferError)) throw error;
    throw new TransferError(`Telegram could not confirm creation of ${url}. Check the link, set name availability, and owner access before retrying. ${error.message}`);
  }
  for (let index = MAX_INITIAL; index < inputs.length; index += 1) {
    try {
      const result = await telegramCall(token, "addStickerToSet", { method: "POST", payload: { ...common, sticker: inputs[index] } });
      if (result !== true) throw new TransferError("Telegram did not confirm the added sticker.");
    } catch (error) {
      if (!(error instanceof TransferError)) throw error;
      throw new TransferError(
        `Telegram created ${url} and confirmed ${index}/${inputs.length} sticker submissions. ` +
        `The result for '${pack.stickers[index].name}' is unconfirmed. Check the set before retrying. ${error.message}`,
      );
    }
  }
  // Telegram can acknowledge a duplicate addition without changing the set.
  let publishedCount: number;
  try {
    const result = await telegramCall(token, "getStickerSet", { query: { name } });
    if (!record(result) || result.sticker_type !== "regular" || !Array.isArray(result.stickers)) {
      throw new TransferError("Telegram did not return a regular sticker set.");
    }
    publishedCount = result.stickers.length;
  } catch (error) {
    if (!(error instanceof TransferError)) throw error;
    throw new TransferError(`Telegram could not verify the sticker count for ${url}. Open the set before retrying. ${error.message}`);
  }
  if (publishedCount !== inputs.length) {
    throw new TransferError(`Telegram reports a sticker count of ${publishedCount} for ${url}. Expected ${inputs.length}. Open the set before retrying.`);
  }
  return url;
}

type CurrentSticker = Record<string, unknown> & { file_id: string };

async function snapshot(token: string, name: string) {
  const result = await telegramCall(token, "getStickerSet", { query: { name } });
  if (!record(result) || result.sticker_type !== "regular") {
    throw new TransferError("The Telegram update target must be an existing regular sticker set.");
  }
  const items = result.stickers;
  if (!Array.isArray(items) || !items.length || items.length > MAX_STICKERS) {
    throw new TransferError("Telegram did not return a valid current sticker list.");
  }
  const entries = new Map<string, CurrentSticker>();
  for (const item of items) {
    if (!record(item)) throw new TransferError("Telegram did not return a valid current sticker.");
    const { file_unique_id: key, file_id: fileId } = item;
    if (typeof key !== "string" || !key || typeof fileId !== "string" || !fileId) {
      throw new TransferError("Telegram did not identify a sticker in the target set.");
    }
    if (entries.has(key)) throw new TransferError("The Telegram target has duplicate sticker identities.");
    entries.set(key, { ...item, file_id: fileId });
  }
  return { title: result.title, entries };
}

function artworkHash(data: Uint8Array): string {
  return crypto.createHash("sha256").update(data).digest("hex");
}

export async function updateTelegram(pack: Pack, target: string): Promise<string> {
  const { token, owner, name, prepared, common, url, title } = await managedTarget(pack, target);
  const { entries: original } = await snapshot(token, name);
  let desired = new Map<string, InputSticker>();
  const artwork = new Map<string, string>();
  for (const [index, sticker] of pack.stickers.entries()) {
    const file = prepared[index];
    const { input, id } = await stage(token, owner, sticker, file);
    if (typeof id !== "string" || !id) throw new TransferError("Telegram did not supply a stable identity for a staged sticker.");
    if (desired.has(id)) throw new TransferError("This collection contains duplicate sticker identities.");
    desired.set(id, input);
    artwork.set(id, artworkHash(file.file.data));
  }
  if (new Set(artwork.values()).size !== desired.size) throw new TransferError("This collection contains duplicate sticker artwork.");
  if ([...desired.keys()].some((id) => !original.has(id)) && [...original.keys()].some((id) => !desired.has(id))) {
    const originalArtwork = new Map<string, string>();
    for (const [id, item] of original) {
      if (desired.has(id)) continue;
      const digest = artworkHash(await download(token, item));
      if (!originalArtwork.has(digest)) originalArtwork.set(digest, id);
    }
    desired = new Map([...desired].map(([id, input]) =>
      [original.has(id) ? id : originalArtwork.get(artwork.get(id)!) ?? id, input]));
  }

  const missing = [...desired.keys()].filter((id) => !original.has(id));
  const obsolete = [...original.keys()].filter((id) => !desired.has(id));
  const additions = Math.min(missing.length, MAX_STICKERS - original.size);
  let completed = 0;
  async function mutate(action: string, payload: Record<string, unknown>) {
    if (await telegramCall(token, action, { method: "POST", payload }) !== true) {
      throw new TransferError(`Telegram did not confirm ${action}.`);
    }
    completed += 1;
  }

  try {
    const starting = [...(await snapshot(token, name)).entries];
    if (starting.length !== original.size || [...original].some(([id, entry], index) =>
      starting[index][0] !== id || starting[index][1].file_id !== entry.file_id)) {
      throw new TransferError("The Telegram set changed while staging the update.");
    }
    for (const id of missing.slice(0, additions)) {
      await mutate("addStickerToSet", { ...common, sticker: desired.get(id)! });
    }
    const replacements = missing.slice(additions);
    for (const [index, id] of replacements.entries()) {
      await mutate("replaceStickerInSet", { ...common, old_sticker: original.get(obsolete[index])!.file_id, sticker: desired.get(id)! });
    }
    const { title: currentTitle, entries: current } = await snapshot(token, name);
    const expected = new Set(original.keys());
    for (const id of obsolete.slice(0, replacements.length)) expected.delete(id);
    for (const id of missing) expected.add(id);
    if (current.size !== expected.size || [...current.keys()].some((id) => !expected.has(id)) ||
        [...desired.keys()].some((id) => !current.has(id))) {
      throw new TransferError("Telegram did not confirm the expected sticker membership.");
    }
    for (const [id, entry] of current) {
      if (!desired.has(id)) {
        await mutate("deleteStickerFromSet", { sticker: entry.file_id });
        current.delete(id);
      }
    }
    const order = [...current.keys()];
    for (const [position, [id, input]] of [...desired].entries()) {
      const sticker = current.get(id)!.file_id;
      if (order[position] !== id) {
        await mutate("setStickerPositionInSet", { sticker, position });
        order.splice(position, 0, order.splice(order.indexOf(id), 1)[0]);
      }
      // getStickerSet only exposes one associated emoji.
      if (original.has(id)) await mutate("setStickerEmojiList", { sticker, emoji_list: input.emoji_list });
    }
    if (currentTitle !== title) await mutate("setStickerSetTitle", { name, title });
    const final = await snapshot(token, name);
    const finalOrder = [...final.entries.keys()];
    if (final.title !== title || finalOrder.length !== desired.size ||
        [...desired.keys()].some((id, index) => finalOrder[index] !== id)) {
      throw new TransferError("Telegram did not confirm the final sticker order and title.");
    }
  } catch (error) {
    if (!(error instanceof TransferError)) throw error;
    throw new TransferError(`Telegram confirmed ${completed} edits to ${url}. ${error.message} Recheck the set before retrying.`);
  }
  return url;
}
