import sharp from "sharp";
import { httpRequest, jsonRequest, multipart } from "../http.ts";
import type { MultipartFile } from "../http.ts";
import { encodeFrames, imageInfo, renderFrames } from "../media.ts";
import { createPack, createSticker, MAX_PACK_BYTES, MAX_STICKERS, TransferError } from "../model.ts";
import type { Pack, Sticker, StickerFormat } from "../model.ts";

const API = "https://discord.com/api/v10";
const CDN = "https://cdn.discordapp.com/stickers";
const MEDIA = "https://media.discordapp.net/stickers";
const SNOWFLAKE = "[1-9][0-9]{0,19}";
const ID = new RegExp(`^${SNOWFLAKE}$`);
const REFERENCE = new RegExp(`^(${SNOWFLAKE})(?:/(${SNOWFLAKE}(?:,${SNOWFLAKE})*))?$`);
const FORMATS = new Map<number, StickerFormat>([[1, "png"], [2, "apng"], [3, "lottie"], [4, "gif"]]);
const UPLOAD_LIMIT = 512 * 1024;
const CANVAS = 320;
const CAPACITIES = new Map([[0, 5], [1, 15], [2, 30], [3, 60]]);

function record(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function headers() {
  const token = (process.env.DISCORD_BOT_TOKEN ?? "").trim();
  if (!/^[a-zA-Z0-9_.-]+$/.test(token)) {
    throw new TransferError("Set DISCORD_BOT_TOKEN to the token from the Discord Developer Portal.");
  }
  return {
    Authorization: `Bot ${token}`,
    "User-Agent": "DiscordBot (https://discord.com, 1.0) StickerFiesta/1.0",
  };
}

type Guild = Record<string, unknown> & { name: string };
type Entry = Record<string, unknown> & { id: string | number; name: string };

async function guildAndStickers(guildId: string, auth: Record<string, string>) {
  const url = `${API}/guilds/${guildId}`;
  const guild = await jsonRequest(url, { headers: auth });
  const entries = await jsonRequest(url + "/stickers", { headers: auth });
  if (!record(guild) || typeof guild.name !== "string") {
    throw new TransferError("Discord did not return valid guild information.");
  }
  if (!Array.isArray(entries) || !entries.every((entry): entry is Entry =>
    record(entry) && (typeof entry.id === "string" || typeof entry.id === "number") &&
    ID.test(String(entry.id)) && typeof entry.name === "string")) {
    throw new TransferError("Discord did not return a valid guild sticker list.");
  }
  return { guild: guild as Guild, entries };
}

const EMOJI_NAMES = new Map([
  ["GRINNING FACE", "😀"], ["SMILING FACE WITH OPEN MOUTH", "😃"],
  ["SMILING FACE WITH OPEN MOUTH AND SMILING EYES", "😄"], ["SMILING FACE WITH SMILING EYES", "😊"],
  ["WHITE SMILING FACE", "☺"], ["SLIGHTLY SMILING FACE", "🙂"], ["FACE WITH TEARS OF JOY", "😂"],
  ["SMILING FACE WITH HEART-SHAPED EYES", "😍"], ["CAT FACE", "🐱"], ["SMILING CAT FACE WITH OPEN MOUTH", "😺"],
  ["DOG FACE", "🐶"], ["THUMBS UP SIGN", "👍"], ["THUMBS DOWN SIGN", "👎"],
  ["HEAVY BLACK HEART", "❤"], ["BLACK HEART SUIT", "♥"], ["FIRE", "🔥"], ["ROCKET", "🚀"],
  ["PARTY POPPER", "🎉"], ["SPARKLES", "✨"], ["WAVING HAND SIGN", "👋"], ["PILE OF POO", "💩"],
]);

function emojiTags(tags: unknown): string[] {
  if (typeof tags !== "string") return [];
  const emojis = new Set<string>();
  for (const raw of tags.split(",")) {
    const tag = raw.trim();
    const emoji = EMOJI_NAMES.get(tag.replace(/^:+|:+$/g, "").replaceAll("_", " ").toUpperCase()) ?? tag;
    if ([...emoji].length <= 32 && /[\p{So}\u20e3]/u.test(emoji)) emojis.add(emoji);
    if (emojis.size === 32) break;
  }
  return [...emojis];
}

export async function readDiscord(reference: string): Promise<Pack> {
  const match = REFERENCE.exec(reference.trim());
  if (!match) throw new TransferError("Use the numeric Discord server ID or SERVER_ID/STICKER_ID[,STICKER_ID].");
  const [, guildId, selection] = match;
  const result = await guildAndStickers(guildId, headers());
  let { entries } = result;
  if (selection) {
    const ids = [...new Set(selection.split(","))];
    const catalog = new Map(entries.map((entry) => [String(entry.id), entry]));
    const missing = ids.filter((id) => !catalog.has(id));
    if (missing.length) throw new TransferError(`Discord guild ${guildId} has no stickers with ID ${missing.join(", ")}.`);
    entries = ids.map((id) => catalog.get(id)!);
  }

  if (!entries.length) throw new TransferError("The Discord server has no custom stickers.");
  if (entries.length > MAX_STICKERS) throw new TransferError("A collection must contain between 1 and 500 stickers.");
  const stickers: Sticker[] = [];
  let size = 0;
  for (const entry of entries) {
    const format = typeof entry.format_type === "number" ? FORMATS.get(entry.format_type) : undefined;
    if (!format) throw new TransferError(`Discord sticker '${entry.name}' has an unsupported file format.`);
    const url = format === "gif" ? `${MEDIA}/${entry.id}.gif` : `${CDN}/${entry.id}.${format === "lottie" ? "json" : "png"}`;
    const data = await httpRequest(url, { limit: UPLOAD_LIMIT });
    size += data.length;
    if (size > MAX_PACK_BYTES) throw new TransferError("The collection exceeds 128 MiB.");
    const description = entry.description || "";
    if (typeof description !== "string") throw new TransferError("Invalid sticker description.");
    stickers.push(createSticker({ name: entry.name, data, format, emojis: emojiTags(entry.tags), description }));
  }
  return createPack({ title: result.guild.name, publisher: "Discord", stickers, source: `https://discord.com/channels/${guildId}` });
}

function lottieFile(sticker: Sticker): MultipartFile {
  if (sticker.data.length > UPLOAD_LIMIT) {
    throw new TransferError(`'${sticker.name}' exceeds Discord's 512 KiB sticker limit.`);
  }
  try {
    const document: unknown = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(sticker.data));
    if (!record(document)) throw new Error();
    const number = (value: unknown) => {
      if (typeof value === "number" || typeof value === "boolean") return Number(value);
      if (typeof value !== "string") return NaN;
      const literal = value.trim();
      if (!/^[+-]?(?:[0-9](?:_?[0-9])*(?:\.(?:[0-9](?:_?[0-9])*)?)?|\.[0-9](?:_?[0-9])*)(?:e[+-]?[0-9](?:_?[0-9])*)?$/i.test(literal)) {
        return NaN;
      }
      return Number(literal.replaceAll("_", ""));
    };
    const fps = number(document.fr);
    const duration = (number(document.op) - number(document.ip)) / fps;
    const assets = "assets" in document ? document.assets : [];
    if (document.w !== CANVAS || document.h !== CANVAS || !Number.isFinite(fps) || fps <= 0 ||
        !(duration > 0 && duration <= 5) || !Array.isArray(document.layers) ||
        !(Array.isArray(assets) || typeof assets === "string" || record(assets)) ||
        (Array.isArray(assets) && assets.some((asset) => record(asset) && "p" in asset))) throw new Error();
  } catch {
    throw new TransferError(`'${sticker.name}' must be a self-contained 320×320 Lottie animation up to 5 seconds.`);
  }
  return { filename: "sticker.json", contentType: "application/json", data: sticker.data };
}

