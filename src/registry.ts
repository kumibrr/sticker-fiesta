import { createHash } from "node:crypto";
import { readArchive, readLineArchive, writePortableZip } from "./archives.ts";
import { TransferError, createPack } from "./model.ts";
import type { Pack } from "./model.ts";
import {
  artworkInstructions, whatsappArchiveVariant, writeAssets, writeImessage, writeLine, writeLineAnimated, writeMobile, writeSignal, writeWhatsapp,
} from "./receivers.ts";
import { deliver, digest } from "./transfer.ts";
import type { Delivery } from "./transfer.ts";
import { readTelegram, updateTelegram, writeTelegram } from "./providers/telegram.ts";
import { DISCORD_SERVER_LINK, normalizeDiscordReference, readDiscord, writeDiscord } from "./providers/discord.ts";
import { readSignal } from "./providers/signal.ts";
import { readMatrix, writeMatrix } from "./providers/matrix.ts";
import { readWhatsapp, WHATSAPP_PACK_LINK } from "./providers/whatsapp.ts";
import { readWhatsappBusiness } from "./providers/whatsapp-business.ts";
import { readWhatsappDesktop } from "./providers/whatsapp-desktop.ts";
import { readSlack, writeSlack } from "./providers/slack.ts";
import { readTeams, writeTeams } from "./providers/teams.ts";
import { writeGiphy } from "./providers/giphy.ts";

interface Provider {
  source: string;
  destination: string;
  read: (reference: string, options?: { selection?: string }) => Pack | Promise<Pack>;
  write?: Parameters<typeof deliver>[3];
  publish?: (pack: Pack, target: string) => string | Promise<string>;
}

function provider(source: string, destination: string, read: Provider["read"],
  write?: Provider["write"], publish?: Provider["publish"]): Provider {
  return { source, destination, read, write, publish };
}

function localHandoff(profile: Parameters<typeof writeAssets>[2], label: string): Provider {
  return provider("Local artwork or creator archive", label, readArchive,
    (pack, directory) => writeAssets(pack, directory, profile));
}

export const PROVIDERS: Readonly<Record<string, Provider | undefined>> = Object.freeze(Object.assign(Object.create(null) as Record<string, Provider>, {
  files: provider("Local folder, image or pack archive", "Portable ZIP", readArchive, writePortableZip),
  mobile: provider("Use the original provider or archive", "Sticker Fiesta Android and iOS pack file", readArchive,
    (pack, directory) => writeMobile(pack, directory, { identity: "" })),
  telegram: provider("Bot API sticker set", "Bot API new regular set", readTelegram, undefined, writeTelegram),
  "telegram-update": provider("Bot API sticker set", "Update an existing bot-managed regular set", readTelegram, undefined, updateTelegram),
  whatsapp: provider("Catalog link, creator archive or chat export", "WhatsApp .wastickers pack(s)", readWhatsapp, writeWhatsapp),
  "whatsapp-business": provider("Received webhook JSON or media ID", "Unavailable", readWhatsappBusiness),
  "whatsapp-desktop": provider("Selected WhatsApp for macOS snapshot pack", "Unavailable", readWhatsappDesktop),
  discord: provider("Server sticker API", "Server stickers, uploaded individually", readDiscord, undefined, writeDiscord),
  signal: provider("Signal share link", "Signal Desktop creator bundle", readSignal, writeSignal),
  matrix: provider("Matrix room image pack", "Matrix room image pack", readMatrix, undefined, writeMatrix),
  line: provider("Local artwork or LINE creator ZIP", "LINE Creators Market static ZIP", readLineArchive, writeLine),
  "line-animated": provider("Local artwork or LINE creator ZIP", "LINE Creators Market APNG ZIP", readLineArchive, writeLineAnimated),
  imessage: provider("Local artwork or creator archive", "Xcode Messages sticker catalog", readArchive, writeImessage),
  slack: provider("Workspace custom emoji API", "Individual custom emoji artwork", readSlack,
    (pack, directory) => writeAssets(pack, directory, "slack")),
  "slack-api": provider("Workspace custom emoji API", "Enterprise custom emoji from hosted files", readSlack, undefined, writeSlack),
  viber: localHandoff("viber", "Manual pack artwork"),
  kakao: localHandoff("kakao", "Creator submission artwork"),
  wechat: localHandoff("wechat", "Creator submission artwork"),
  teams: localHandoff("teams", "Individual custom emoji artwork"),
  "teams-api": provider("Graph beta custom emoji by name", "Graph beta custom emoji, uploaded individually", readTeams, undefined, writeTeams),
  snapchat: localHandoff("snapchat", "Individual sticker artwork"),
  instagram: localHandoff("instagram", "Individual Cutout source artwork"),
  tiktok: localHandoff("tiktok", "Individual direct-message sticker artwork"),
  "google-messages": localHandoff("google-messages", "Individual Photomoji source artwork"),
  giphy: localHandoff("giphy", "Individual GIF upload artwork"),
  "giphy-api": provider("Local artwork or creator archive", "Individual GIPHY GIF uploads", readArchive, undefined, writeGiphy),
}));

