import { createHash } from "node:crypto";
import { constants } from "node:fs";
import { open } from "node:fs/promises";
import { homedir } from "node:os";
import { join } from "node:path";
import { httpRequest, jsonRequest, splitHttps } from "../http.ts";
import { rasterFormat } from "../media.ts";
import { createPack, createSticker, MAX_PACK_BYTES, MAX_STICKERS, TransferError } from "../model.ts";
import type { Pack, Sticker } from "../model.ts";
import { catalog, identifyPublicPack, isRecord, MEDIA_TYPES, packFromCatalog, parseWhatsappLink } from "./whatsapp.ts";
import { inboundMessages, safeEqual } from "./whatsapp-webhook.ts";
import type { InboundMessage } from "./whatsapp-webhook.ts";

export function expandHome(path: string): string {
  return path === "~" ? homedir() : path.startsWith("~/") ? join(homedir(), path.slice(2)) : path;
}

export async function readAtMost(path: string, limit: number): Promise<Buffer> {
  const file = await open(path, constants.O_RDONLY | constants.O_NONBLOCK);
  try {
    if (!(await file.stat()).isFile()) throw new TransferError("Select a regular file.");
    const buffer = Buffer.allocUnsafe(limit);
    let offset = 0;
    while (offset < limit) {
      const { bytesRead } = await file.read(buffer, offset, limit - offset, null);
      if (!bytesRead) break;
      offset += bytesRead;
    }
    return offset === buffer.length ? buffer : Buffer.from(buffer.subarray(0, offset));
  } finally {
    await file.close();
  }
}

export async function downloadBusinessMedia(
  sticker: Record<string, unknown>,
  options: { phoneNumberId?: string; token?: string; version?: string } = {},
): Promise<{ data: Buffer; format: "webp" | "was" }> {
  const token = options.token ?? process.env.WHATSAPP_ACCESS_TOKEN?.trim();
  if (!token) throw new TransferError("Set WHATSAPP_ACCESS_TOKEN with access to the receiving business number.");
  const id = sticker.id;
  if (typeof id !== "string" || !/^[0-9]{1,30}$/.test(id)) throw new TransferError("Invalid WhatsApp Business media ID.");
  const version = options.version ?? process.env.WHATSAPP_GRAPH_API_VERSION ?? "v27.0";
  if (!/^v[0-9]{1,3}\.0$/.test(version)) throw new TransferError("Set a valid WHATSAPP_GRAPH_API_VERSION.");
  const headers = { Authorization: `Bearer ${token}` };
  const metadata = await jsonRequest(`https://graph.facebook.com/${version}/${id}`, {
    headers, query: options.phoneNumberId ? { phone_number_id: options.phoneNumberId } : undefined,
  });
  if (!isRecord(metadata) || typeof metadata.url !== "string") {
    throw new TransferError("Meta did not return a sticker media URL.");
  }
  if (splitHttps(metadata.url).host !== "lookaside.fbsbx.com" || !/^https:\/\/lookaside\.fbsbx\.com(?:[/?#]|$)/.test(metadata.url)) {
    throw new TransferError("Meta did not return a supported sticker media host.");
  }
  const data = await httpRequest(metadata.url, { headers });
  const remoteHash = metadata.sha256 || sticker.sha256;
  if (remoteHash != null) {
    const expected = createHash("sha256").update(data).digest();
    if (typeof remoteHash !== "string" || !(
      safeEqual(remoteHash.toLowerCase(), expected.toString("hex")) ||
      safeEqual(remoteHash.replace(/=+$/, ""), expected.toString("base64").replace(/=+$/, ""))
    )) throw new TransferError("The WhatsApp Business sticker did not match its media hash.");
  }
  const mime = metadata.mime_type || sticker.mime_type;
  if (typeof mime !== "string" || !Object.hasOwn(MEDIA_TYPES, mime)) {
    throw new TransferError("The WhatsApp Business attachment is not a supported sticker.");
  }
  const format = MEDIA_TYPES[mime];
  if (format === "webp" && await rasterFormat(data) !== "webp") {
    throw new TransferError("The WhatsApp Business attachment is not a WebP sticker.");
  }
  return { data, format };
}

async function messages(reference: string): Promise<InboundMessage[]> {
  if (reference.startsWith("media:")) return [{ type: "sticker", sticker: { id: reference.slice(6) } }];
  try {
    const data = await readAtMost(expandHome(reference), 1024 * 1024 + 1);
    if (data.length > 1024 * 1024) throw new TransferError("The WhatsApp webhook file exceeds 1 MiB.");
    const payload: unknown = JSON.parse(data.toString("utf8"));
    if (!isRecord(payload) || payload.object !== "whatsapp_business_account") {
      throw new TransferError("Select a WhatsApp Business webhook payload.");
    }
    return inboundMessages(data);
  } catch (error) {
    if (error instanceof TransferError) throw error;
    throw new TransferError("Could not read the WhatsApp Business webhook file.");
  }
}

export async function readWhatsappBusiness(reference: string): Promise<Pack> {
  const links = new Set<string>();
  const selections: { sticker: Record<string, unknown>; phoneNumberId?: string }[] = [];
  const senders = new Set<unknown>();
  for (const message of await messages(reference)) {
    if (message.type === "text" && isRecord(message.text) && typeof message.text.body === "string") {
      try { links.add(parseWhatsappLink(message.text.body.trim())); } catch { continue; }
    } else if (message.type === "sticker") {
      senders.add(message.from);
      if (isRecord(message.sticker)) selections.push({ sticker: message.sticker, phoneNumberId: message.phoneNumberId });
    }
  }
  if (links.size) {
    if (links.size !== 1 || selections.length) {
      throw new TransferError("Select webhook messages for one pack link or one set of stickers.");
    }
    return packFromCatalog(await catalog([...links][0]));
  }
  if (!selections.length || selections.length > MAX_STICKERS) {
    throw new TransferError("The webhook needs one public pack link or between 1 and 500 stickers.");
  }
  if (senders.size > 1) throw new TransferError("Select sticker messages from just one sender.");
  let total = 0;
  const stickers: Sticker[] = [];
  for (const { sticker, phoneNumberId } of selections) {
    const { data, format } = await downloadBusinessMedia(sticker, { phoneNumberId });
    total += data.length;
    if (total > MAX_PACK_BYTES) throw new TransferError("The WhatsApp Business sticker batch exceeds 128 MiB.");
    if (selections.length === 1) {
      const matched = await identifyPublicPack(data, format);
      if (matched) return matched;
    }
    stickers.push(createSticker({ name: `Sticker ${stickers.length + 1}`, data, format }));
  }
  return createPack({ title: "WhatsApp Business stickers", stickers, source: "whatsapp-business" });
}