function apngDurations(data: Buffer): number[] {
  const durations = [];
  for (let offset = 8; offset + 12 <= data.length;) {
    const length = data.readUInt32BE(offset);
    const end = offset + length + 12;
    if (end > data.length) break;
    if (length === 26 && data.toString("ascii", offset + 4, offset + 8) === "fcTL") {
      const numerator = data.readUInt16BE(offset + 28);
      const denominator = data.readUInt16BE(offset + 30) || 100;
      durations.push(1000 * numerator / denominator);
    }
    offset = end;
  }
  return durations;
}

function checkDuration(sticker: Sticker, durations: number[]) {
  if (durations.reduce((sum, duration) => sum + duration, 0) > 5000) {
    throw new TransferError(`'${sticker.name}' exceeds Discord's 5-second animation limit.`);
  }
}

function pngFile(data: Buffer): MultipartFile {
  return { filename: "sticker.png", contentType: "image/png", data };
}

async function rasterizedFile(sticker: Sticker): Promise<MultipartFile> {
  const { frames, durations } = await renderFrames(sticker, { rejectLong: true });
  if (frames.length > 1) checkDuration(sticker, durations);
  const data = await encodeFrames(frames, durations, "PNG", [CANVAS, CANVAS]);
  if (data.length > UPLOAD_LIMIT) {
    throw new TransferError(`'${sticker.name}' exceeds Discord's 512 KiB sticker limit after conversion.`);
  }
  return pngFile(data);
}