function receiverInfo(id: string, label: string, category: "whatsapp" | "download" | "publish",
  description: string, target_hint = "", env_vars: readonly string[] = []) {
  return { id, label, category, description, target_hint, env_vars };
}

function downloadInfo(id: string, label: string, description: string, handoff: string,
  category: "whatsapp" | "download" = "download") {
  return { ...receiverInfo(id, label, category, description), handoff };
}

function publishInfo(id: string, label: string, description: string, target_label: string,
  targetHint: string, envVars: readonly string[]) {
  return { ...receiverInfo(id, label, "publish", description, targetHint, envVars), target_label };
}

function artworkInfo(id: string, label: string, description: string) {
  return downloadInfo(id, label, description, "Unzip the download. " + artworkInstructions(id));
}

export const RECEIVER_CATALOG = [
  downloadInfo("whatsapp", "WhatsApp (.wastickers)", "Large packs download as numbered parts with up to 30 stickers each.",
    "Open the .wastickers files in Sticker Maker or Sticker Maker Studio, then add each pack in WhatsApp.", "whatsapp"),
  downloadInfo("mobile", "Sticker Fiesta App (.stickerfiesta)", "One collection for Sticker Fiesta on iPhone or Android.",
    "Use Import file in Sticker Fiesta to open the .stickerfiesta file on your phone. Then choose Send to… on the saved pack.", "whatsapp"),
  downloadInfo("signal", "Signal (Creator ZIP)", "Ordered PNG/APNG bundle with cover and pack.json for Signal Desktop.",
    "Unzip the creator ZIP. In Signal Desktop, choose File → Create/Upload Sticker Pack and add the sticker images."),
  downloadInfo("imessage", "Apple Messages (Xcode Catalog)", "Ordered .xcstickers catalog for an iMessage extension.",
    "Unzip the download and add the catalog to a Sticker Pack App or Messages extension in Xcode."),
  downloadInfo("line", "LINE Static (Creators Market ZIP)", "Static PNG bundle for LINE Creators Market (8, 16, 24, 32, or 40 stickers).",
    "Upload the sticker ZIP in LINE Creators Market when submitting your static sticker set."),
  downloadInfo("line-animated", "LINE Animated (APNG ZIP)", "Animated APNG bundle for LINE Creators Market (8, 16, or 24 stickers).",
    "Upload the sticker ZIP in LINE Creators Market when submitting your animated sticker set."),
  artworkInfo("viber", "Viber (Artwork ZIP)", "Static 490×490 PNG artwork grouped in batches of 24."),
  artworkInfo("kakao", "KakaoTalk (Artwork ZIP)", "360×360 PNG artwork for Kakao Emoticon Studio."),
  artworkInfo("wechat", "WeChat / Weixin (Artwork ZIP)", "240×240 PNG artwork in batches of 24 for Weixin Sticker Open Platform."),
  artworkInfo("slack", "Slack (Emoji Artwork ZIP)", "128×128 PNG/GIF custom emoji artwork for workspace upload."),
  artworkInfo("teams", "Microsoft Teams (Emoji Artwork ZIP)", "128×128 PNG/GIF custom emoji artwork for Teams."),
  artworkInfo("snapchat", "Snapchat (Sticker Artwork ZIP)", "512×512 static PNGs for Snapchat Scissors / Creative Kit."),
  artworkInfo("instagram", "Instagram (Cutout Artwork ZIP)", "512×512 static PNGs for Instagram Stories & Reels Cutouts."),
  artworkInfo("tiktok", "TikTok (Sticker Artwork ZIP)", "512×512 PNG/GIF artwork for TikTok DM custom stickers."),
  artworkInfo("google-messages", "Google Messages (Photomoji ZIP)", "512×512 static PNGs for Google Messages Photomoji."),
  artworkInfo("giphy", "GIPHY (Upload Artwork ZIP)", "512×512 GIF artwork ready for GIPHY upload."),
  downloadInfo("files", "Portable Backup (ZIP)", "Original artwork, cover, and full JSON manifest.",
    "Keep the ZIP intact to restore this collection with Sticker Fiesta."),
  publishInfo("discord", "Discord (Publish to Server)", "Adds individual custom stickers to the selected server.",
    "Discord server link or ID", "https://discord.com/channels/SERVER_ID", ["DISCORD_BOT_TOKEN"]),
  publishInfo("matrix", "Matrix (Publish Room Pack)", "Publishes or updates a Matrix v1.19 room image pack.",
    "Matrix room and pack key", "!room:example.org#pack-key", ["MATRIX_HOMESERVER", "MATRIX_ACCESS_TOKEN"]),
  publishInfo("telegram", "Telegram (Create New Set)", "Creates a new bot-managed Telegram sticker set.",
    "Telegram owner ID and new set name", "OWNER_ID/pack_by_bot", ["TELEGRAM_BOT_TOKEN"]),
  publishInfo("telegram-update", "Telegram (Update Existing Set)", "Updates the stickers, order, emoji, and title of a bot-managed set.",
    "Telegram owner ID and existing set name", "OWNER_ID/pack_by_bot", ["TELEGRAM_BOT_TOKEN"]),
  publishInfo("slack-api", "Slack Enterprise (Admin API)", "Publishes hosted custom emoji via Slack Enterprise.",
    "Hosted artwork base URL", "https://art.example.com/my-pack", ["SLACK_ADMIN_TOKEN"]),
  publishInfo("teams-api", "Microsoft Teams (Graph Beta API)", "Creates custom emoji for the Teams tenant.",
    "Emoji name prefix", "emoji_prefix", ["TEAMS_GRAPH_ACCESS_TOKEN"]),
  publishInfo("giphy-api", "GIPHY (Direct Upload API)", "Uploads animated stickers individually to GIPHY.",
    "GIPHY tags", "tag1,tag2 (or - for none)", ["GIPHY_API_KEY"]),
] as const;

