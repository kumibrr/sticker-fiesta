import { setTimeout } from "node:timers/promises";
import { HTTPStatusError, httpRequest, jsonRequest, splitHttps } from "../http.ts";
import { rasterFormat } from "../media.ts";
import { createPack, createSticker, MAX_PACK_BYTES, MAX_STICKERS, TransferError } from "../model.ts";
import type { Pack, Sticker } from "../model.ts";
import { preparedArtwork } from "../receivers.ts";
import { interruptedPublication } from "./publish-error.ts";
import { isRecord } from "./whatsapp.ts";

const NAME = /^[a-zA-Z0-9_+\-]{1,100}$/;
const EMOJI_HOSTS = new Set(["emoji.slack-edge.com", "my.slack.com"]);

export async function readSlack(reference: string): Promise<Pack> {
  const token = process.env.SLACK_BOT_TOKEN?.trim();
  if (!token) throw new TransferError("Set SLACK_BOT_TOKEN to a token with emoji:read.");
  const reply = await jsonRequest("https://slack.com/api/emoji.list", { headers: { Authorization: `Bearer ${token}` } });
  if (!isRecord(reply) || reply.ok !== true || !isRecord(reply.emoji)) {
    throw new TransferError("Slack could not list workspace emoji. Check the token and emoji:read scope.");
  }
  const emoji = reply.emoji;
  const names = reference.trim() === "all"
    ? Object.keys(emoji).filter((name) => typeof emoji[name] === "string" && !emoji[name].startsWith("alias:")).sort()
    : [...new Set(reference.split(",").map((name) => name.trim()))];
  if (!names.length || names.length > MAX_STICKERS) throw new TransferError("Choose 1–500 Slack custom emoji by name.");
  const stickers: Sticker[] = [];
  let total = 0;
  for (const name of names) {
    if (!NAME.test(name) || !Object.hasOwn(emoji, name)) {
      throw new TransferError("One of the selected Slack emoji names could not be found.");
    }
    let url = emoji[name];
    const resolved = new Set([name]);
    while (typeof url === "string" && url.startsWith("alias:")) {
      const alias = url.slice(6);
      if (resolved.has(alias)) throw new TransferError("Slack returned a circular emoji alias.");
      resolved.add(alias);
      url = Object.hasOwn(emoji, alias) ? emoji[alias] : undefined;
    }
    if (typeof url !== "string") throw new TransferError("A Slack emoji alias could not be resolved to workspace artwork.");
    const parsed = splitHttps(url);
    if (!EMOJI_HOSTS.has(parsed.host) || (parsed.host === "my.slack.com" && !parsed.pathname.startsWith("/emoji/"))) {
      throw new TransferError("Slack did not return a supported emoji CDN address.");
    }
    const data = await httpRequest(url, { followRedirects: true, redirectHosts: EMOJI_HOSTS });
    total += data.length;
    if (total > MAX_PACK_BYTES) throw new TransferError("The Slack emoji selection exceeds 128 MiB.");
    stickers.push(createSticker({ name, data, format: await rasterFormat(data) }));
  }
  return createPack({ title: "Slack custom emoji", publisher: "Slack workspace", stickers, source: "slack" });
}

async function addEmoji(token: string, name: string, url: string): Promise<void> {
  for (let attempt = 1; ; attempt += 1) {
    try {
      const reply = await jsonRequest("https://slack.com/api/admin.emoji.add", {
        headers: { Authorization: `Bearer ${token}` }, query: { name, url },
      });
      if (!isRecord(reply) || reply.ok !== true) {
        const reason = isRecord(reply) && typeof reply.error === "string" && /^[a-z_]{1,80}$/.test(reply.error)
          ? reply.error : "unknown error";
        throw new TransferError(`Slack rejected ${name} (${reason}).`);
      }
      return;
    } catch (error) {
      if (!(error instanceof HTTPStatusError) || error.status !== 429 || attempt === 3 ||
          error.retryAfter === null || error.retryAfter > 300) throw error;
      await setTimeout(Math.max(1, error.retryAfter) * 1000);
    }
  }
}

export async function writeSlack(pack: Pack, target: string): Promise<string> {
  const token = process.env.SLACK_ADMIN_TOKEN?.trim();
  if (!token) throw new TransferError("Set SLACK_ADMIN_TOKEN to an Enterprise org user token with admin.teams:write.");
  const parsed = splitHttps(target);
  if (target.includes("?") || target.includes("#")) {
    throw new TransferError("Supply a public HTTPS directory URL without a query string or fragment for Slack artwork.");
  }
  const base = parsed.href.replace(/\/+$/, "") + "/";
  const prefix = pack.title.toLowerCase().replace(/[^a-z0-9]+/g, "_").replace(/^_+|_+$/g, "").slice(0, 40) || "sticker_fiesta";
  const uploads: { name: string; url: string }[] = [];
  for await (const { sticker, name, data: artwork } of await preparedArtwork(pack, "slack")) {
    const url = base + name;
    const hosted = await httpRequest(url, { limit: 128_000, publicNetwork: true });
    if (!hosted.equals(artwork)) {
      throw new TransferError(`Hosted Slack artwork for ${sticker.name} does not match the prepared file.`);
    }
    uploads.push({ name: `${prefix}_${String(uploads.length + 1).padStart(3, "0")}`, url });
  }
  for (const [index, { name, url }] of uploads.entries()) {
    try {
      await addEmoji(token, name, url);
    } catch (error) {
      interruptedPublication(error, {
        provider: "Slack", confirmed: index, total: uploads.length, item: name, destination: "Slack organization",
      });
    }
  }
  return `Published ${uploads.length} custom emoji to Slack with prefix ${prefix}.`;
}