async function uploadFile(sticker: Sticker): Promise<MultipartFile> {
  const { format: kind, data } = sticker;
  if (kind === "lottie") return lottieFile(sticker);
  if (kind === "tgs" || kind === "webm" || kind === "was") return rasterizedFile(sticker);

  let info: Awaited<ReturnType<typeof imageInfo>>;
  try {
    info = await imageInfo(data);
    if (info.format !== kind && !([kind, info.format].every((format) => format === "png" || format === "apng"))) {
      throw new Error();
    }
  } catch {
    throw new TransferError(`'${sticker.name}' is not a readable ${kind.toUpperCase()} file.`);
  }
  if ((kind === "apng" || kind === "gif") && info.width === CANVAS && info.height === CANVAS && data.length <= UPLOAD_LIMIT) {
    const durations = kind === "apng" ? apngDurations(data) : (await sharp(data, { animated: true }).metadata()).delay ?? [];
    checkDuration(sticker, durations.map((duration) => Math.max(10, duration)));
    // Decode each frame before passing through an animation unchanged.
    await renderFrames(sticker);
    return kind === "gif" ? { filename: "sticker.gif", contentType: "image/gif", data } : pngFile(data);
  }
  if (info.animated) return rasterizedFile(sticker);
  const { frames, durations } = await renderFrames(sticker);
  const resized = await encodeFrames(frames, durations, "PNG", [CANVAS, CANVAS]);
  if (resized.length > UPLOAD_LIMIT) {
    throw new TransferError(`'${sticker.name}' exceeds Discord's 512 KiB sticker limit after resizing.`);
  }
  return pngFile(resized);
}

function fold(value: string): string {
  // Fold code points independently so the final-sigma rule does not change the key.
  return [...value].map((character) => character === "ı" ? character :
    character === "ẞ" ? "ss" : character.toUpperCase().toLowerCase()).join("");
}

function truncate(value: string, length: number): string {
  return [...value].slice(0, length).join("");
}

async function prepare(pack: Pack) {
  const names = new Set<string>();
  const uploads: { fields: Record<string, string>; file: MultipartFile }[] = [];
  for (const [index, sticker] of pack.stickers.entries()) {
    let base = truncate(sticker.name, 30).trim();
    if ([...base].length < 2) base = `Sticker ${index + 1}`;
    let name = base;
    for (let counter = 2; names.has(fold(name)); counter += 1) {
      const suffix = ` ${counter}`;
      name = truncate(base, 30 - suffix.length).trimEnd() + suffix;
    }
    names.add(fold(name));
    const description = truncate(sticker.description, 100).trim();
    const fields = { name, description: [...description].length >= 2 ? description : "", tags: sticker.emojis[0] ?? "smile" };
    uploads.push({ fields, file: await uploadFile(sticker) });
  }
  return uploads;
}

export async function writeDiscord(pack: Pack, target: string): Promise<string> {
  const guildId = target.trim();
  if (!ID.test(guildId)) throw new TransferError("Use the numeric Discord server ID as the destination.");
  const auth = headers();
  const uploads = await prepare(pack);
  const { guild, entries } = await guildAndStickers(guildId, auth);
  const existing = new Set(entries.map((entry) => fold(entry.name)));
  const conflicts = uploads.map(({ fields }) => fields.name).filter((name) => existing.has(fold(name)));
  if (conflicts.length) {
    throw new TransferError(`Discord guild ${guildId} already has matching sticker names (${conflicts.join(", ")}).`);
  }
  const features = "features" in guild ? guild.features : [];
  const tier = "premium_tier" in guild ? guild.premium_tier : 0;
  if (!Array.isArray(features) || typeof tier !== "number" || !Number.isInteger(tier)) {
    throw new TransferError("Discord did not return valid guild features or boost tier.");
  }
  if (uploads.some(({ file }) => file.filename.endsWith(".json")) &&
      !features.includes("VERIFIED") && !features.includes("PARTNERED")) {
    throw new TransferError("Discord permits Lottie sticker uploads only for Verified or Partnered servers.");
  }
  const capacity = CAPACITIES.get(tier);
  if (capacity !== undefined && !features.includes("MORE_STICKERS")) {
    const slots = Math.max(0, capacity - entries.length);
    if (uploads.length > slots) {
      throw new TransferError(`Discord guild ${guildId} has ${slots} sticker slots free for ${uploads.length} stickers.`);
    }
  }

  const created: string[] = [];
  for (const { fields, file } of uploads) {
    const { body, contentType } = multipart(fields, { file });
    const { name } = fields;
    try {
      const result = await jsonRequest(`${API}/guilds/${guildId}/stickers`, {
        method: "POST", headers: { ...auth, "Content-Type": contentType }, data: body,
      });
      if (!record(result) || !result.id) throw new TransferError("Discord did not confirm the created sticker.");
    } catch (error) {
      if (!(error instanceof TransferError)) throw error;
      throw new TransferError(
        `Discord guild ${guildId} confirmed ${created.length}/${uploads.length} stickers (${created.join(", ") || "none"}). ` +
        `The result for '${name}' is unconfirmed. Check the guild before retrying. ${error.message}`,
      );
    }
    created.push(name);
  }
  return `https://discord.com/channels/${guildId}`;
}