export function trackingIssue(receiver: string): string | undefined {
  switch (receiver) {
    case "telegram":
      return "Create the set once, then choose Telegram (Update Existing Set) to track it.";
    case "slack-api":
    case "teams-api":
    case "giphy-api":
      return "This destination supports one-time publishing. Choose its artwork ZIP to track updates.";
    default:
      return undefined;
  }
}

export const SOURCE_CATALOG = [
  { id: "telegram", label: "Telegram", reference_label: "Telegram pack link or set name",
    hint: "https://t.me/addstickers/HotCherry or short name", env_vars: ["TELEGRAM_BOT_TOKEN"] },
  { id: "signal", label: "Signal", reference_label: "Full Signal pack link",
    hint: "https://signal.art/addstickers/#pack_id=...&pack_key=...", env_vars: [] },
  { id: "whatsapp", label: "WhatsApp Public Pack", reference_label: "Public WhatsApp pack link",
    hint: "https://wa.me/stickerpack/PACK_ID", env_vars: [] },
  { id: "discord", label: "Discord Server", reference_label: "Discord link or server ID",
    hint: "https://discord.com/channels/SERVER_ID/CHANNEL_ID", env_vars: ["DISCORD_BOT_TOKEN"],
    description: "A server, channel, or message link imports the server’s custom stickers. " +
      "To select specific stickers, use SERVER_ID/STICKER_ID[,STICKER_ID]." },
  { id: "matrix", label: "Matrix Room Pack", reference_label: "Matrix room ID and optional pack key",
    hint: "matrix:!room:example.org#pack-key", env_vars: ["MATRIX_HOMESERVER", "MATRIX_ACCESS_TOKEN"] },
  { id: "slack", label: "Slack Workspace Emoji", reference_label: "Slack emoji names or all",
    hint: "emoji1,emoji2 or all", env_vars: ["SLACK_BOT_TOKEN"] },
  { id: "teams-api", label: "Microsoft Teams Emoji", reference_label: "Teams emoji names",
    hint: "emoji1,emoji2", env_vars: ["TEAMS_GRAPH_ACCESS_TOKEN"] },
] as const;

export const KNOWN_ENV_VARS = [
  "TELEGRAM_BOT_TOKEN",
  "DISCORD_BOT_TOKEN",
  "MATRIX_HOMESERVER",
  "MATRIX_ACCESS_TOKEN",
  "SLACK_BOT_TOKEN",
  "SLACK_ADMIN_TOKEN",
  "TEAMS_GRAPH_ACCESS_TOKEN",
  "GIPHY_API_KEY"
] as const;

type EnvName = typeof KNOWN_ENV_VARS[number];

export function envStatus(): Record<EnvName, boolean> {
  return Object.fromEntries(KNOWN_ENV_VARS.map((name) => [name, Boolean(process.env[name]?.trim())])) as Record<EnvName, boolean>;
}

