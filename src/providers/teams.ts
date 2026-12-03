import { httpRequest, jsonRequest } from "../http.ts";
import { encodeFrames, rasterFormat, renderFrames } from "../media.ts";
import { createPack, createSticker, MAX_PACK_BYTES, MAX_STICKERS, TransferError } from "../model.ts";
import type { Pack, Sticker } from "../model.ts";
import { interruptedPublication } from "./publish-error.ts";
import { isRecord } from "./whatsapp.ts";

const API = "https://graph.microsoft.com/beta/teamwork/messaging/customEmojis";

function authorization(): Record<string, string> {
  const token = process.env.TEAMS_GRAPH_ACCESS_TOKEN?.trim();
  if (!token) throw new TransferError("Set TEAMS_GRAPH_ACCESS_TOKEN for the Microsoft Graph beta tenant.");
  return { Authorization: `Bearer ${token}` };
}

export async function readTeams(reference: string): Promise<Pack> {
  const names = [...new Set(reference.split(",").map((name) => name.trim()))];
  if (!names.length || names.length > MAX_STICKERS || names.some((name) => !/^[A-Za-z0-9_-]{1,64}$/.test(name))) {
    throw new TransferError("Enter 1–500 comma-separated Teams custom emoji names.");
  }
  const headers = authorization();
  const stickers: Sticker[] = [];
  let total = 0;
  for (const name of names) {
    const data = await httpRequest(`${API}/${encodeURIComponent(name)}/$value`, { headers });
    total += data.length;
    if (total > MAX_PACK_BYTES) throw new TransferError("The Teams emoji selection exceeds 128 MiB.");
    const format = await rasterFormat(data);
    if (format !== "png" && format !== "gif") throw new TransferError("Microsoft Graph returned an unsupported custom emoji format.");
    stickers.push(createSticker({ name, data, format }));
  }
  return createPack({ title: "Teams custom emoji", publisher: "Microsoft Teams", stickers, source: "teams-api" });
}

export async function writeTeams(pack: Pack, target: string): Promise<string> {
  if (!/^[A-Za-z0-9_-]{1,48}$/.test(target)) {
    throw new TransferError("Supply a Teams emoji name prefix of 1–48 letters, digits, hyphens or underscores.");
  }
  const headers = authorization();
  const payloads = [];
  for (const [index, sticker] of pack.stickers.entries()) {
    const { frames, durations } = await renderFrames(sticker);
    const format = frames.length > 1 ? "GIF" : "PNG";
    const data = await encodeFrames(frames, durations, format, [128, 128]);
    if (data.length >= 256_000) throw new TransferError(`${sticker.name} exceeds 256 KB after preparing it for Teams.`);
    payloads.push({
      displayName: `${target}_${String(index + 1).padStart(3, "0")}`,
      contentBytes: data.toString("base64"), contentType: `image/${format.toLowerCase()}`,
    });
  }
  for (const [index, payload] of payloads.entries()) {
    try {
      const result = await jsonRequest(API, { method: "POST", headers, payload });
      if (!isRecord(result) || result.displayName !== payload.displayName) {
        throw new TransferError("Microsoft Graph did not confirm the uploaded emoji.");
      }
    } catch (error) {
      interruptedPublication(error, {
        provider: "Teams", confirmed: index, total: payloads.length, item: payload.displayName, destination: "Teams tenant",
      });
    }
  }
  return `Uploaded ${payloads.length} custom emoji to Teams with prefix ${target}.`;
}
