import { createHash } from "node:crypto";
import { readArchive, readLineArchive, writePortableZip } from "./archives.ts";
import { TransferError, createPack } from "./model.ts";
import type { Pack } from "./model.ts";
import {
  writeAssets, writeImessage, writeLine, writeLineAnimated, writeMobile, writeSignal, writeWhatsapp,
} from "./receivers.ts";
import { deliver, digest } from "./transfer.ts";
import type { Delivery } from "./transfer.ts";
import { readTelegram, updateTelegram, writeTelegram } from "./providers/telegram.ts";
import { readDiscord, writeDiscord } from "./providers/discord.ts";
import { readSignal } from "./providers/signal.ts";
import { readMatrix, writeMatrix } from "./providers/matrix.ts";
import { readWhatsapp } from "./providers/whatsapp.ts";
import { readWhatsappBusiness } from "./providers/whatsapp-business.ts";
import { readWhatsappDesktop } from "./providers/whatsapp-desktop.ts";
import { readSlack, writeSlack } from "./providers/slack.ts";
import { readTeams, writeTeams } from "./providers/teams.ts";
import { writeGiphy } from "./providers/giphy.ts";

interface Provider {
  source: string;
  destination: string;
  read: (reference: string) => Pack | Promise<Pack>;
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

export const RECEIVER_CATALOG = [
  receiverInfo("whatsapp", "WhatsApp (.wastickers)", "whatsapp", "Pack files split into ≤30 stickers per part. Open in Sticker Maker Studio (iOS) or Sticker Maker (Android)."),
  receiverInfo("mobile", "Sticker Fiesta App (.stickerfiesta)", "whatsapp", "Single file for the native Sticker Fiesta iOS/Android app — imports directly into WhatsApp (and iMessage on iOS) with no Sticker Maker needed."),
  receiverInfo("signal", "Signal (Creator ZIP)", "download", "Ordered PNG/APNG bundle with cover and pack.json for Signal Desktop."),
  receiverInfo("imessage", "Apple Messages (Xcode Catalog)", "download", "Ordered .xcstickers catalog ready to drop into an iMessage extension."),
  receiverInfo("line", "LINE Static (Creators Market ZIP)", "download", "Static PNG bundle for LINE Creators Market (8, 16, 24, 32, or 40 stickers)."),
  receiverInfo("line-animated", "LINE Animated (APNG ZIP)", "download", "Animated APNG bundle for LINE Creators Market (8, 16, or 24 stickers)."),
  receiverInfo("viber", "Viber (Artwork ZIP)", "download", "Static 490×490 PNG artwork grouped in batches of 24."),
  receiverInfo("kakao", "KakaoTalk (Artwork ZIP)", "download", "360×360 PNG artwork for Kakao Emoticon Studio."),
  receiverInfo("wechat", "WeChat / Weixin (Artwork ZIP)", "download", "240×240 PNG artwork in batches of 24 for Weixin Sticker Open Platform."),
  receiverInfo("slack", "Slack (Emoji Artwork ZIP)", "download", "128×128 PNG/GIF custom emoji artwork for workspace upload."),
  receiverInfo("teams", "Microsoft Teams (Emoji Artwork ZIP)", "download", "128×128 PNG/GIF custom emoji artwork for Teams."),
  receiverInfo("snapchat", "Snapchat (Sticker Artwork ZIP)", "download", "512×512 static PNGs for Snapchat Scissors / Creative Kit."),
  receiverInfo("instagram", "Instagram (Cutout Artwork ZIP)", "download", "512×512 static PNGs for Instagram Stories & Reels Cutouts."),
  receiverInfo("tiktok", "TikTok (Sticker Artwork ZIP)", "download", "512×512 PNG/GIF artwork for TikTok DM custom stickers."),
  receiverInfo("google-messages", "Google Messages (Photomoji ZIP)", "download", "512×512 static PNGs for Google Messages Photomoji."),
  receiverInfo("giphy", "GIPHY (Upload Artwork ZIP)", "download", "512×512 GIF artwork ready for GIPHY upload."),
  receiverInfo("files", "Portable Backup (ZIP)", "download", "Original artwork, cover, and full JSON manifest."),
  receiverInfo("discord", "Discord (Publish to Server)", "publish", "Uploads custom stickers directly to a Discord server via Bot API.", "SERVER_ID", ["DISCORD_BOT_TOKEN"]),
  receiverInfo("matrix", "Matrix (Publish Room Pack)", "publish", "Publishes or updates a Matrix v1.19 room image pack.", "!room:example.org#pack-key", ["MATRIX_HOMESERVER", "MATRIX_ACCESS_TOKEN"]),
  receiverInfo("telegram", "Telegram (Create New Set)", "publish", "Creates a new bot-managed Telegram sticker set.", "OWNER_ID/pack_by_bot", ["TELEGRAM_BOT_TOKEN"]),
  receiverInfo("telegram-update", "Telegram (Update Existing Set)", "publish", "Reconciles membership, order, emoji, and title on an existing bot-managed set.", "OWNER_ID/pack_by_bot", ["TELEGRAM_BOT_TOKEN"]),
  receiverInfo("slack-api", "Slack Enterprise (Admin API)", "publish", "Publishes hosted custom emoji via Slack Enterprise admin.emoji.add.", "https://art.example.com/my-pack", ["SLACK_ADMIN_TOKEN"]),
  receiverInfo("teams-api", "Microsoft Teams (Graph Beta API)", "publish", "Creates tenant custom emoji via Microsoft Graph beta.", "emoji_prefix", ["TEAMS_GRAPH_ACCESS_TOKEN"]),
  receiverInfo("giphy-api", "GIPHY (Direct Upload API)", "publish", "Uploads animated stickers individually to GIPHY.", "tag1,tag2 (or - for none)", ["GIPHY_API_KEY"]),
] as const;

export const SOURCE_CATALOG = [
  { id: "telegram", label: "Telegram", hint: "https://t.me/addstickers/HotCherry or short name", env_vars: ["TELEGRAM_BOT_TOKEN"] },
  { id: "signal", label: "Signal", hint: "https://signal.art/addstickers/#pack_id=...&pack_key=...", env_vars: [] },
  { id: "whatsapp", label: "WhatsApp Public Pack", hint: "https://wa.me/stickerpack/PACK_ID", env_vars: [] },
  { id: "discord", label: "Discord Server", hint: "SERVER_ID or SERVER_ID/STICKER_ID,STICKER_ID", env_vars: ["DISCORD_BOT_TOKEN"] },
  { id: "matrix", label: "Matrix Room Pack", hint: "matrix:!room:example.org#pack-key", env_vars: ["MATRIX_HOMESERVER", "MATRIX_ACCESS_TOKEN"] },
  { id: "slack", label: "Slack Workspace Emoji", hint: "emoji1,emoji2 or all", env_vars: ["SLACK_BOT_TOKEN"] },
  { id: "teams-api", label: "Microsoft Teams Emoji", hint: "emoji1,emoji2", env_vars: ["TEAMS_GRAPH_ACCESS_TOKEN"] },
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

export function detectSource(reference: string): [source: string, reference: string] {
  const value = reference.trim();
  const lower = value.toLowerCase();
  if (!value) throw new TransferError("Enter a sticker pack link or short name.");
  if (lower.includes("signal.art/addstickers")) return ["signal", value];
  if (lower.includes("wa.me/stickerpack/") || lower.includes("api.whatsapp.com/stickerpack/")) return ["whatsapp", value];
  if (lower.startsWith("matrix:")) return ["matrix", value];
  if (/^\d+(?:\/|$)/.test(value)) return ["discord", value];
  return ["telegram", value];
}

export async function readPack(source: string, reference: string, { title = "" } = {}): Promise<Pack> {
  const entry = PROVIDERS[source];
  if (!entry || source === "mobile") throw new TransferError(`Unsupported source provider: ${source}`);
  const pack = await entry.read(reference);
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
  let variant = "";
  let write = entry.write;
  if (receiver === "mobile") {
    const identity = (source === "whatsapp" || source === "whatsapp-business") && pack.source.startsWith("https://wa.me/stickerpack/")
      ? `whatsapp\0${pack.source}` : `${source}\0${reference}`;
    const isLocalSource = source === "files" || source === "line" || source === "line-animated" ||
      (source === "whatsapp" && !/^https?:\/\//i.test(reference));
    variant = isLocalSource ? digest(pack, receiver) : createHash("sha256").update(identity).digest("hex");
    write = (value, directory) => writeMobile(value, directory, { identity: variant });
  }
  return [await deliver(pack, receiver, outputDir, write, { variant }), null];
}