// These patterns identify providers. Each adapter still validates its own pack reference.
export const PACK_LINK_MATCHERS = [
  ["telegram", /^(?:https?:\/\/)?(?:t\.me|telegram\.me|telegram\.dog)\/(?:addstickers|addemoji)\/[a-z][a-z0-9_]{0,63}\/?(?:[?#]\S*)?$/i],
  ["telegram", /^tg:\/\/(?:addstickers|addemoji)\?\S+$/i],
  ["whatsapp", WHATSAPP_PACK_LINK],
  ["signal", /^(?:https?:\/\/)?signal\.art\/addstickers\/?(?:#\S*)?$/i],
  ["discord", DISCORD_SERVER_LINK],
  ["matrix", /^matrix:![^\s]+$/i],
] as const;

// Start at a text delimiter so a URL nested in an unrelated link is never treated as a pack.
export const SHARED_PACK_LINK = /(?:^|[\s<\[({"'“‘])((?:https?:\/\/|tg:\/\/|matrix:!|[a-z0-9-]+(?:\.[a-z0-9-]+)+\/)[^\s<>\[\]{}()"'“”‘’,…]+)/gi;
export const SHARED_LINK_PUNCTUATION = /[.!;:]+$/;

export function findPackLinks(text: string): [source: string, reference: string][] {
  const value = text.trim();
  const linkSource = PACK_LINK_MATCHERS.find(([, pattern]) => pattern.test(value))?.[0];
  if (linkSource) return [[linkSource, value]];
  const sharedLinks: [source: string, reference: string][] = [];
  for (const [, url] of value.matchAll(SHARED_PACK_LINK)) {
    const link = url.replace(SHARED_LINK_PUNCTUATION, "");
    const provider = PACK_LINK_MATCHERS.find(([, pattern]) => pattern.test(link))?.[0];
    if (provider) sharedLinks.push([provider, link]);
  }
  return sharedLinks;
}

export function detectSource(reference: string): [source: string, reference: string] {
  const value = reference.trim();
  if (!value) throw new TransferError("Enter a sticker pack link or short name.");
  const sharedLinks = findPackLinks(value);
  if (sharedLinks.length > 1) throw new TransferError("Send one pack link at a time.");
  if (sharedLinks.length === 1) return sharedLinks[0];
  if (value.toLowerCase().startsWith("matrix:")) return ["matrix", value];
  if (/^\d+(?:\/|$)/.test(value)) return ["discord", value];
  return ["telegram", value];
}

export async function readPack(source: string, reference: string,
  { title = "", selection }: { title?: string; selection?: string } = {}): Promise<Pack> {
  const entry = PROVIDERS[source];
  if (!entry || source === "mobile") throw new TransferError(`Unsupported source provider: ${source}`);
  const pack = await entry.read(reference, { selection });
  return title.trim() ? createPack({ ...pack, title: title.trim() }) : pack;
}

export async function executeTransfer(
  pack: Pack, source: string, reference: string, receiver: string,
  { outputDir, target = "" }: { outputDir: string; target?: string },
): Promise<[delivery: Delivery | null, publishResult: string | null]> {
  const entry = PROVIDERS[receiver];
  if (!entry) throw new TransferError(`Unsupported destination provider: ${receiver}`);
  if (entry.publish) {
    if (!target.trim()) throw new TransferError(`Receiver '${receiver}' requires a destination target.`);
    return [null, await entry.publish(pack, target.trim())];
  }
  if (!entry.write) throw new TransferError(`Provider '${receiver}' does not support receiving packs.`);
  let variant = receiver === "whatsapp" ? whatsappArchiveVariant(pack) : "";
  let write = entry.write;
  if (receiver === "mobile") {
    const savedID = /^mobile:([a-f0-9]{64})$/.exec(pack.source)?.[1];
    const sourceReference = source === "discord" ? normalizeDiscordReference(reference) : reference;
    const identity = (source === "whatsapp" || source === "whatsapp-business") && pack.source.startsWith("https://wa.me/stickerpack/")
      ? `whatsapp\0${pack.source}` : `${source}\0${sourceReference}`;
    const isLocalSource = source === "files" || source === "line" || source === "line-animated" ||
      (source === "whatsapp" && !/^https?:\/\//i.test(reference));
    variant = savedID ?? (isLocalSource ? digest(pack, receiver) : createHash("sha256").update(identity).digest("hex"));
    write = (value, directory) => writeMobile(value, directory, { identity: variant, keepOriginalCover: Boolean(savedID) });
  }
  return [await deliver(pack, receiver, outputDir, write, { variant }), null];
}
