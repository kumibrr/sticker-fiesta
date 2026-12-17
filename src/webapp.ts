import { timingSafeEqual } from "node:crypto";
import { reportUnexpectedError } from "./error-reporting.ts";
import { once } from "node:events";
import { createWriteStream, existsSync } from "node:fs";
import { mkdtemp, open, readFile, rm } from "node:fs/promises";
import { createServer } from "node:http";
import type { IncomingMessage, Server, ServerResponse } from "node:http";
import { tmpdir } from "node:os";
import { basename, join } from "node:path";
import { pipeline } from "node:stream/promises";
import { brotliCompressSync, constants as zlibConstants, gzipSync } from "node:zlib";
import { ArchiveSelectionRequired } from "./archives.ts";
import { encodeStaticPng, renderFrames, splitPack } from "./media.ts";
import { MAX_PACK_BYTES, STICKER_FIESTA_PACK_MIME, TransferError } from "./model.ts";
import { PendingArchiveUploads } from "./pending-uploads.ts";
import {
  fetchTelegramBotUsername, fetchTelegramFileRaw, fetchTelegramStickerSetRaw, getTelegramToken,
} from "./providers/telegram.ts";
import type { RawTelegramStickerSet } from "./providers/telegram.ts";
import { TelegramProxyCache } from "./telegram-proxy-cache.ts";
import { parseWhatsappLink } from "./providers/whatsapp.ts";
import {
  applyRateLimitHeaders, buildInstanceInfo, defaultTurnstileVerifier, extractClientIp,
  loadPublicServerConfig, signPublicJwt, SlidingRateLimiter, verifyPublicAuthorization,
} from "./public-server.ts";
import type { PublicServerConfig, TurnstileVerifier } from "./public-server.ts";
import {
  envStatus, PACK_LINK_MATCHERS, RECEIVER_CATALOG, SHARED_LINK_PUNCTUATION, SHARED_PACK_LINK, SOURCE_CATALOG, trackingIssue,
} from "./registry.ts";
import {
  onShutdown, parseAllowedUsers, runSyncLoop, startBotLoop, StickerFiestaBot, TelegramBotClient,
} from "./telegram-bot.ts";
import { FiestaStore } from "./tracker.ts";
import type { ExportRecord, SyncResult, TrackedPack } from "./tracker.ts";

const MAX_JSON_BYTES = 64 * 1024;
const COMPRESS_THRESHOLD_BYTES = 1024;
const SAMPLE_PACK_FILENAME = "Fiesta-Tickets.stickerfiesta";
const SAMPLE_PACK_ROUTE = "/demo/" + SAMPLE_PACK_FILENAME;
const SAMPLE_PACK_FILE = new URL("../assets/release-demo/" + SAMPLE_PACK_FILENAME, import.meta.url);
const PRIVACY_POLICY_FILE = new URL("../assets/privacy/PrivacyPolicy.html", import.meta.url);
const LOOPBACK_HOSTS = new Set(["127.0.0.1", "::1", "localhost"]);
const LOOPBACK_AUTHORITY = /^(?:127\.0\.0\.1|\[::1\]|localhost)(?::[0-9]{1,5})?$/i;
const PROXY_HEADERS = ["forwarded", "x-forwarded-for", "x-forwarded-host", "x-forwarded-proto", "x-real-ip"];

const OPEN_PACK_ROUTE_RE = /^\/open\/pack\/([A-Za-z0-9_]{1,64})$/;
const EXPORT_FILE_ROUTE_RE = /^\/api\/exports\/([\w-]{16,64})\/file\/([^/]+)$/;
const EXPORT_BUNDLE_ROUTE_RE = /^\/api\/exports\/([\w-]{16,64})\/bundle\.zip$/;
const EXPORT_RECORD_ROUTE_RE = /^\/api\/exports\/([\w-]{16,64})$/;
const EXPORT_PREVIEW_ROUTE_RE = /^\/api\/exports\/([\w-]{16,64})\/preview\/(\d{1,3})\.png$/;
const TELEGRAM_STICKER_SET_ROUTE_RE = /^\/api\/telegram\/sticker-set\/([A-Za-z0-9_]{1,64})$/;
const TELEGRAM_COVER_ROUTE_RE = /^\/api\/telegram\/cover\/([A-Za-z0-9_]{1,64})$/;
const TRACKED_SYNC_ROUTE_RE = /^\/api\/tracked\/(\d+)\/sync$/;
const TRACKED_ITEM_ROUTE_RE = /^\/api\/tracked\/(\d+)$/;

const PART_WASTICKERS_RE = /^pack-(\d+)\.wastickers$/;
const SAFE_EMAIL_RE = /^[a-z\d._+-]+@[a-z\d-]+(?:\.[a-z\d-]+)+$/i;
const DIGITS_ONLY_RE = /^\d+$/;
const ASCII_FILENAME_RE = /[^ -~]|["\\]/g;
const RFC5987_ENCODE_RE = /['()]/g;
const BEARER_TOKEN_RE = /^Bearer\s+([A-Za-z0-9_-]{16,64})$/i;
const BOT_USERNAME_RE = /^[a-zA-Z0-9_]+$/;
const LEADING_AT_RE = /^@+/;
const INVALID_UPLOAD_FILENAME_RE = /[\\\x00]/;
const TRAILING_SLASH_RE = /\/+$/;
const BR_ENCODING_RE = /(?:^|,)\s*br(?:\s*;\s*q=([0-9.]+))?\s*(?:,|$)/i;
const GZIP_ENCODING_RE = /(?:^|,)\s*gzip(?:\s*;\s*q=([0-9.]+))?\s*(?:,|$)/i;

const RECEIVER_BY_ID = new Map(RECEIVER_CATALOG.map((entry) => [entry.id, entry]));
const SOURCE_IDS = new Set<string>(SOURCE_CATALOG.map((entry) => entry.id));
const UTF8_FATAL_DECODER = new TextDecoder("utf-8", { fatal: true });
const BROTLI_OPTIONS = { params: { [zlibConstants.BROTLI_PARAM_QUALITY]: 4 } };

interface CachedPayload {
  raw: Buffer;
  br?: Buffer;
  gzip?: Buffer;
}

let samplePackExistsCache: boolean | null = null;
let samplePackBufferCache: Buffer | null = null;
let privacyPolicyCache: CachedPayload | null = null;
let supportPageCache: { email: string; payload: CachedPayload } | null = null;
const webPageCache = new Map<string, CachedPayload>();

function hasSamplePack(): boolean {
  if (samplePackExistsCache === null) {
    samplePackExistsCache = existsSync(SAMPLE_PACK_FILE);
  }
  return samplePackExistsCache;
}

async function getSamplePackBuffer(): Promise<Buffer> {
  if (samplePackBufferCache === null) {
    samplePackBufferCache = await readFile(SAMPLE_PACK_FILE);
  }
  return samplePackBufferCache;
}

async function getPrivacyPolicyPayload(): Promise<CachedPayload> {
  if (privacyPolicyCache === null) {
    privacyPolicyCache = { raw: await readFile(PRIVACY_POLICY_FILE) };
  }
  return privacyPolicyCache;
}

function serializeExport(store: FiestaStore, record: ExportRecord | null) {
  if (!record) return null;
  const url = `/api/exports/${record.token}`;
  const { digest, delivery_digest, directory, owner_id, preview_count, files, ...metadata } = record;
  const receiver = RECEIVER_BY_ID.get(record.receiver);
  const isWhatsApp = record.receiver === "whatsapp";
  const parts = isWhatsApp ? splitPack(Array.from({ length: record.sticker_count }, (_, index) => index + 1)) : [];
  const partRanges = parts.length > 1 && parts.length === record.part_count
    ? parts.map((part) => ({ first: part[0], last: part[part.length - 1] })) : undefined;
  const padding = parts.length === 1 && parts[0].length > record.sticker_count
    ? "Sticker Fiesta repeats the last sticker to reach WhatsApp’s 3-sticker minimum."
    : "";
  const canBundle = files.length > 1 && !record.missing_file_count && (!isWhatsApp || files.length === record.part_count);
  const receiverHandoff = receiver && "handoff" in receiver ? receiver.handoff : "";
  const handoff = isWhatsApp && canBundle
    ? "Open the ZIP in Sticker Fiesta to restore the whole collection. " +
      "For Sticker Maker or Sticker Maker Studio, unzip it and open each .wastickers file, then add each pack in WhatsApp."
    : receiverHandoff;
  return {
    ...metadata,
    part_ranges: partRanges,
    handoff: [padding, handoff].filter(Boolean).join(" "),
    files: files.map(({ name, download_name, size }) => {
      const number = parts.length ? PART_WASTICKERS_RE.exec(name)?.[1] : undefined;
      const file = { name, download_name, size, url: `${url}/file/${encodeURIComponent(name)}` };
      if (!number) return file;
      const partNumber = Number(number);
      return {
        ...file, part_number: record.part_count > 1 ? partNumber : undefined,
        sticker_count: parts.length === record.part_count ? parts[partNumber - 1]?.length : undefined,
      };
    }),
    bundle_url: canBundle ? `${url}/bundle.zip` : null,
    previews: preview_count ? store.listPreviewIndices(record.token).map((index) => `${url}/preview/${index}.png`) : [],
  };
}

function serializeTracked(store: FiestaStore, item: TrackedPack) {
  const { chat_id, last_digest, last_notified_digest, last_notified_parts, last_export_token,
    title, created_at, ...metadata } = item;
  return {
    ...metadata,
    title: title || item.reference,
    from_telegram_bot: Boolean(chat_id && !chat_id.startsWith("web:")),
    cover_url: item.source === "telegram" ? `/api/telegram/cover/${encodeURIComponent(item.reference)}` : null,
    latest_export: serializeExport(store, last_export_token ? store.getExport(last_export_token) : null),
  };
}

function serializeSync(store: FiestaStore, result: SyncResult) {
  return {
    tracked: serializeTracked(store, result.tracked),
    changed: result.changed,
    export: serializeExport(store, result.export),
    ...(result.repaired ? { repaired: true } : {}),
    ...(result.busy ? { busy: true } : {}),
  };
}

function providersPayload(publicMode: boolean) {
  const env: Readonly<Record<string, boolean>> = envStatus();
  const configured = (entry: { env_vars: readonly string[] }) => ({
    ...entry, configured: entry.env_vars.every((name) => env[name]),
  });
  const receivers = RECEIVER_CATALOG
    .filter((entry) => !publicMode || entry.category !== "publish")
    .map((entry) => ({ ...configured(entry), tracking_issue: trackingIssue(entry.id) }));
  return { sources: SOURCE_CATALOG.map(configured), receivers, env };
}

const pageHead = (title: string) => `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>${title}</title>
  <style>
    :root {
      --bg: #f4f7f1;
      --surface: #ffffff;
      --surface-soft: #e7f4ea;
      --ink: #15251f;
      --muted: #485e53;
      --green: #136c54;
      --green-dark: #0e5441;
      --on-green: #fff;
      --border: #d6e3db;
      --error: #97342b;
      --error-bg: #fdeeee;
      --radius: 16px;
      --shadow: 0 2px 10px rgba(21, 37, 31, 0.05);
    }
    @media (prefers-color-scheme: dark) {
      :root {
        --bg: #0f1714;
        --surface: #16221d;
        --surface-soft: #1b3128;
        --ink: #ecf5f0;
        --muted: #9eb5aa;
        --green: #26a67d;
        --green-dark: #36ba90;
        --on-green: #091a14;
        --border: #273a32;
        --error: #f87171;
        --error-bg: #3b1d1c;
        --shadow: 0 4px 18px rgba(0, 0, 0, 0.25);
      }
    }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      background: var(--bg);
      color: var(--ink);
      line-height: 1.45;
    }
    .wrap {
      max-width: 820px;
      margin: 0 auto;
      padding: 20px 16px 56px;
    }
    header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 12px;
      margin-bottom: 18px;
    }
    .brand {
      display: flex;
      align-items: center;
      gap: 10px;
    }
    .logo {
      width: 38px;
      height: 38px;
      border-radius: 10px;
      background: var(--green);
      display: grid;
      place-items: center;
      color: var(--on-green);
      font-weight: 800;
      font-size: 18px;
      flex-shrink: 0;
    }
    h1 { font-size: 22px; margin: 0; letter-spacing: -0.02em; }
    .card {
      background: var(--surface);
      border: 1px solid var(--border);
      border-radius: var(--radius);
      padding: 18px;
      box-shadow: var(--shadow);
      margin-bottom: 16px;
    }
    .card h2 {
      font-size: 18px;
      margin: 0 0 6px;
      letter-spacing: -0.01em;
    }
    .hint { font-size: 13px; color: var(--muted); margin: 0 0 14px; }
    .section-subtitle { font-size: 13px; color: var(--muted); margin: 0; line-height: 1.4; }
    .transfer-fields { border: 0; padding: 0; margin: 0; min-width: 0; }
    .transfer-options { margin: 0 0 12px; }
    #pane-upload .transfer-options { margin-top: 12px; }
    summary { cursor: pointer; font-weight: 600; }
    details > summary + * { margin-top: 12px; }
    .tabs {
      display: inline-flex;
      background: var(--bg);
      border: 1px solid var(--border);
      border-radius: 11px;
      padding: 3px;
      margin-bottom: 14px;
    }
    .tab {
      border: 0;
      background: transparent;
      color: var(--muted);
      padding: 7px 14px;
      border-radius: 8px;
      font-weight: 600;
      font-size: 13px;
      cursor: pointer;
    }
    .tab.active {
      background: var(--surface);
      color: var(--ink);
      box-shadow: 0 1px 4px rgba(0, 0, 0, 0.08);
    }
    .row {
      display: grid;
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 12px;
      margin-bottom: 12px;
    }
    #pane-link .row {
      grid-template-columns: minmax(168px, 1fr) minmax(0, 2fr);
    }
    #transfer-action-field[hidden] + div { grid-column: 1 / -1; }
    @media (max-width: 600px) {
      .row, #pane-link .row { grid-template-columns: minmax(0, 1fr); }
    }
    label {
      display: block;
      font-size: 12px;
      font-weight: 600;
      color: var(--muted);
      margin-bottom: 5px;
    }
    input[type="text"], select {
      width: 100%;
      padding: 11px 12px;
      border-radius: 11px;
      border: 1px solid var(--border);
      background: var(--bg);
      color: var(--ink);
      font-size: 15px;
    }
    input[type="file"] {
      width: 100%;
      padding: 10px;
      border: 1px dashed var(--border);
      border-radius: 11px;
      background: var(--bg);
      color: var(--ink);
    }
    .actions {
      display: flex;
      flex-wrap: wrap;
      gap: 10px;
      margin-top: 14px;
    }
    button.primary, a.btn-primary {
      background: var(--green);
      color: var(--on-green);
      border: 0;
      border-radius: 11px;
      padding: 11px 18px;
      font-size: 15px;
      font-weight: 600;
      cursor: pointer;
      text-decoration: none;
      display: inline-flex;
      align-items: center;
      justify-content: center;
      gap: 6px;
    }
    button.primary:hover, a.btn-primary:hover { background: var(--green-dark); }
    button.secondary, a.btn-secondary {
      background: var(--surface-soft);
      color: var(--green);
      border: 1px solid var(--border);
      border-radius: 11px;
      padding: 10px 14px;
      font-size: 14px;
      font-weight: 600;
      cursor: pointer;
      text-decoration: none;
      display: inline-flex;
      align-items: center;
      gap: 6px;
    }
    button.danger {
      background: transparent;
      color: var(--error);
      border: 1px solid var(--border);
      border-radius: 10px;
      padding: 8px 12px;
      font-size: 13px;
      font-weight: 600;
      cursor: pointer;
    }
    :focus-visible { outline: 2px solid var(--green); outline-offset: 3px; }
    button:disabled { opacity: 0.55; cursor: not-allowed; }
    .status {
      margin-top: 12px;
      padding: 10px 12px;
      border-radius: 10px;
      font-size: 14px;
      overflow-wrap: anywhere;
    }
    .status:empty { display: none; }
    .status.info { display: block; background: var(--surface-soft); color: var(--ink); }
    #retry-providers, #retry-tracked { margin-top: 8px; }
    #retry-providers[hidden], #retry-tracked[hidden] { display: none; }
    .upload-progress { display: block; width: 100%; margin-top: 8px; accent-color: var(--green); }
    .upload-progress[hidden] { display: none; }
    .status.error { display: block; background: var(--error-bg); color: var(--error); }
    .field-note {
      font-size: 12px;
      color: var(--muted);
      margin-top: 4px;
    }
    .field-note.invalid { color: var(--error); }
    #receiver-handoff:empty { display: none; }
    .sticker-previews { margin-top: 12px; }
    .sticker-previews .preview-coverage { margin: 10px 0 0; }
    .sticker-previews summary {
      padding: 4px 0;
      font-size: 14px;
      font-weight: 600;
      cursor: pointer;
    }
    .preview-part { width: fit-content; max-width: 100%; margin-top: 10px; }
    .preview-part select { display: block; margin-top: 4px; }
    .preview-download { margin: 8px 0 0; color: var(--muted); font-size: 13px; }
    .preview-pages {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;
      margin-top: 10px;
    }
    .preview-pages[hidden] { display: none; }
    .preview-pages span {
      color: var(--muted);
      font-size: 13px;
      font-variant-numeric: tabular-nums;
    }
    .preview-grid {
      display: grid;
      grid-template-columns: repeat(auto-fill, minmax(72px, 1fr));
      gap: 8px;
      margin-top: 10px;
    }
    .preview-grid:empty, .download-list:empty { display: none; }
    .preview-grid img {
      width: 100%;
      aspect-ratio: 1;
      object-fit: contain;
      background: var(--bg);
      border: 1px solid var(--border);
      border-radius: 10px;
      padding: 4px;
    }
    .download-list {
      display: flex;
      flex-wrap: wrap;
      align-items: flex-start;
      gap: 8px;
      margin-top: 10px;
    }
    .download-parts { flex-basis: 100%; }
    .download-parts summary {
      width: fit-content;
      padding: 6px 0;
      font-size: 14px;
      font-weight: 600;
    }
    .download-list a { max-width: 100%; overflow-wrap: anywhere; }
    .download-handoff { flex-basis: 100%; margin: 2px 0 0; }
    .result-head { flex-wrap: wrap; }
    .result-head h2, .tracked-title, .tracked-meta { overflow-wrap: anywhere; }
    .result-meta { font-size: 13px; color: var(--muted); }
    .tracked-item {
      border: 1px solid var(--border);
      border-radius: 13px;
      padding: 13px;
      margin-top: 10px;
      background: var(--bg);
    }
    .tracked-top {
      display: flex;
      align-items: flex-start;
      justify-content: space-between;
      gap: 10px;
      flex-wrap: wrap;
    }
    .tracked-title { font-weight: 700; font-size: 15px; }
    .tracked-meta { font-size: 12px; color: var(--muted); margin-top: 2px; }
    .tracked-item .status { margin-top: 8px; }
    .tracked-item .status:empty { display: block; margin: 0; padding: 0; }
    .tracked-previous { margin: 8px 0 0; }
    .hidden { display: none !important; }
    .section-head {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      margin-bottom: 6px;
    }
    .transfer-head { flex-wrap: wrap; margin-bottom: 12px; }
    .auth-bar {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 10px;
      padding: 12px 18px;
    }
    .auth-bar .status { margin: 0; }
    .auth-bar #transfer-sign-in-note { flex-basis: 100%; margin: 0; }
    .account-description { flex-basis: 100%; margin: 0; }
    .header-link { color: var(--green); font-size: 14px; font-weight: 600; }
    .page-footer { display: flex; flex-wrap: wrap; gap: 8px 18px; margin-top: 16px; }
    .support-page a { overflow-wrap: anywhere; }
    @media (max-width: 600px), (pointer: coarse) {
      .tab, button.primary, button.secondary, button.danger, a.btn-primary, a.btn-secondary {
        min-height: 44px;
      }
      input[type="text"], input[type="file"], select { font-size: 16px; }
    }
  </style>
</head>
`;

function renderSupportPage(): CachedPayload {
  const email = process.env.STICKER_FIESTA_SUPPORT_EMAIL?.trim() ?? "";
  if (supportPageCache && supportPageCache.email === email) {
    return supportPageCache.payload;
  }
  // Only render a single address whose characters are safe in both HTML and mailto.
  const contact = SAFE_EMAIL_RE.test(email)
    ? `Email <a class="header-link" href="mailto:${email}">${email}</a>. Include your device, app version, and what you were trying to do.`
    : "If you use a Sticker Fiesta server, contact the person who runs it for help.";
  const html = `${pageHead("Support · Sticker Fiesta")}
<body class="support-page">
  <div class="wrap">
    <header>
      <div class="brand">
        <div class="logo" aria-hidden="true">SF</div>
        <h1>Sticker Fiesta support</h1>
      </div>
      <a href="/" class="header-link">Open web app</a>
    </header>
    <main>
      <section class="card" aria-labelledby="support-contact">
        <h2 id="support-contact">Contact</h2>
        <p>${contact}</p>
      </section>
      <section class="card" aria-labelledby="support-import">
        <h2 id="support-import">Import a pack</h2>
        <p>In Sticker Fiesta, choose <strong>Add from a link</strong> for a supported pack link or <strong>Import file</strong> for a pack archive. You can open a <code>.stickerfiesta</code> backup, a <code>.wastickers</code> file, or a supported WhatsApp creator ZIP without connecting to a server.</p>
      </section>
      <section class="card" aria-labelledby="support-whatsapp">
        <h2 id="support-whatsapp">Add a large pack to WhatsApp</h2>
        <p>Open the pack and choose <strong>Send to… → Add to WhatsApp</strong>. Sticker Fiesta keeps the collection together and prepares numbered parts for packs over 30 stickers. Add each part in WhatsApp. On iPhone, return to Sticker Fiesta and tap <strong>Mark added</strong> after adding each part.</p>
      </section>
      <section class="card" aria-labelledby="support-account">
        <h2 id="support-account">Delete your account</h2>
        <p>In Sticker Fiesta, open <strong>Settings → Telegram account → Delete account</strong>. For an account on this server, you can also <a class="header-link" href="/account">sign in and delete it on the web</a>.</p>
      </section>
    </main>
    <footer class="page-footer"><a href="/privacy" class="header-link">Privacy policy</a></footer>
  </div>
</body>
</html>
`;
  const payload: CachedPayload = { raw: Buffer.from(html, "utf8") };
  supportPageCache = { email, payload };
  return payload;
}

function getWebPagePayload(requireAuth: boolean, accountPage: boolean, syncIntervalMinutes = 0): CachedPayload {
  const key = `${requireAuth ? 1 : 0}:${accountPage ? 1 : 0}:${syncIntervalMinutes}`;
  let cached = webPageCache.get(key);
  if (!cached) {
    cached = { raw: Buffer.from(renderWebPage(requireAuth, accountPage, syncIntervalMinutes), "utf8") };
    webPageCache.set(key, cached);
  }
  return cached;
}

function renderWebPage(requireAuth: boolean, accountPage: boolean, syncIntervalMinutes = 0): string {
  const minutes = Math.max(1, syncIntervalMinutes);
  const sampleLink = !requireAuth && hasSamplePack()
    ? '<a class="btn-secondary" id="try-sample-pack" href="' + SAMPLE_PACK_ROUTE + '" download>Try sample pack</a>'
    : "";
  const trackingSchedule = syncIntervalMinutes > 0
    ? `Packs tracked on the web are checked every ${minutes} ${minutes === 1 ? "minute" : "minutes"}.`
    : "Use Sync now or Sync all to check for updates to packs tracked on the web.";
  return `${pageHead(accountPage ? "Account · Sticker Fiesta" : "Sticker Fiesta")}
<body data-requires-sign-in="${requireAuth}"${accountPage ? ' class="account-page"' : ""}>
  <div class="wrap">
    <header>
      <div class="brand">
        <div class="logo" aria-hidden="true">SF</div>
        <h1>${accountPage ? "Account" : "Sticker Fiesta"}</h1>
      </div>
      ${accountPage ? '<a href="/" class="header-link">Back to transfers</a>'
        : '<a href="/account" class="header-link">Account</a>'}
    </header>

    <main>
    <div class="card auth-bar${accountPage || requireAuth ? "" : " hidden"}" id="auth-bar">
      ${accountPage
        ? '<p class="hint account-description">Sign in with Telegram to manage your Sticker Fiesta account. Deleting your account removes its sign-ins, tracked packs, and exports from this server.</p>'
        : `<h2 id="transfer-sign-in-note"${requireAuth ? "" : " hidden"}>Sign in to transfer packs</h2>`}
      <button class="secondary" id="sign-in-btn" type="button">Sign in with Telegram</button>
      <a class="btn-primary hidden" id="auth-link" target="_blank" rel="noopener noreferrer">Open Telegram</a>
      <button class="secondary hidden" id="cancel-sign-in-btn" type="button">Cancel sign-in</button>
      <button class="secondary hidden" id="sign-out-btn" type="button">Sign out</button>
      ${accountPage ? '<button class="danger hidden" id="delete-account-btn" type="button">Delete account</button>' : ""}
      <div class="status" id="auth-status" role="status"></div>
    </div>

    ${accountPage ? "" : `<section class="card" id="transfer-section"${requireAuth ? " hidden" : ""}>
      <div class="section-head transfer-head">
        <div>
          <h2 id="transfer-heading" tabindex="-1">Transfer a pack</h2>
          <p class="section-subtitle">Convert and sync stickers across WhatsApp, Telegram, Signal, Discord, Matrix, iMessage, and more.</p>
        </div>
        ${sampleLink}
      </div>

      <div class="tabs" role="group" aria-label="Pack source">
        <button class="tab active" id="tab-link" type="button" aria-pressed="true" aria-controls="pane-link">Link or ID</button>
        <button class="tab" id="tab-upload" type="button" aria-pressed="false" aria-controls="pane-upload">File upload</button>
      </div>

      <form id="convert-form">
        <fieldset class="transfer-fields" id="transfer-fields" disabled aria-label="Pack transfer">
          <div id="pane-link">
            <div class="row">
              <div>
                <label for="source">Source provider</label>
                <select id="source" name="source" aria-describedby="source-note"></select>
                <div class="field-note" id="source-note" role="status"></div>
              </div>
              <div>
                <label id="reference-label" for="reference">Pack link or ID</label>
                <input id="reference" name="reference" type="text" placeholder="https://t.me/addstickers/HotCherry"
                  aria-describedby="source-note reference-note" autocapitalize="none" autocomplete="off" spellcheck="false"
                  enterkeyhint="go" required />
                <div class="field-note invalid" id="reference-note" role="status"></div>
              </div>
            </div>
          </div>

          <div id="pane-upload" class="hidden">
            <label for="upload-file">Sticker file or pack archive</label>
            <input id="upload-file" type="file" accept=".stickerfiesta,.wastickers,.was,.lottie,.apng,.tgs,.webm,.zip,image/*" aria-describedby="upload-note" required disabled />
            <div class="field-note" id="upload-note" role="status">Maximum upload size: ${MAX_PACK_BYTES / (1024 * 1024)} MiB.</div>
            <div id="upload-pack-field" hidden>
              <label for="upload-pack">Pack in this archive</label>
              <select id="upload-pack" aria-describedby="upload-pack-note" disabled></select>
              <div class="field-note" id="upload-pack-note" role="status"></div>
            </div>
            <details class="transfer-options">
              <summary id="upload-format-summary">Archive format options</summary>
              <div>
                <label for="upload-source">Upload format</label>
                <select id="upload-source">
                  <option value="files">Sticker file or archive</option>
                  <option value="whatsapp">WhatsApp pack or chat export</option>
                  <option value="line">LINE creator ZIP</option>
                </select>
              </div>
            </details>
          </div>

          <div class="row">
            <div id="transfer-action-field" hidden>
              <label for="transfer-action">Action</label>
              <select id="transfer-action">
                <option value="export">Export a file</option>
                <option value="publish">Publish to a provider</option>
              </select>
            </div>
            <div>
              <label for="receiver">Destination</label>
              <select id="receiver" name="receiver" aria-describedby="receiver-guidance"></select>
              <div id="receiver-guidance" role="status">
                <div class="field-note" id="receiver-note"></div>
                <div class="field-note" id="receiver-handoff"></div>
              </div>
            </div>
          </div>

          <div id="target-wrap" class="hidden" style="margin-bottom: 12px;">
            <label id="target-label" for="target">Destination</label>
            <input id="target" name="target" type="text" aria-describedby="receiver-note"
              autocapitalize="none" spellcheck="false" enterkeyhint="go" disabled />
          </div>

          <details class="transfer-options">
            <summary>Custom pack title</summary>
            <div>
              <label for="title">Title</label>
              <input id="title" name="title" type="text" placeholder="Keep original pack title" />
            </div>
          </details>

          <div class="actions">
            <button class="primary" id="convert-btn" type="submit">Export pack</button>
            <button class="secondary" id="track-btn" type="button" aria-describedby="tracking-schedule">Track pack</button>
          </div>
        </fieldset>
      </form>

      <div id="convert-status" class="status" role="status"></div>
      <button class="secondary" id="retry-providers" type="button" hidden>Retry loading providers</button>
      <progress id="upload-progress" class="upload-progress" max="100" aria-label="Uploading file" hidden></progress>
    </section>

    <section class="card hidden" id="result-card">
      <p class="result-meta" id="result-previous" hidden>Previous result</p>
      <div class="section-head result-head">
        <h2 id="result-title" tabindex="-1">Export ready</h2>
        <span class="result-meta" id="result-meta"></span>
      </div>
      <div id="result-publish"></div>
      <div id="result-downloads" class="download-list"></div>
      <div id="result-previews"></div>
      <button class="secondary" id="result-choose-pack" type="button" hidden>Choose another pack</button>
    </section>

    <section class="card" id="tracked-section"${requireAuth ? " hidden" : ""}>
      <div class="section-head">
        <h2 id="tracked-heading" tabindex="-1">Tracked packs</h2>
        <button class="secondary" id="sync-all-btn" type="button" disabled>Sync all</button>
      </div>
      <p class="hint" id="tracking-schedule">${trackingSchedule}</p>
      <div class="status" id="tracked-status" role="status"></div>
      <div class="status" id="tracked-refresh-status" role="status"></div>
      <button class="secondary" id="retry-tracked" type="button" hidden>Retry loading tracked packs</button>
      <div id="tracked-list" role="group" aria-labelledby="tracked-heading"></div>
    </section>`}
    </main>
    <footer class="page-footer">
      <a href="/support" class="header-link">Support</a>
      <a href="/privacy" class="header-link">Privacy policy</a>
    </footer>
  </div>

  <script>
    const tokenKey = "sticker-fiesta-session";
    const exportKey = "sticker-fiesta-last-export";
    const uploadLimit = ${MAX_PACK_BYTES};
    const uploadLimitLabel = (uploadLimit / (1024 * 1024)) + " MiB";
    const packLinkMatchers = ${JSON.stringify(PACK_LINK_MATCHERS.map(([source, pattern]) => [source, pattern.source, pattern.flags]))}
      .map(([source, pattern, flags]) => [source, new RegExp(pattern, flags)]);
    const sharedPackLink = ${SHARED_PACK_LINK};
    const sharedLinkPunctuation = ${SHARED_LINK_PUNCTUATION};
    const multipleLinksMessage = "Enter one pack link at a time.";
    const sourceLabels = new Map(${JSON.stringify(SOURCE_CATALOG.map(({ id, label }) => [id, label]))});
    const receiverLabels = new Map(${JSON.stringify(RECEIVER_CATALOG.map(({ id, label }) => [id, label]))});
    const state = {
      mode: "link", busy: false, sampleLoading: false, receiver: "", providers: null, referenceIssue: "",
      receiverDrafts: new Map(), targetDrafts: new Map(),
      token: sessionStorage.getItem(tokenKey) || "", sessionRevision: 0,
      resultView: null, uploadToken: "", archiveChoiceCount: 0, transferredChoices: new Set(),
      trackedBusy: false, trackedLoading: false, trackedRefreshFailed: false,
      trackedCount: 0, trackedButtons: [], trackedExportViews: new Map(),
    };

    class SessionChangedError extends Error {}
    class TrackedPackBusyError extends Error {}

    const $ = (id) => document.getElementById(id);
    const accountPage = ${accountPage};
    const requiresSignIn = document.body?.dataset.requiresSignIn === "true";
    const canTransfer = () => !requiresSignIn || Boolean(state.token);
    let signInAttempt = null;

    function setStatus(msg, kind = "info", id = "convert-status") {
      const el = $(id);
      el.className = msg ? "status " + kind : "status";
      el.textContent = msg;
    }

    function showRequestError(error, id) {
      if (!(error instanceof SessionChangedError)) setStatus(error.message, "error", id);
    }

    function renderSession(user) {
      $("auth-bar").classList.toggle("hidden", !accountPage && !requiresSignIn && !state.token);
      $("sign-in-btn").classList.toggle("hidden", Boolean(state.token));
      $("sign-out-btn").classList.toggle("hidden", !state.token);
      if (accountPage) {
        $("delete-account-btn").classList.toggle("hidden", !state.token);
      } else {
        const available = canTransfer();
        $("transfer-sign-in-note").hidden = available;
        $("transfer-section").hidden = !available;
        $("tracked-section").hidden = !available;
        updateTrackedControls();
      }
      const name = user?.name || user?.username;
      setStatus(state.token ? (name ? "Signed in as " + name : "Signed in with Telegram") : "", "info", "auth-status");
    }

    function setSession(token, user) {
      state.sessionRevision++;
      state.token = token;
      sessionStorage.removeItem(exportKey);
      if (token) sessionStorage.setItem(tokenKey, token);
      else sessionStorage.removeItem(tokenKey);
      if (accountPage) {
        renderSession(user);
        return;
      }
      state.trackedBusy = false;
      state.trackedLoading = false;
      state.trackedRefreshFailed = false;
      state.trackedCount = 0;
      state.trackedButtons = [];
      state.trackedExportViews.clear();
      state.receiverDrafts.clear();
      state.targetDrafts.clear();
      state.receiver = "";
      $("target").value = "";
      setUploadPackChoices([]);
      $("tracked-list").innerHTML = "";
      clearResult();
      setStatus("", "info", "tracked-status");
      setStatus("", "info", "tracked-refresh-status");
      $("retry-tracked").hidden = true;
      $("upload-progress").hidden = true;
      if (state.providers) {
        loadReceivers();
        setStatus("");
      }
      renderSession(user);
    }

    async function apiJson(path, options, fallback, sessionBound = true) {
      const revision = state.sessionRevision;
      const token = sessionBound ? state.token : "";
      const { uploadProgress, publishing, ...requestOptions } = options || {};
      const headers = new Headers(requestOptions.headers);
      if (token) headers.set("Authorization", "Bearer " + token);
      let res;
      let data;
      try {
        const request = { ...requestOptions, headers };
        res = await (uploadProgress ? uploadResponse(path, request, uploadProgress) : fetch(path, request));
        data = await res.json().catch(() => null);
      } catch (error) {
        throw new Error(fallback, { cause: error });
      } finally {
        if (sessionBound && revision !== state.sessionRevision) throw new SessionChangedError();
      }
      if (res.status === 401 && token) setSession("");
      if (res.status === 409 && data?.busy === true) throw new TrackedPackBusyError(data.error || fallback);
      if (publishing && res.status >= 500) throw new Error(fallback);
      if (!res.ok || !data) throw Object.assign(new Error(data?.error || fallback), {
        status: res.status, packChoices: res.status === 422 ? data?.pack_choices : undefined,
        uploadToken: res.status === 422 && typeof data?.upload_token === "string" ? data.upload_token : "",
        uploadExpired: res.status === 404 && data?.upload_expired === true,
      });
      if (publishing && (typeof data.publish_result !== "string" || !data.publish_result.trim())) throw new Error(fallback);
      return data;
    }

    function uploadResponse(path, request, updateProgress) {
      return new Promise((resolve, reject) => {
        const xhr = new XMLHttpRequest();
        xhr.upload.onprogress = (event) => {
          if (event.lengthComputable && event.total > 0) updateProgress(100 * event.loaded / event.total);
        };
        xhr.upload.onload = () => updateProgress(null);
        xhr.open(request.method, path);
        xhr.responseType = "json";
        for (const [name, value] of request.headers) xhr.setRequestHeader(name, value);
        xhr.onload = () => resolve({
          status: xhr.status,
          ok: xhr.status >= 200 && xhr.status < 300,
          json: async () => xhr.response,
        });
        xhr.onerror = xhr.onabort = () => reject(new Error("Upload interrupted."));
        xhr.send(request.body);
      });
    }

    function finishSignIn(attempt) {
      if (signInAttempt !== attempt) return;
      signInAttempt = null;
      $("auth-link").classList.add("hidden");
      $("auth-link").href = "";
      $("cancel-sign-in-btn").classList.add("hidden");
      $("sign-in-btn").disabled = false;
    }

    $("sign-in-btn").onclick = async () => {
      if (signInAttempt) return;
      const attempt = { controller: new AbortController(), nonce: "" };
      signInAttempt = attempt;
      const { signal } = attempt.controller;
      const button = $("sign-in-btn");
      const link = $("auth-link");
      button.disabled = true;
      $("cancel-sign-in-btn").classList.remove("hidden");
      setStatus("Starting Telegram sign-in…", "info", "auth-status");
      try {
        const challenge = await apiJson("/api/auth/telegram/start", { method: "POST", signal }, "Could not start Telegram sign-in.");
        if (signInAttempt !== attempt) return;
        attempt.nonce = challenge.nonce;
        link.href = challenge.bot_url;
        link.classList.remove("hidden");
        setStatus("Open Telegram and tap Start to sign in.", "info", "auth-status");
        const pollUrl = "/api/auth/telegram/poll?nonce=" + encodeURIComponent(challenge.nonce);
        while (signInAttempt === attempt) {
          const result = await apiJson(pollUrl, { signal }, "Could not check Telegram sign-in.");
          if (signInAttempt !== attempt) return;
          if (result.status === "approved") {
            setSession(result.session_token, result.user);
            finishSignIn(attempt);
            if (!accountPage && requiresSignIn &&
                [document.body, button, link, $("cancel-sign-in-btn")].includes(document.activeElement)) {
              $("transfer-heading").focus();
            }
            await refreshTracked();
            break;
          }
          if (result.status !== "pending") throw new Error("Telegram sign-in expired. Try again.");
          await new Promise((resolve) => setTimeout(resolve, 1500));
        }
      } catch (err) {
        if (signInAttempt === attempt) showRequestError(err, "auth-status");
      } finally {
        finishSignIn(attempt);
      }
    };

    $("cancel-sign-in-btn").onclick = async () => {
      const attempt = signInAttempt;
      if (!attempt) return;
      finishSignIn(attempt);
      attempt.controller.abort();
      setStatus("Telegram sign-in stopped.", "info", "auth-status");
      if (attempt.nonce) {
        await apiJson("/api/auth/telegram/cancel", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ nonce: attempt.nonce }),
        }, "Could not invalidate the sign-in link.", false).catch(() => {});
      }
    };

    $("sign-out-btn").onclick = async () => {
      const button = $("sign-out-btn");
      const restoreFocus = document.activeElement === button;
      button.disabled = true;
      try {
        await apiJson("/api/auth/logout", { method: "POST" }, "Could not sign out.");
        setSession("");
        if (restoreFocus && (document.activeElement === button || document.activeElement === document.body)) {
          $("sign-in-btn").focus();
        }
        await refreshTracked();
      } catch (err) {
        showRequestError(err, "auth-status");
      } finally {
        button.disabled = false;
      }
    };

    async function deleteAccount() {
      if (!window.confirm("Delete your Sticker Fiesta account? This removes linked sign-ins, tracked packs, and exports from the server. Packs saved on your device stay on your device.")) return;
      const button = $("delete-account-btn");
      const restoreFocus = document.activeElement === button;
      button.disabled = true;
      try {
        await apiJson("/api/auth/account", { method: "DELETE" }, "Could not delete your account.");
        setSession("");
        setStatus("Account deleted.", "info", "auth-status");
        if (restoreFocus && (document.activeElement === document.body || document.activeElement === button)) {
          $("sign-in-btn").focus();
        }
      } catch (err) {
        showRequestError(err, "auth-status");
      } finally {
        button.disabled = false;
      }
    }

    function fmtSize(bytes) {
      if (bytes < 1024) return bytes + " B";
      if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + " KB";
      return (bytes / (1024 * 1024)).toFixed(2) + " MB";
    }

    function checkStatus(ts) {
      return ts ? "Last checked " + new Date(ts * 1000).toLocaleString() : "Never checked";
    }

    function receiverDetails(id) {
      return state.providers?.receivers.find((item) => item.id === id);
    }

    function currentReceiver() {
      return receiverDetails($("receiver").value);
    }

    function currentSource() {
      return state.providers?.sources.find((item) => item.id === $("source").value);
    }

    function transferIsAvailable() {
      return canTransfer() && currentReceiver()?.configured &&
        (state.mode === "upload" ? !state.sampleLoading && $("upload-file").files?.length && !uploadIssue() &&
          ($("upload-pack-field").hidden || $("upload-pack").value)
          : currentSource()?.configured && !state.referenceIssue);
    }

    function uploadIssue() {
      const file = $("upload-file").files?.[0];
      if (!file) return "";
      if (file.size === 0) return "This file is empty. Choose another file.";
      if (file.size > uploadLimit) return "This file exceeds " + uploadLimitLabel + ". Choose a smaller file.";
      return "";
    }

    function updateUploadNote() {
      const issue = uploadIssue();
      const note = $("upload-note");
      note.textContent = issue || "Maximum upload size: " + uploadLimitLabel + ".";
      note.classList.toggle("invalid", Boolean(issue));
      $("upload-file").setAttribute("aria-invalid", String(Boolean(issue)));
      updateTransferButtons();
    }

    function updateUploadFormatSummary() {
      const format = $("upload-source");
      const override = format.value && format.value !== "files" ? format.selectedOptions[0]?.textContent : "";
      $("upload-format-summary").textContent = override ? "Archive format: " + override : "Archive format options";
    }

    function setUploadPackChoices(choices, token = "") {
      state.uploadToken = token;
      state.archiveChoiceCount = choices.length;
      state.transferredChoices.clear();
      const field = $("upload-pack-field");
      const picker = $("upload-pack");
      field.hidden = !choices.length;
      picker.disabled = field.hidden;
      picker.required = !field.hidden;
      picker.innerHTML = "";
      if (!field.hidden) {
        for (const { id, label, sticker_count: count } of [{ id: "", label: "Choose a pack" }, ...choices]) {
          const option = document.createElement("option");
          option.value = id;
          option.textContent = Number.isSafeInteger(count) && count > 0
            ? label + " · " + count + (count === 1 ? " sticker" : " stickers") : label;
          picker.appendChild(option);
        }
      }
      picker.value = "";
    }

    function updateTransferButtons() {
      const available = Boolean(transferIsAvailable());
      const convert = $("convert-btn");
      const action = currentReceiver()?.category === "publish" ? "Publish" : "Export";
      const choosing = state.mode === "upload" && !$("upload-pack-field").hidden;
      convert.textContent = action + (choosing ? " selected pack" : " pack");
      convert.disabled = !available;
      const total = state.archiveChoiceCount;
      const transferred = state.transferredChoices.size;
      const remaining = total - transferred;
      const note = $("upload-pack-note");
      const summary = !total ? "" : !transferred ? total + " packs in this archive."
        : remaining ? remaining + " of " + total + " packs left to transfer."
        : "All " + total + " packs transferred.";
      if (note.textContent !== summary) note.textContent = summary;
      $("result-choose-pack").hidden = !choosing || !state.resultView?.archiveSelection || !transferred || remaining <= 0;
      $("result-choose-pack").disabled = state.busy;
      $("track-btn").disabled = !available || state.trackedBusy || state.trackedLoading ||
        Boolean(currentReceiver()?.tracking_issue);
    }

    function appendProviderOptions(select, choices, preferred) {
      select.innerHTML = "";
      const available = choices.filter((item) => item.configured);
      const needsSetup = choices.filter((item) => !item.configured);
      const groups = available.length && needsSetup.length
        ? [{ label: "Available", options: available }, { label: "Setup required", options: needsSetup }]
        : [{ options: choices }];
      for (const group of groups) {
        const parent = group.label ? document.createElement("optgroup") : select;
        if (group.label) parent.label = group.label;
        for (const { id, label, configured } of group.options) {
          const option = document.createElement("option");
          option.value = id;
          option.textContent = label + (configured ? "" : " (setup required)");
          parent.appendChild(option);
        }
        if (group.label) select.appendChild(parent);
      }
      select.value = choices.find(({ id }) => id === preferred)?.id || (available[0] || choices[0])?.id || "";
    }

    function setupNote(info) {
      const missing = info.env_vars.filter((name) => !state.providers.env[name]);
      return "Server setup required." +
        (missing.length ? " Ask the server operator to configure " + missing.join(", ") + "." : "");
    }

    function updateReceiverUI() {
      const info = currentReceiver();
      $("receiver-handoff").textContent = info?.configured ? info.handoff || "" : "";
      if (!info) {
        $("receiver-note").textContent = "";
        updateTransferButtons();
        return;
      }
      $("receiver-note").textContent = info.configured
        ? [info.description, state.mode === "link" && info.tracking_issue].filter(Boolean).join(" ")
        : setupNote(info);
      const publish = info.category === "publish";
      const showTarget = publish && info.configured;
      $("target-wrap").classList.toggle("hidden", !showTarget);
      const target = $("target");
      const hadTarget = !target.disabled;
      if (state.receiver !== info.id || hadTarget !== showTarget) {
        if (state.receiver && hadTarget) state.targetDrafts.set(state.receiver, target.value);
        target.value = showTarget ? (state.targetDrafts.get(info.id) ?? "") : "";
      }
      state.receiver = info.id;
      state.receiverDrafts.set($("transfer-action").value, info.id);
      target.disabled = !showTarget;
      target.required = showTarget;
      $("target-label").textContent = info.target_label || "Destination";
      target.placeholder = info.target_hint || "";
      updateTransferButtons();
    }

    function loadReceivers() {
      if (!state.providers) return;
      const action = $("transfer-action");
      const canPublish = state.providers.receivers.some((item) => item.category === "publish" && item.configured);
      $("transfer-action-field").hidden = !canPublish;
      if (!canPublish) action.value = "export";
      const publish = action.value === "publish";
      const choices = state.providers.receivers.filter((item) => (item.category === "publish") === publish);
      appendProviderOptions($("receiver"), choices, state.receiverDrafts.get(action.value));
      updateReceiverUI();
    }

    function updateSourceUI() {
      const info = currentSource();
      $("reference-label").textContent = info?.reference_label || "Pack link or ID";
      $("reference").placeholder = info?.hint || "";
      $("source-note").textContent = [info && !info.configured ? setupNote(info) : "", info?.description]
        .filter(Boolean).join(" ");
      updateTransferButtons();
    }

    function findPackLinks(text) {
      const value = text.trim();
      const sourceFor = (link) => packLinkMatchers.find(([, pattern]) => pattern.test(link))?.[0];
      const source = sourceFor(value);
      if (source) return [{ source, link: value }];

      const links = [];
      for (const [, url] of value.matchAll(sharedPackLink)) {
        const link = url.replace(sharedLinkPunctuation, "");
        const source = sourceFor(link);
        if (source) links.push({ source, link });
      }
      return links;
    }

    function packReferenceIssue(links, source) {
      if (links.length > 1) return multipleLinksMessage;
      const provider = links[0]?.source;
      if (provider && source && provider !== source) {
        return "Choose " + (sourceLabels.get(provider) || provider) + " as the source for this link.";
      }
      return "";
    }

    function updatePackReference(detectSource = true) {
      const field = $("reference");
      const links = findPackLinks(field.value);
      const source = $("source");
      if (detectSource && links.length === 1 && state.providers?.sources.some(({ id }) => id === links[0].source)) {
        source.value = links[0].source;
      }
      const issue = packReferenceIssue(links, source.value);
      state.referenceIssue = issue;
      field.setCustomValidity(issue);
      field.setAttribute("aria-invalid", String(Boolean(issue)));
      $("reference-note").textContent = issue;
      updateSourceUI();
    }

    function receiverLabel(id) {
      return receiverLabels.get(id) || id;
    }

    function publicationLink(result) {
      if (!result?.startsWith("https://") || /[\\s\\\\]/.test(result)) return null;
      try {
        const url = new URL(result);
        return url.username || url.password ? null : url.href;
      } catch {
        return null;
      }
    }

    function renderPublication(root, receiver, result) {
      const href = publicationLink(result);
      root.className = href ? "actions" : result ? "status info" : "";
      root.innerHTML = "";
      root.textContent = href ? "" : result || "";
      if (!href) return;

      const link = document.createElement("a");
      link.href = href;
      link.target = "_blank";
      link.rel = "noopener noreferrer";
      link.className = "btn-primary";
      const app = { telegram: "Telegram", discord: "Discord" }[receiver];
      link.textContent = app ? "Open in " + app : "Open published pack";
      link.setAttribute("aria-label", link.textContent + " (opens in a new tab)");
      root.appendChild(link);
      return link;
    }

    function stickerRangeLabel(range) {
      return "Stickers " + range.first + "–" + range.last;
    }

    function downloadLink(url) {
      const link = document.createElement("a");
      link.href = url;
      link.target = "_blank";
      link.rel = "noopener";
      return link;
    }

    function renderDownloads(root, data, { tracked = false, partsOpen = false } = {}) {
      root.innerHTML = "";
      const focusTargets = new Map();
      const files = data.files || [];
      const splitWhatsApp = data.receiver === "whatsapp" && data.part_count > 1;
      let parts = root;
      let details;
      if (data.bundle_url) {
        const bundle = downloadLink(data.bundle_url);
        bundle.className = "btn-primary";
        bundle.textContent = splitWhatsApp ? "Download collection (.zip)" : "Download all files (.zip)";
        root.appendChild(bundle);
        focusTargets.set("bundle", bundle);

        details = document.createElement("details");
        details.className = "download-parts";
        details.open = partsOpen;
        const summary = document.createElement("summary");
        const label = splitWhatsApp ? "Individual parts" : "Download individual files";
        summary.textContent = label + " (" + files.length + ")";
        details.appendChild(summary);
        focusTargets.set("part-list", summary);
        parts = document.createElement("div");
        parts.className = "download-list";
        details.appendChild(parts);
      }

      for (const file of files) {
        const link = downloadLink(file.url);
        // Content-Disposition names the attachment while allowing missing files to open the recovery page.
        link.className = details ? "btn-secondary" : "btn-primary";
        const label = data.receiver === "mobile" ? "Download Sticker Fiesta pack"
          : file.part_number ? "Download Part " + file.part_number : "Download " + file.download_name;
        const range = data.part_ranges?.[file.part_number - 1];
        const stickers = range ? " · " + stickerRangeLabel(range)
          : file.sticker_count ? " · " + file.sticker_count + " stickers" : "";
        link.textContent = label + stickers + " (" + fmtSize(file.size) + ")";
        parts.appendChild(link);
        const key = file.part_number ? "part:" + file.part_number : "file:" + (file.name || file.download_name);
        focusTargets.set(key, link);
      }
      const incompleteParts = splitWhatsApp && files.length < data.part_count;
      if (incompleteParts || data.missing_file_count) {
        const note = document.createElement("p");
        note.className = "hint download-handoff";
        const availability = incompleteParts ? files.length + " of " + data.part_count + " parts are available."
          : files.length ? "Some download files are unavailable." : "This download is unavailable.";
        note.textContent = availability + (tracked ? " Use Sync now to restore the missing files."
          : " Export the pack again to restore the missing files.");
        root.appendChild(note);
      }
      if (files.length && data.handoff) {
        const note = document.createElement("p");
        note.className = "hint download-handoff";
        const unzip = details && !splitWhatsApp ? "Unzip the download before opening the files. " : "";
        note.textContent = unzip + data.handoff;
        root.appendChild(note);
      }
      if (details) root.appendChild(details);
      return {
        details,
        keyForFocus(active) {
          for (const [key, element] of focusTargets) {
            if (element === active) return key;
          }
        },
        focusTarget(key) {
          const target = focusTargets.get(key);
          if (target && details && parts.contains(target)) details.open = true;
          return target || focusTargets.get("part-list") || focusTargets.values().next().value;
        },
      };
    }

    function renderStickerPreviews(root, data, existing) {
      if (!data.previews?.length) return;
      if (existing) {
        existing.update(data);
        if (existing.details.parentElement !== root) root.appendChild(existing.details);
        return existing;
      }

      const pageSize = 12;
      let start = 0;
      let stickerCount = 0;
      let allPreviews = [];
      let partRanges = [];
      let partFiles = [];
      let previews = [];
      const details = document.createElement("details");
      details.className = "sticker-previews";
      const summary = document.createElement("summary");
      details.appendChild(summary);
      const filterLabel = document.createElement("label");
      filterLabel.className = "preview-part";
      filterLabel.textContent = "WhatsApp part";
      const filter = document.createElement("select");
      filterLabel.appendChild(filter);
      details.appendChild(filterLabel);
      const selectedDownload = document.createElement("p");
      selectedDownload.className = "preview-download";
      selectedDownload.setAttribute("role", "status");
      details.appendChild(selectedDownload);

      const controls = document.createElement("div");
      controls.className = "preview-pages";
      const previous = document.createElement("button");
      previous.type = "button";
      previous.className = "secondary";
      previous.textContent = "Previous";
      previous.setAttribute("aria-label", "Previous sticker previews");
      const range = document.createElement("span");
      range.setAttribute("role", "status");
      const next = document.createElement("button");
      next.type = "button";
      next.className = "secondary";
      next.textContent = "Next";
      next.setAttribute("aria-label", "Next sticker previews");
      for (const control of [previous, range, next]) controls.appendChild(control);
      details.appendChild(controls);

      const grid = document.createElement("div");
      grid.className = "preview-grid";
      details.appendChild(grid);
      const coverage = document.createElement("p");
      coverage.className = "hint preview-coverage";
      coverage.setAttribute("role", "status");
      details.appendChild(coverage);

      function renderPage() {
        grid.innerHTML = "";
        const end = Math.min(start + pageSize, previews.length);
        for (const { url, number } of previews.slice(start, end)) {
          const img = document.createElement("img");
          img.alt = "Sticker " + number + " of " + stickerCount;
          img.loading = "lazy";
          img.decoding = "async";
          img.src = url;
          grid.appendChild(img);
        }
        previous.disabled = start === 0;
        next.disabled = end === previews.length;
        range.textContent = previews.length ? (start + 1) + "–" + end + " of " + previews.length : "";
      }

      const inPart = ({ number }, part) => number >= part.first && number <= part.last;

      function renderPartDownload() {
        const number = Number(filter.value);
        selectedDownload.hidden = !partRanges[number - 1];
        selectedDownload.textContent = "";
        if (selectedDownload.hidden) return;
        const file = partFiles.find((file) => file.part_number === number);
        if (!file) {
          selectedDownload.textContent = "Part " + number + " download unavailable.";
          return;
        }
        const link = downloadLink(file.url);
        link.textContent = "Download Part " + number;
        selectedDownload.appendChild(link);
      }

      function applyFilter() {
        const part = partRanges[Number(filter.value) - 1];
        previews = part ? allPreviews.filter((preview) => inPart(preview, part)) : allPreviews;
        const total = part ? part.last - part.first + 1 : stickerCount;
        controls.hidden = previews.length <= pageSize;
        coverage.hidden = previews.length >= total;
        coverage.textContent = coverage.hidden ? "" : previews.length
          ? "Showing " + previews.length + " of " + total + " stickers."
          : "No previews are available for this part.";
        const lastPage = Math.floor(Math.max(0, previews.length - 1) / pageSize) * pageSize;
        start = Math.min(start, lastPage);
        renderPartDownload();
        if (details.open) renderPage();
      }

      function update(latest) {
        const urls = latest.previews;
        summary.textContent = urls.length === 1 ? "View sticker preview" : "View " + urls.length + " sticker previews";
        summary.setAttribute("aria-label", summary.textContent + " for " + latest.title);
        partFiles = latest.files || [];
        const ranges = latest.part_ranges || [];
        if (stickerCount === latest.sticker_count && allPreviews.length === urls.length &&
            allPreviews.every(({ url }, index) => url === urls[index]) && partRanges.length === ranges.length &&
            partRanges.every(({ first, last }, index) => first === ranges[index].first && last === ranges[index].last)) {
          renderPartDownload();
          return;
        }

        allPreviews = urls.map((url, index) => {
          const match = /([0-9]+)[.]png$/.exec(url);
          return { url, number: (match ? Number(match[1]) : index) + 1 };
        });
        stickerCount = latest.sticker_count;
        partRanges = ranges;
        const selected = filter.value;
        filter.innerHTML = "";
        const option = (value, label) => {
          const item = document.createElement("option");
          item.value = value;
          item.textContent = label;
          filter.appendChild(item);
        };
        option("", "All stickers");
        for (const [index, part] of partRanges.entries()) {
          const value = String(index + 1);
          option(value, "Part " + value + " · " + stickerRangeLabel(part));
        }
        filterLabel.hidden = !partRanges.length;
        filter.value = partRanges[Number(selected) - 1] ? selected : "";
        if (filter.value !== selected) start = 0;
        applyFilter();
      }

      filter.onchange = () => {
        start = 0;
        applyFilter();
      };
      previous.onclick = () => {
        start -= pageSize;
        renderPage();
        if (previous.disabled) next.focus();
      };
      next.onclick = () => {
        start += pageSize;
        renderPage();
        if (next.disabled) previous.focus();
      };
      details.ontoggle = () => {
        if (details.open) renderPage();
        else grid.innerHTML = "";
      };
      update(data);
      root.appendChild(details);
      return {
        details, update,
        captureFocus(active, fallback = "tracked-heading") {
          if (!details.contains(active)) return;
          const wasDownload = selectedDownload.contains(active);
          return () => {
            if (!details.isConnected) {
              $(fallback).focus();
              return;
            }
            const target = wasDownload ? selectedDownload.querySelector("a") : active;
            if (target && !target.disabled && !target.closest("[hidden]")) target.focus({ preventScroll: true });
            else (filterLabel.hidden ? summary : filter).focus({ preventScroll: true });
          };
        },
      };
    }

    function clearResult() {
      state.resultView = null;
      $("result-card").classList.add("hidden");
      $("result-previous").hidden = true;
      $("result-choose-pack").hidden = true;
      for (const id of ["result-title", "result-meta", "result-publish"]) $(id).textContent = "";
      for (const id of ["result-downloads", "result-previews"]) $(id).innerHTML = "";
    }

    function renderResult(data, previous = null, archiveSelection = previous?.archiveSelection || false) {
      $("result-card").classList.remove("hidden");
      $("result-previous").hidden = true;
      $("result-title").textContent = data.title;
      const partsLabel = data.part_count > 1 ? \` · \${data.part_count} parts\` : "";
      const stickerLabel = data.sticker_count === 1 ? " sticker" : " stickers";
      $("result-meta").textContent = data.sticker_count + stickerLabel + partsLabel + " · " + receiverLabel(data.receiver);

      const publication = renderPublication($("result-publish"), data.receiver, data.publish_result);
      const downloads = renderDownloads($("result-downloads"), data, { partsOpen: previous?.downloads.details?.open });

      const previews = $("result-previews");
      const existing = previous?.gallery;
      if (!existing || !data.previews?.length) previews.innerHTML = "";
      const gallery = renderStickerPreviews(previews, data, existing);
      state.resultView = { data, downloads, gallery, publication, archiveSelection };
      updateTransferButtons();
      if (data.token) sessionStorage.setItem(exportKey, data.token);
    }

    async function restoreLastExport(refresh = false) {
      if (!canTransfer()) return;
      const token = sessionStorage.getItem(exportKey);
      if (!token || !/^[A-Za-z0-9_-]{16,64}$/.test(token)) return;
      const previous = state.resultView;
      if (previous && (!refresh || previous.data.token !== token)) return;
      const stillCurrent = () => token === sessionStorage.getItem(exportKey) && previous === state.resultView;
      try {
        const data = await apiJson("/api/exports/" + token, {}, "Could not load the last export.");
        if (!stillCurrent() || (previous && JSON.stringify(previous.data) === JSON.stringify(data))) return;
        const active = document.activeElement;
        const downloadKey = previous?.downloads.keyForFocus(active);
        const restoreFocus = active && previous?.gallery?.captureFocus(active, "result-title");
        renderResult(data, previous);
        if (document.activeElement === document.body) {
          if (active && active === previous?.publication) {
            (state.resultView.publication || $("result-title")).focus({ preventScroll: true });
          } else if (downloadKey) {
            (state.resultView.downloads.focusTarget(downloadKey) || $("result-title")).focus({ preventScroll: true });
          } else restoreFocus?.();
        }
        $("result-previous").hidden = !state.busy;
      } catch (error) {
        if (error.status !== 404 || !stillCurrent()) return;
        sessionStorage.removeItem(exportKey);
        const active = document.activeElement;
        const wasInResult = active && $("result-card").contains(active);
        clearResult();
        if (!state.busy) setStatus("Last export is no longer available. Export the pack again.");
        if (wasInResult) $("transfer-heading").focus();
      }
    }

    async function loadProviders() {
      const data = await apiJson("/api/providers", {}, "Could not load providers.", false);
      state.providers = data;

      const source = $("source");
      const previousSource = source.value;
      appendProviderOptions(source, data.sources, previousSource);
      loadReceivers();
      updatePackReference(!previousSource || source.value !== previousSource);
      $("transfer-fields").disabled = false;
    }

    async function refreshProviders() {
      const retry = $("retry-providers");
      if (retry.disabled) return;
      const restoreFocus = document.activeElement === retry;
      retry.disabled = true;
      setStatus("Loading providers…");
      try {
        await loadProviders();
        retry.hidden = true;
        setStatus("");
      } catch (err) {
        showRequestError(err);
        retry.hidden = false;
      } finally {
        retry.disabled = false;
        if (restoreFocus && (document.activeElement === retry || document.activeElement === document.body)) {
          const input = $(state.mode === "upload" ? "upload-file" : "reference");
          (retry.hidden ? input : retry).focus();
        }
      }
    }

    async function loadTracked() {
      const data = await apiJson("/api/tracked", {}, "Could not load tracked packs.");
      state.trackedCount = data.items.length;
      const previousViews = state.trackedExportViews;
      state.trackedExportViews = new Map();
      const root = $("tracked-list");
      const active = document.activeElement;
      let restoreFocus;
      if (active && active !== document.body) {
        for (const [id, { downloads, gallery, publication }] of previousViews) {
          if (active === publication) {
            restoreFocus = () => {
              const next = state.trackedExportViews.get(id)?.publication;
              (next || $("tracked-heading")).focus({ preventScroll: true });
            };
            break;
          }
          const key = downloads.keyForFocus(active);
          if (key) {
            restoreFocus = () => {
              const next = state.trackedExportViews.get(id)?.downloads.focusTarget(key);
              (next || $("tracked-heading")).focus({ preventScroll: true });
            };
            break;
          }
          restoreFocus = gallery?.captureFocus(active);
          if (restoreFocus) break;
        }
      }
      state.trackedButtons = [];
      root.innerHTML = "";
      if (!data.items.length) {
        const empty = document.createElement("p");
        empty.className = "hint";
        empty.style.margin = "8px 0 0";
        empty.textContent = "Enter a pack link or ID and select Track pack.";
        root.appendChild(empty);
        if (document.activeElement === document.body) restoreFocus?.();
        return;
      }
      for (const item of data.items) {
        const box = document.createElement("div");
        box.className = "tracked-item";
        const statusId = "tracked-pack-status-" + item.id;

        const top = document.createElement("div");
        top.className = "tracked-top";

        const info = document.createElement("div");
        const title = document.createElement("div");
        title.className = "tracked-title";
        title.textContent = item.title;
        const meta = document.createElement("div");
        meta.className = "tracked-meta";
        const targetText = item.target ? \` (\${item.target})\` : "";
        const source = sourceLabels.get(item.source) || item.source;
        const route = \`\${source} → \${receiverLabel(item.receiver)}\${targetText}\`;
        const count = item.sticker_count > 0
          ? item.sticker_count + (item.sticker_count === 1 ? " sticker" : " stickers") : "";
        meta.textContent = [route, count, checkStatus(item.last_checked_at),
          item.from_telegram_bot ? "Tracked in Telegram" : ""].filter(Boolean).join(" · ");
        info.append(title, meta);

        const btns = document.createElement("div");
        btns.style.display = "flex";
        btns.style.gap = "6px";
        const syncBtn = document.createElement("button");
        syncBtn.id = "tracked-sync-" + item.id;
        syncBtn.type = "button";
        syncBtn.className = "secondary";
        syncBtn.textContent = "Sync now";
        syncBtn.setAttribute("aria-label", "Sync now: " + item.title);
        syncBtn.onclick = () => runTrackedOperation(async (report) => {
          report("Checking " + item.title + "…");
          let out;
          try {
            out = await apiJson(\`/api/tracked/\${item.id}/sync\`, { method: "POST" }, "Sync failed.");
          } catch (err) {
            if (err instanceof TrackedPackBusyError) {
              report(err.message);
              return;
            }
            if (!(err instanceof SessionChangedError)) await refreshTracked();
            throw err;
          }
          const title = out.tracked?.title || item.title;
          const message = out.repaired ? "Restored downloads for " + title + "."
            : out.changed ? "Updated " + title + "." : title + " is up to date.";
          await refreshTracked();
          report(message);
        }, syncBtn, "Syncing…", statusId);
        const delBtn = document.createElement("button");
        delBtn.id = "tracked-remove-" + item.id;
        delBtn.type = "button";
        delBtn.className = "danger";
        delBtn.textContent = "Remove";
        delBtn.setAttribute("aria-label", "Remove: " + item.title);
        delBtn.onclick = () => runTrackedOperation(async () => {
          await apiJson(\`/api/tracked/\${item.id}\`, { method: "DELETE" }, "Could not remove the tracked pack.");
          setStatus("Stopped tracking " + item.title + ".", "info", "tracked-status");
          await refreshTracked();
        }, delBtn, "Removing…", statusId);
        btns.append(syncBtn, delBtn);
        state.trackedButtons.push(syncBtn, delBtn);
        top.append(info, btns);
        box.appendChild(top);

        const status = document.createElement("div");
        status.id = statusId;
        status.className = item.last_error ? "status error" : "status";
        status.textContent = item.last_error || "";
        status.setAttribute("role", "status");
        box.appendChild(status);
        if (item.latest_export) {
          if (item.last_error) {
            const previousExport = document.createElement("p");
            previousExport.className = "result-meta tracked-previous";
            previousExport.textContent = "Last successful export";
            box.appendChild(previousExport);
          }
          const previous = previousViews.get(item.id);
          let publication;
          if (item.latest_export.publish_result) {
            const result = document.createElement("div");
            publication = renderPublication(result, item.latest_export.receiver, item.latest_export.publish_result);
            box.appendChild(result);
          }
          const dls = document.createElement("div");
          dls.className = "download-list";
          const downloads = renderDownloads(dls, item.latest_export, {
            tracked: true, partsOpen: previous?.downloads.details?.open,
          });
          box.appendChild(dls);
          const gallery = renderStickerPreviews(box, item.latest_export, previous?.gallery);
          state.trackedExportViews.set(item.id, { downloads, gallery, publication });
        }
        root.appendChild(box);
      }
      if (document.activeElement === document.body) restoreFocus?.();
    }

    async function refreshTracked() {
      if (accountPage || !canTransfer() || state.trackedLoading) return;
      const revision = state.sessionRevision;
      state.trackedLoading = true;
      setStatus("Loading tracked packs…", "info", "tracked-refresh-status");
      updateTrackedControls();
      try {
        await loadTracked();
        if (revision !== state.sessionRevision) return;
        state.trackedRefreshFailed = false;
        setStatus("", "info", "tracked-refresh-status");
      } catch (err) {
        if (revision !== state.sessionRevision) return;
        state.trackedRefreshFailed = true;
        showRequestError(err, "tracked-refresh-status");
      } finally {
        if (revision === state.sessionRevision) {
          state.trackedLoading = false;
          $("retry-tracked").hidden = !state.trackedRefreshFailed;
          updateTrackedControls();
        }
      }
    }

    async function retryTracked() {
      if (state.trackedBusy || state.trackedLoading || !state.trackedRefreshFailed) return;
      const button = $("retry-tracked");
      const revision = state.sessionRevision;
      const restoreFocus = document.activeElement === button;
      await refreshTracked();
      if (restoreFocus && revision === state.sessionRevision &&
          (document.activeElement === button || document.activeElement === document.body)) {
        (state.trackedRefreshFailed ? button : $("tracked-heading")).focus();
      }
    }

    function updateTrackedControls() {
      const disabled = !canTransfer() || state.trackedBusy || state.trackedLoading ||
        state.trackedRefreshFailed || state.trackedCount === 0;
      for (const button of state.trackedButtons) button.disabled = disabled;
      $("sync-all-btn").disabled = disabled;
      $("retry-tracked").disabled = state.trackedBusy || state.trackedLoading;
      updateTransferButtons();
    }

    async function runTrackedOperation(work, control, activityLabel, statusId) {
      if (!canTransfer() || state.trackedBusy || state.trackedLoading || (control && state.trackedRefreshFailed)) return;
      const revision = state.sessionRevision;
      const report = (message, kind = "info") => {
        if (revision !== state.sessionRevision) return;
        setStatus(message, kind, statusId && $(statusId) ? statusId : "tracked-status");
      };
      const restoreFocus = control && document.activeElement === control;
      const originalLabel = control?.textContent;
      if (control) {
        control.textContent = activityLabel;
        control.setAttribute("aria-busy", "true");
      }
      state.trackedBusy = true;
      updateTrackedControls();
      if (statusId) setStatus("", "info", "tracked-status");
      try {
        await work(report);
      } catch (err) {
        if (!(err instanceof SessionChangedError)) report(err.message, "error");
      } finally {
        if (control) {
          control.textContent = originalLabel;
          control.setAttribute("aria-busy", "false");
        }
        if (revision === state.sessionRevision) {
          state.trackedBusy = false;
          updateTrackedControls();
          if (restoreFocus && (document.activeElement === control || document.activeElement === document.body)) {
            const replacement = $(control.id);
            const next = state.trackedRefreshFailed ? $("retry-tracked")
              : replacement && state.trackedCount ? replacement : $("tracked-heading");
            next.focus();
          }
        }
      }
    }

    function setSourceMode(mode) {
      state.mode = mode;
      for (const option of ["link", "upload"]) {
        const selected = mode === option;
        const button = $("tab-" + option);
        button.classList.toggle("active", selected);
        button.setAttribute("aria-pressed", String(selected));
        $("pane-" + option).classList.toggle("hidden", !selected);
      }
      const upload = mode === "upload";
      $("reference").disabled = upload;
      $("upload-file").disabled = !upload;
      $("upload-pack").disabled = !upload || $("upload-pack-field").hidden;
      $("track-btn").classList.toggle("hidden", upload);
      updateReceiverUI();
    }

    async function loadSamplePack(event) {
      if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey ||
          typeof DataTransfer !== "function" || typeof File !== "function") return;
      event.preventDefault();
      if (state.busy || state.sampleLoading) return;
      const link = event.currentTarget;
      const input = $("upload-file");
      const format = $("upload-source");
      const originalFile = input.files?.[0];
      const originalFormat = format.value;
      const label = link.textContent;
      const revision = state.sessionRevision;
      const stillCurrent = () => revision === state.sessionRevision && !state.busy && state.mode === "upload" &&
        input.files?.[0] === originalFile && format.value === originalFormat;
      state.sampleLoading = true;
      setSourceMode("upload");
      link.textContent = "Loading sample…";
      link.setAttribute("aria-busy", "true");
      try {
        const response = await fetch(link.href);
        if (!response.ok) throw new Error("Sample download failed.");
        const data = await response.blob();
        if (!stillCurrent()) return;
        const transfer = new DataTransfer();
        transfer.items.add(new File([data], link.pathname.split("/").pop(), { type: data.type }));
        input.files = transfer.files;
        format.value = "files";
        setUploadPackChoices([]);
        updateUploadFormatSummary();
        updateUploadNote();
        setStatus("");
        if (document.activeElement === link || document.activeElement === document.body) input.focus();
      } catch {
        if (stillCurrent()) setStatus("Couldn’t load the sample pack. Try again.", "error");
      } finally {
        state.sampleLoading = false;
        link.textContent = label;
        link.removeAttribute("aria-busy");
        updateTransferButtons();
      }
    }

    function pastePackReference(event) {
      const clipboard = event.clipboardData?.getData("text/plain") || "";
      const links = findPackLinks(clipboard);
      if (!links.length) return;
      event.preventDefault();
      $("reference").value = links.length > 1 ? clipboard.trim().replace(/[\\r\\n\\u2028\\u2029]+/g, " ") : links[0].link;
      updatePackReference();
    }

    function destinationInput() {
      const receiver = currentReceiver();
      if (!receiver) throw new Error("Choose a destination.");
      const target = receiver.category === "publish" ? $("target").value.trim() : "";
      if (receiver.category === "publish" && !target) throw new Error("Enter a destination target.");
      return { receiver: receiver.id, target };
    }

    function linkInput() {
      const reference = $("reference").value.trim();
      if (!reference) throw new Error("Enter a pack link or ID.");
      const source = $("source").value;
      const links = findPackLinks(reference);
      const issue = packReferenceIssue(links, source);
      if (issue) throw new Error(issue);
      return { source, reference: links[0]?.link ?? reference };
    }

    async function runFormOperation(message, work) {
      if (state.busy || !transferIsAvailable() || !$("convert-form").reportValidity()) return;
      const active = document.activeElement;
      state.busy = true;
      let needsPackSelection = false;
      $("result-previous").hidden = false;
      const controls = ["transfer-fields", "tab-link", "tab-upload"];
      for (const id of controls) $(id).disabled = true;
      $("result-choose-pack").disabled = true;
      setStatus(message);
      try {
        await work();
      } catch (err) {
        if (state.mode === "upload" && Array.isArray(err.packChoices) && err.packChoices.length) {
          setUploadPackChoices(err.packChoices, err.uploadToken);
          updateTransferButtons();
          setStatus("");
          needsPackSelection = true;
        } else {
          showRequestError(err);
        }
      } finally {
        state.busy = false;
        $("upload-progress").hidden = true;
        for (const id of controls) $(id).disabled = false;
        updateTransferButtons();
        if (needsPackSelection) $("upload-pack").focus();
        else if (active && active !== document.body && document.activeElement === document.body && canTransfer()) active.focus();
      }
    }

    async function exportUploadedPack(destination, title, publish, message, fallback, selection) {
      const file = $("upload-file").files[0];
      if (!file) throw new Error("Choose a sticker file or pack archive first.");
      const token = state.uploadToken;
      if (selection && token && !state.transferredChoices.has(selection)) {
        try {
          const { upload_token: continuedToken, ...result } = await apiJson("/api/upload/select", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ upload_token: token, selection, ...destination, title }),
            publishing: publish,
          }, fallback);
          state.uploadToken = continuedToken === token ? token : "";
          return result;
        } catch (error) {
          if (!error.uploadExpired) throw error;
          state.uploadToken = "";
          if (publish) throw new Error("This upload expired. Check the destination before trying again.");
        }
      }
      setStatus("Uploading file…");
      const progress = $("upload-progress");
      const revision = state.sessionRevision;
      progress.setAttribute("aria-label", "Uploading file");
      progress.removeAttribute("value");
      progress.hidden = false;
      const params = new URLSearchParams({
        filename: file.name,
        source: $("upload-source").value,
        ...destination,
        title,
        ...(selection ? { selection } : { hold_for_selection: "1" }),
      });
      return apiJson("/api/upload?" + params.toString(), {
        method: "POST",
        headers: { "Content-Type": "application/octet-stream" },
        body: file,
        publishing: publish,
        uploadProgress(value) {
          if (revision !== state.sessionRevision) return;
          if (value === null) {
            progress.removeAttribute("value");
            progress.setAttribute("aria-label", message);
            setStatus(message);
          } else {
            progress.value = value;
          }
        },
      }, fallback);
    }

    function convertPack(event) {
      event.preventDefault();
      const publish = currentReceiver()?.category === "publish";
      const message = publish ? "Publishing sticker pack…" : "Preparing sticker export…";
      const fallback = publish
        ? "Publishing could not be confirmed. Check the destination before trying again."
        : "Couldn't complete the export. Check your connection and try again.";
      return runFormOperation(message, async () => {
        const destination = destinationInput();
        const title = $("title").value.trim();
        const selection = state.mode === "upload" ? $("upload-pack").value : "";
        let data;
        if (state.mode === "upload") {
          data = await exportUploadedPack(destination, title, publish, message, fallback, selection);
        } else {
          const input = { ...linkInput(), ...destination, title };
          data = await apiJson("/api/convert", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify(input),
            publishing: publish,
          }, fallback);
        }
        if (typeof data.title !== "string") throw new Error(fallback);
        if (selection) state.transferredChoices.add(selection);
        renderResult(data, null, Boolean(selection));
        setStatus("");
        $("result-title").focus();
      });
    }

    function trackPack() {
      if (state.mode !== "link" || currentReceiver()?.tracking_issue) return;
      return runTrackedOperation(() => runFormOperation("Tracking and checking the pack…", async () => {
        const data = await apiJson("/api/tracked", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ ...linkInput(), ...destinationInput() }),
        }, "Could not track pack.");
        if (data.export) renderResult(data.export);
        if (data.busy) setStatus("Pack is already tracked and syncing.");
        else if (data.repaired) setStatus("Restored downloads for " + data.tracked.title + ".");
        else setStatus(data.error ? "Tracked, but sync failed: " + data.error : "Pack is now tracked.",
          data.error ? "error" : "info");
        await refreshTracked();
      }));
    }

    const syncAll = () => runTrackedOperation(async () => {
      if (!state.trackedCount) return;
      setStatus("Checking all tracked packs…", "info", "tracked-status");
      const data = await apiJson("/api/tracked/sync-all", { method: "POST" }, "Sync all failed.");
      const packCount = (count) => count + (count === 1 ? " pack" : " packs");
      const repaired = data.repaired || 0;
      const updated = data.updated - repaired;
      const current = data.checked - data.updated - data.failed;
      const summary = [];
      if (updated > 0) summary.push("Updated " + packCount(updated) + ".");
      if (repaired > 0) summary.push("Restored downloads for " + packCount(repaired) + ".");
      if (current > 0) summary.push(packCount(current) + (current === 1 ? " was" : " were") + " up to date.");
      if (data.failed) summary.push("Could not sync " + packCount(data.failed) + ".");
      if (data.in_progress) {
        summary.push(packCount(data.in_progress) + " already syncing.");
      }
      if (data.duplicates) {
        summary.push("Skipped " + data.duplicates + (data.duplicates === 1 ? " duplicate rule." : " duplicate rules."));
      }
      setStatus(summary.join(" ") || "No tracked packs to check.", data.failed ? "error" : "info", "tracked-status");
      await refreshTracked();
    }, $("sync-all-btn"), "Syncing…");

    if (accountPage) {
      $("delete-account-btn").onclick = deleteAccount;
    } else {
      $("tab-link").onclick = () => setSourceMode("link");
      $("retry-providers").onclick = refreshProviders;
      $("retry-tracked").onclick = retryTracked;
      $("tab-upload").onclick = () => setSourceMode("upload");
      const sample = $("try-sample-pack");
      if (sample) sample.onclick = loadSamplePack;
      $("source").onchange = () => updatePackReference(false);
      $("reference").oninput = () => updatePackReference();
      $("reference").onpaste = pastePackReference;
      $("upload-file").onchange = () => {
        setUploadPackChoices([]);
        updateUploadNote();
      };
      $("upload-source").onchange = () => {
        setUploadPackChoices([]);
        updateUploadFormatSummary();
        updateTransferButtons();
      };
      $("upload-pack").onchange = updateTransferButtons;
      $("result-choose-pack").onclick = () => {
        $("upload-pack").value = "";
        updateTransferButtons();
        $("upload-pack").focus();
      };
      updateUploadFormatSummary();
      $("transfer-action").onchange = loadReceivers;
      $("receiver").onchange = updateReceiverUI;
      $("convert-form").onsubmit = convertPack;
      $("track-btn").onclick = trackPack;
      $("sync-all-btn").onclick = syncAll;
    }
    renderSession();
    globalThis.addEventListener?.("pageshow", async (event) => {
      if (!event.persisted) return;
      if ((sessionStorage.getItem(tokenKey) || "") !== state.token) {
        location.reload();
      } else if (!accountPage && !state.busy && !state.trackedBusy) {
        await Promise.all([refreshTracked(), restoreLastExport(true)]);
      }
    });
    const verifySession = state.token
      ? apiJson("/api/auth/me", {}, "Could not verify your account.")
        .then(({ user }) => renderSession(user))
        .catch((err) => showRequestError(err, "auth-status"))
      : Promise.resolve();
    accountPage ? verifySession : Promise.all([verifySession, refreshProviders(), refreshTracked(), restoreLastExport()]);
  </script>
</body>
</html>
`;
}

const DOWNLOAD_UNAVAILABLE_HTML = `${pageHead("Download unavailable · Sticker Fiesta")}
<body>
  <div class="wrap">
    <header>
      <div class="brand">
        <div class="logo" aria-hidden="true">SF</div>
        <strong>Sticker Fiesta</strong>
      </div>
    </header>
    <main class="card">
      <h1>Download unavailable</h1>
      <p id="return-to-original-tab" hidden>Your transfer is still open in its original tab.</p>
      <p>Use <strong>Sync now</strong> for a tracked pack, or export the pack again.</p>
      <div class="actions"><a id="return-to-transfers" href="/" class="btn-primary">Open Sticker Fiesta</a></div>
    </main>
  </div>
  <script>
    const previousPage = document.referrer ? new URL(document.referrer) : null;
    if (previousPage?.origin === location.origin &&
        (previousPage.pathname === "/" || previousPage.pathname === "/index.html")) {
      const link = document.getElementById("return-to-transfers");
      if (history.length > 1) {
        link.textContent = "Back to transfers";
        link.onclick = (event) => {
          if (event.button !== 0 || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;
          event.preventDefault();
          history.back();
        };
      } else {
        document.getElementById("return-to-original-tab").hidden = false;
      }
    }
  </script>
</body>
</html>
`;

const DOWNLOAD_UNAVAILABLE_PAYLOAD: CachedPayload = { raw: Buffer.from(DOWNLOAD_UNAVAILABLE_HTML, "utf8") };

function isCompressibleType(contentType: string): boolean {
  return contentType.startsWith("text/html") || contentType.startsWith("application/json");
}

function selectCompression(acceptEncoding: string | string[] | undefined): "br" | "gzip" | null {
  if (!acceptEncoding) return null;
  const header = Array.isArray(acceptEncoding) ? acceptEncoding.join(",") : acceptEncoding;
  if (!header) return null;
  const brMatch = BR_ENCODING_RE.exec(header);
  if (brMatch && (brMatch[1] === undefined || Number(brMatch[1]) > 0)) return "br";
  const gzipMatch = GZIP_ENCODING_RE.exec(header);
  if (gzipMatch && (gzipMatch[1] === undefined || Number(gzipMatch[1]) > 0)) return "gzip";
  return null;
}

function withVaryAcceptEncoding(headers: Record<string, string>): Record<string, string> {
  const existing = headers.Vary;
  if (!existing) return { ...headers, Vary: "Accept-Encoding" };
  if (existing.toLowerCase().includes("accept-encoding")) return headers;
  return { ...headers, Vary: `${existing}, Accept-Encoding` };
}

function send(response: ServerResponse, status: number, body: string | Uint8Array, contentType: string,
  headers: Record<string, string> = {}, acceptEncoding?: string | string[]): void {
  let outBody: string | Uint8Array = body;
  let outHeaders = headers;
  if (acceptEncoding && isCompressibleType(contentType)) {
    const byteLen = typeof body === "string" ? Buffer.byteLength(body) : body.length;
    if (byteLen >= COMPRESS_THRESHOLD_BYTES) {
      const encoding = selectCompression(acceptEncoding);
      if (encoding) {
        const rawBuf = typeof body === "string"
          ? Buffer.from(body, "utf8")
          : Buffer.isBuffer(body)
            ? body
            : Buffer.from(body.buffer, body.byteOffset, body.byteLength);
        outBody = encoding === "br" ? brotliCompressSync(rawBuf, BROTLI_OPTIONS) : gzipSync(rawBuf, { level: 6 });
        outHeaders = { ...withVaryAcceptEncoding(headers), "Content-Encoding": encoding };
      }
    }
  }
  response.writeHead(status, {
    "Content-Type": contentType,
    "Content-Length": typeof outBody === "string" ? Buffer.byteLength(outBody) : outBody.length,
    "X-Content-Type-Options": "nosniff",
    "Cache-Control": "no-store",
    ...outHeaders,
  }).end(outBody);
}

function sendCached(response: ServerResponse, status: number, payload: CachedPayload, contentType: string,
  headers: Record<string, string> = {}, acceptEncoding?: string | string[]): void {
  let outBody = payload.raw;
  let outHeaders = headers;
  if (acceptEncoding && isCompressibleType(contentType) && payload.raw.length >= COMPRESS_THRESHOLD_BYTES) {
    const encoding = selectCompression(acceptEncoding);
    if (encoding === "br") {
      outBody = payload.br ?? (payload.br = brotliCompressSync(payload.raw, BROTLI_OPTIONS));
      outHeaders = { ...withVaryAcceptEncoding(headers), "Content-Encoding": "br" };
    } else if (encoding === "gzip") {
      outBody = payload.gzip ?? (payload.gzip = gzipSync(payload.raw, { level: 6 }));
      outHeaders = { ...withVaryAcceptEncoding(headers), "Content-Encoding": "gzip" };
    }
  }
  response.writeHead(status, {
    "Content-Type": contentType,
    "Content-Length": outBody.length,
    "X-Content-Type-Options": "nosniff",
    "Cache-Control": "no-store",
    ...outHeaders,
  }).end(outBody);
}

function downloadUnavailable(request: IncomingMessage, response: ServerResponse, error: string): void {
  const weights = new Map<string, number>();
  for (const range of request.headers.accept?.split(",") ?? []) {
    const [type, ...parameters] = range.toLowerCase().split(";").map((part) => part.trim());
    const quality = parameters.find((parameter) => parameter.startsWith("q="));
    const weight = quality === undefined ? 1 : Number(quality.slice(2));
    if (weight > 0 && weight <= 1) weights.set(type, Math.max(weights.get(type) ?? 0, weight));
  }
  const headers = { Vary: "Accept", "Referrer-Policy": "no-referrer" };
  if ((weights.get("text/html") ?? 0) > (weights.get("application/json") ?? 0)) {
    sendCached(response, 404, DOWNLOAD_UNAVAILABLE_PAYLOAD, "text/html; charset=utf-8", headers);
  } else {
    send(response, 404, JSON.stringify({ error }), "application/json; charset=utf-8", headers);
  }
}

function originAllowed(request: IncomingMessage): boolean {
  const { origin, host, "sec-fetch-site": site } = request.headers;
  if (site === "cross-site" || site === "same-site") return false;
  if (!origin) return true;
  if (!host) return false;
  try {
    const parsed = new URL(origin);
    if (parsed.origin !== origin || !["http:", "https:"].includes(parsed.protocol)) return false;
    // Browsers attest the public scheme through Fetch Metadata when a reverse proxy terminates HTTPS.
    const protocol = site === "same-origin" ? parsed.protocol : "http:";
    return parsed.origin === new URL(`${protocol}//${host}`).origin;
  } catch {
    return false;
  }
}

function declaredBodyLength(request: IncomingMessage, limit: number): number {
  const rawLength = request.headers["content-length"];
  if (!rawLength || !DIGITS_ONLY_RE.test(rawLength)) throw new TransferError("Missing Content-Length header.");
  const length = Number(rawLength);
  if (length > limit) throw new TransferError(`Request body exceeds ${limit} bytes.`);
  return length;
}

async function readBody(request: IncomingMessage, limit: number): Promise<Buffer> {
  const length = declaredBodyLength(request, limit);
  const chunks: Buffer[] = [];
  for await (const chunk of request) chunks.push(chunk as Buffer);
  return chunks.length === 1 && chunks[0].length === length ? chunks[0] : Buffer.concat(chunks, length);
}

async function readJson(request: IncomingMessage): Promise<Record<string, unknown>> {
  const body = await readBody(request, MAX_JSON_BYTES);
  let data: unknown;
  try {
    data = JSON.parse(UTF8_FATAL_DECODER.decode(body));
  } catch {
    throw new TransferError("Invalid JSON request body.");
  }
  if (!data || typeof data !== "object" || Array.isArray(data)) throw new TransferError("Expected a JSON object.");
  return data as Record<string, unknown>;
}

function storeLink(value: string | undefined, fallback: string): string {
  const url = URL.parse(value?.trim() ?? "");
  return url?.protocol === "https:" ? url.href : fallback;
}

function text(value: unknown, fallback = ""): string {
  return typeof value === "string" ? value.trim() || fallback : fallback;
}

async function download(response: ServerResponse, name: string, body: AsyncIterable<Uint8Array> | undefined,
  length?: number): Promise<void> {
  const type = name.endsWith(".stickerfiesta") ? STICKER_FIESTA_PACK_MIME
    : name.endsWith(".zip") ? "application/zip" : "application/octet-stream";
  const ascii = name.replace(ASCII_FILENAME_RE, "_");
  response.writeHead(200, {
    "Content-Type": type,
    "X-Content-Type-Options": "nosniff",
    "Cache-Control": "no-store",
    "Referrer-Policy": "no-referrer",
    ...(length === undefined ? {} : { "Content-Length": length }),
    "Content-Disposition": `attachment; filename="${ascii}"; filename*=UTF-8''${encodeURIComponent(name).replace(RFC5987_ENCODE_RE,
      (character) => `%${character.charCodeAt(0).toString(16).toUpperCase()}`)}`,
  });
  if (body) await pipeline(body, response);
  else response.end();
}

export interface WebServerDeps {
  host?: string;
  requireAuth?: boolean;
  publicConfig?: Partial<PublicServerConfig>;
  verifyTurnstile?: TurnstileVerifier;
  telegramBot?: Pick<StickerFiestaBot, "handleUpdate">;
  telegramWebhookSecret?: string;
  syncIntervalMinutes?: number;
  fetchBotUsername?: () => Promise<string>;
  fetchStickerSet?: (name: string) => Promise<RawTelegramStickerSet>;
  fetchStickerFile?: (fileId: string) => Promise<Buffer>;
}

function bearerToken(request: IncomingMessage): string {
  const header = request.headers.authorization;
  if (typeof header !== "string") return "";
  const match = BEARER_TOKEN_RE.exec(header.trim());
  return match?.[1] ?? "";
}

async function resolveBotUsername(store: FiestaStore, deps: WebServerDeps): Promise<string> {
  const fromEnv = (process.env.TELEGRAM_BOT_USERNAME ?? "").trim().replace(LEADING_AT_RE, "");
  if (BOT_USERNAME_RE.test(fromEnv)) return fromEnv;
  const cached = store.getState("telegram_bot_username").trim().replace(LEADING_AT_RE, "");
  if (BOT_USERNAME_RE.test(cached)) return cached;
  const fetched = await (deps.fetchBotUsername ?? fetchTelegramBotUsername)();
  store.setState("telegram_bot_username", fetched);
  return fetched;
}

async function handleRequest(store: FiestaStore, pendingUploads: PendingArchiveUploads, request: IncomingMessage, response: ServerResponse,
  deps: WebServerDeps, requireAuth: boolean, publicConfig: PublicServerConfig, rateLimiter: SlidingRateLimiter,
  telegramCache: { sets: TelegramProxyCache; files: TelegramProxyCache }): Promise<void> {
  const acceptEncoding = request.headers["accept-encoding"];
  const json = (status: number, data: object | null) =>
    send(response, status, JSON.stringify(data), "application/json; charset=utf-8", undefined, acceptEncoding);
  const method = request.method;
  if ((method === "POST" || method === "DELETE") && !originAllowed(request)) {
    json(403, { error: "Cross-origin requests are not allowed." });
    return;
  }
  const rawUrl = request.url ?? "/";
  const queryIndex = rawUrl.indexOf("?");
  const path = queryIndex === -1
    ? (rawUrl.startsWith("/") ? rawUrl : new URL(rawUrl, "http://localhost").pathname)
    : (rawUrl.startsWith("/") ? rawUrl.slice(0, queryIndex) : new URL(rawUrl, "http://localhost").pathname);
  let cachedSearchParams: URLSearchParams | null = null;
  const searchParams = (): URLSearchParams => {
    if (cachedSearchParams === null) {
      cachedSearchParams = new URLSearchParams(queryIndex === -1 ? "" : rawUrl.slice(queryIndex + 1));
    }
    return cachedSearchParams;
  };
  if (path === "/api/info" && (method === "GET" || method === "HEAD")) {
    return json(200, buildInstanceInfo(publicConfig));
  }
  if (publicConfig.publicMode && path.startsWith("/api/") && path !== "/api/health" && path !== "/api/ready" && path !== "/api/info" && path !== "/api/telegram/webhook") {
    const clientIp = extractClientIp(request, publicConfig);
    const isSessionEndpoint = path === "/api/session";
    const isFileDownload = path === "/api/telegram/file" || path.startsWith("/api/telegram/cover/") || path.startsWith("/api/exports/");
    const bucket = isSessionEndpoint ? `session:${clientIp}` : isFileDownload ? `file:${clientIp}` : `api:${clientIp}`;
    const limit = isSessionEndpoint
      ? publicConfig.sessionRateLimitMax
      : isFileDownload
        ? publicConfig.rateLimitMax * 20
        : publicConfig.rateLimitMax;
    const windowSeconds = isSessionEndpoint ? publicConfig.sessionRateLimitWindowSeconds : publicConfig.rateLimitWindowSeconds;
    const rateResult = rateLimiter.check(bucket, limit, windowSeconds);
    applyRateLimitHeaders(response, rateResult);
    if (!rateResult.allowed) {
      return json(429, { error: "Too many requests. Please slow down and try again shortly." });
    }
  }
  if (path === "/api/session" && method === "POST") {
    if (!publicConfig.turnstileSitekey || !publicConfig.turnstileSecret) {
      return json(404, { error: "Turnstile session authentication is not enabled on this instance." });
    }
    const input = await readJson(request);
    const turnstileToken = text(input.turnstile_token ?? input.token);
    if (!turnstileToken) return json(400, { error: "Missing Turnstile verification token." });
    const clientIp = extractClientIp(request, publicConfig);
    const verify = deps.verifyTurnstile ?? defaultTurnstileVerifier;
    const ok = await verify(turnstileToken, clientIp, publicConfig.turnstileSecret);
    if (!ok) return json(401, { error: "Turnstile verification failed." });
    const issued = signPublicJwt(publicConfig.jwtSecret, publicConfig.jwtLifetimeSeconds);
    return json(200, { token: issued.token, exp: issued.exp });
  }
  if (path === SAMPLE_PACK_ROUTE && !requireAuth && (method === "GET" || method === "HEAD") && hasSamplePack()) {
    const sample = await getSamplePackBuffer();
    return send(response, 200, sample, STICKER_FIESTA_PACK_MIME, {
      "Content-Disposition": 'attachment; filename="' + SAMPLE_PACK_FILENAME + '"',
    });
  }
  if (path === "/privacy" && (method === "GET" || method === "HEAD")) {
    const policy = await getPrivacyPolicyPayload();
    return sendCached(response, 200, policy, "text/html; charset=utf-8", {
      "Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'",
    }, acceptEncoding);
  }
  if (path === "/support" && (method === "GET" || method === "HEAD")) {
    return sendCached(response, 200, renderSupportPage(), "text/html; charset=utf-8", {
      "Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'",
    }, acceptEncoding);
  }
  const openPackMatch = path.startsWith("/open/pack/") ? OPEN_PACK_ROUTE_RE.exec(path) : null;
  if (openPackMatch && (method === "GET" || method === "HEAD")) {
    const packName = openPackMatch[1];
    const deepLink = `stickerfiesta://pack/${encodeURIComponent(packName)}`;
    const appStoreUrl = storeLink(process.env.APP_STORE_URL, "https://apps.apple.com/search?term=Sticker+Fiesta");
    const playStoreUrl = storeLink(process.env.PLAY_STORE_URL, "https://play.google.com/store/apps/details?id=dev.stickerfiesta.stickers");
    const html = `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>Open in Sticker Fiesta</title>
  <style>
    body { font-family: -apple-system, BlinkMacSystemFont, sans-serif; background: #fefaf0; color: #2e1c14; display: flex; align-items: center; justify-content: center; min-height: 100vh; margin: 0; padding: 24px; text-align: center; }
    .card { max-width: 360px; background: #fff; border-radius: 20px; padding: 28px 24px; box-shadow: 0 10px 30px rgba(0,0,0,0.08); }
    a.btn { display: inline-block; margin-top: 16px; background: #7c3aed; color: #fff; text-decoration: none; font-weight: 600; padding: 14px 24px; border-radius: 14px; }
    .stores { margin-top: 18px; font-size: 13px; color: #6e5a4f; }
    .stores a { color: #7c3aed; text-decoration: none; font-weight: 600; }
  </style>
</head>
<body>
  <div class="card">
    <h2>Opening Sticker Fiesta…</h2>
    <p>Pack: <strong>${packName}</strong></p>
    <a id="open-btn" class="btn" href="${deepLink}" target="_top" rel="noopener">Open in Sticker Fiesta</a>
    <p class="stores">Don’t have the app yet?<br />
      <a id="app-store" href="${appStoreUrl.replaceAll("&", "&amp;").replaceAll('"', "&quot;")}">App Store</a> · <a id="play-store" href="${playStoreUrl.replaceAll("&", "&amp;").replaceAll('"', "&quot;")}">Google Play</a>
    </p>
  </div>
  <script>
    var deepLink = ${JSON.stringify(deepLink)};
    var appStoreUrl = document.getElementById("app-store").href;
    var playStoreUrl = document.getElementById("play-store").href;
    var ua = navigator.userAgent || "";
    var isAndroid = /Android/i.test(ua);
    var isIOS = /iPhone|iPad|iPod/i.test(ua);
    var storeUrl = isAndroid ? playStoreUrl : (isIOS ? appStoreUrl : "");
    var appOpened = false;
    document.addEventListener("visibilitychange", function () {
      if (document.hidden) appOpened = true;
    });
    window.addEventListener("pagehide", function () { appOpened = true; });
    function openApp() {
      window.location.href = deepLink;
      if (storeUrl) {
        setTimeout(function () {
          if (!appOpened && !document.hidden) {
            window.location.href = storeUrl;
          }
        }, 1500);
      }
    }
    document.getElementById("open-btn").addEventListener("click", function (e) {
      e.preventDefault();
      openApp();
    });
    openApp();
  </script>
</body>
</html>`;
    return send(response, 200, html, "text/html; charset=utf-8", undefined, acceptEncoding);
  }
  const isExportPath = path.startsWith("/api/exports/");
  const fileMatch = isExportPath ? EXPORT_FILE_ROUTE_RE.exec(path) : null;
  const bundleMatch = isExportPath && !fileMatch ? EXPORT_BUNDLE_ROUTE_RE.exec(path) : null;
  const exportMatch = method === "GET" && isExportPath && !fileMatch && !bundleMatch ? EXPORT_RECORD_ROUTE_RE.exec(path) : null;
  const downloadMetadata = method === "HEAD" && Boolean(fileMatch || bundleMatch);
  const trackingRoute = path === "/api/tracked" || path.startsWith("/api/tracked/");
  const protectedRoute = path === "/api/convert" || path === "/api/upload" || path === "/api/upload/select" ||
    trackingRoute || Boolean(exportMatch);
  const stickerSetMatch = path.startsWith("/api/telegram/sticker-set/") ? TELEGRAM_STICKER_SET_ROUTE_RE.exec(path) : null;
  const coverMatch = path.startsWith("/api/telegram/cover/") ? TELEGRAM_COVER_ROUTE_RE.exec(path) : null;
  const publicApiRoute = protectedRoute || stickerSetMatch || coverMatch || path === "/api/telegram/file";
  const publicAuthorized = publicConfig.publicMode && verifyPublicAuthorization(request, publicConfig);
  const rawToken = bearerToken(request);
  const session = rawToken ? store.getAuthSession(rawToken) : null;
  if (publicConfig.publicMode && publicApiRoute && publicConfig.authRequired && !publicAuthorized && !session) {
    return json(401, { error: "Valid API key or session token required." });
  }
  const sessionRequired = !publicConfig.publicMode && protectedRoute && (requireAuth || request.headers.authorization !== undefined);
  const signInRequired = () => json(401, { error: "Sign in with Telegram first." });
  if ((sessionRequired || (publicConfig.publicMode && trackingRoute)) && !session) return signInRequired();
  const ownerId = session?.user.id;
  const scope = ownerId === undefined ? { chatId: "" } : { accountId: ownerId };
  async function withSession(work: () => void | Promise<void>) {
    if (!session) return work();
    if (await store.withAuthSession(session, work) === null) return signInRequired();
  }
  if (method === "GET" || downloadMetadata) {
    if (path === "/" || path === "/index.html" || path === "/account") {
      if (path !== "/account" && process.env.DISABLE_WEBAPP === "1") {
        send(response, 404, "Not found.", "text/plain; charset=utf-8");
        return;
      }
      const html = getWebPagePayload(requireAuth, path === "/account", deps.syncIntervalMinutes);
      sendCached(response, 200, html, "text/html; charset=utf-8", undefined, acceptEncoding);
      return;
    }
    if (path === "/api/health") return json(200, { ok: true });
    if (path === "/api/ready") {
      if (publicConfig.publicMode) {
        return json(200, { ok: true, mode: "public" });
      }
      const recentPoll = store.hasRecentTelegramPoll();
      const ready = !requireAuth || recentPoll;
      return json(ready ? 200 : 503, { ok: ready, telegram_poll_recent: recentPoll });
    }
    if (path === "/api/providers") return json(200, providersPayload(publicConfig.publicMode));
    if (path === "/api/auth/telegram/poll") {
      const nonce = (searchParams().get("nonce") ?? "").trim();
      if (!nonce) return json(400, { error: "Missing login nonce." });
      return json(200, store.pollAuthChallenge(nonce));
    }
    if (path === "/api/auth/me") {
      if (!session) return json(401, { error: "Sign in with Telegram first." });
      return json(200, {
        user: session.user,
        linked_services: [
          {
            provider: "telegram",
            handle: session.user.username ? `@${session.user.username}` : session.user.name || String(session.user.id),
            linked: true,
          },
        ],
        available_services: [
          { provider: "telegram", label: "Telegram", available: true },
          { provider: "whatsapp", label: "WhatsApp", available: false },
          { provider: "signal", label: "Signal", available: false },
        ],
      });
    }
    if (stickerSetMatch) {
      if (!publicAuthorized && !session) return signInRequired();
      const name = stickerSetMatch[1];
      const body = await telegramCache.sets.get(name, async () => {
        const set = await (deps.fetchStickerSet ?? fetchTelegramStickerSetRaw)(name);
        return Buffer.from(JSON.stringify(set));
      });
      return send(response, 200, body, "application/json; charset=utf-8", undefined, acceptEncoding);
    }
    if (coverMatch) {
      if (!publicAuthorized && !session) return signInRequired();
      const name = coverMatch[1];
      let png = await store.getTelegramCover(name);
      if (!png) {
        const setBody = await telegramCache.sets.get(name, async () => {
          const set = await (deps.fetchStickerSet ?? fetchTelegramStickerSetRaw)(name);
          return Buffer.from(JSON.stringify(set));
        });
        const set = JSON.parse(setBody.toString("utf8")) as RawTelegramStickerSet;
        const first = set.stickers?.[0];
        if (!first) return json(404, { error: "Sticker pack has no stickers." });
        const firstMeta = first as { thumbnail?: { file_id?: string }; thumb?: { file_id?: string } };
        const thumbId = firstMeta.thumbnail?.file_id ?? firstMeta.thumb?.file_id ?? first.file_id;
        const raw = await telegramCache.files.get(thumbId, () => (deps.fetchStickerFile ?? fetchTelegramFileRaw)(thumbId));
        const usingFull = thumbId === first.file_id;
        const format = usingFull && first.is_animated ? "tgs" : usingFull && first.is_video ? "webm" : "webp";
        if (format === "webp") {
          png = await encodeStaticPng(raw, [192, 192]);
        } else {
          const rendered = await renderFrames({ name: "cover", description: "", data: raw, format, emojis: [] }, { firstFrameOnly: true });
          const sharp = (await import("sharp")).default;
          const frame = rendered.frames[0];
          png = await sharp(frame.rgba, { raw: { width: frame.width, height: frame.height, channels: 4 } })
            .resize(192, 192, { fit: "contain", background: { r: 0, g: 0, b: 0, alpha: 0 } })
            .png()
            .toBuffer();
        }
        void store.saveTelegramCover(name, png).catch(() => {});
      }
      return send(response, 200, png, "image/png", {
        "Cache-Control": "public, max-age=86400",
        Vary: "Authorization",
      });
    }
    if (path === "/api/telegram/file") {
      if (!publicAuthorized && !session) return signInRequired();
      const fileId = (searchParams().get("file_id") ?? "").trim();
      if (!fileId || fileId.length > 512) return json(400, { error: "Missing or invalid file_id." });
      const data = await telegramCache.files.get(fileId, () => (deps.fetchStickerFile ?? fetchTelegramFileRaw)(fileId));
      return send(response, 200, data, "application/octet-stream", {
        "Cache-Control": "public, max-age=86400, immutable",
        Vary: "Authorization",
      });
    }
    if (path === "/api/tracked") {
      return json(200, { items: store.listTracked(scope).map((item) => serializeTracked(store, item)) });
    }
    if (exportMatch) {
      const record = store.getExport(exportMatch[1], ownerId ?? null);
      if (!record) return json(404, { error: "Export not found." });
      return json(200, serializeExport(store, record));
    }
    if (fileMatch) {
      const missing = () => downloadUnavailable(request, response, "Export file not found.");
      let filename: string;
      try {
        filename = decodeURIComponent(fileMatch[2]);
      } catch {
        return missing();
      }
      const file = await store.getExportFile(fileMatch[1], filename);
      if (!file) return missing();
      const handle = await open(file.path, "r").catch((error: NodeJS.ErrnoException) => {
        if (error.code !== "ENOENT") throw error;
        return null;
      });
      if (!handle) return missing();
      try {
        const info = await handle.stat();
        if (!info.isFile() || info.size !== file.size) return missing();
        const body = downloadMetadata ? undefined : handle.createReadStream();
        return await download(response, file.download_name, body, info.size);
      } finally {
        await handle.close();
      }
    }
    if (bundleMatch) {
      const bundle = await store.bundleExportZip(bundleMatch[1]);
      if (!bundle) return downloadUnavailable(request, response, "Export bundle not found.");
      return download(response, bundle.name, downloadMetadata ? undefined : bundle.body, bundle.size);
    }
    const previewMatch = isExportPath ? EXPORT_PREVIEW_ROUTE_RE.exec(path) : null;
    if (previewMatch) {
      const preview = store.getPreview(previewMatch[1], Number(previewMatch[2]));
      const data = preview ? await readFile(preview).catch(() => null) : null;
      if (!data?.length) return json(404, { error: "Preview not found." });
      return send(response, 200, data, "image/png");
    }
  }

  if (method === "POST") {
    if (path === "/api/telegram/webhook") {
      const secret = (deps.telegramWebhookSecret ?? process.env.TELEGRAM_WEBHOOK_SECRET ?? "").trim();
      if (!deps.telegramBot || !secret) {
        return json(404, { error: "Telegram webhook is not enabled on this instance." });
      }
      const provided = typeof request.headers["x-telegram-bot-api-secret-token"] === "string"
        ? request.headers["x-telegram-bot-api-secret-token"].trim()
        : "";
      const a = Buffer.from(provided);
      const b = Buffer.from(secret);
      if (a.length !== b.length || !timingSafeEqual(a, b)) {
        return json(401, { error: "Invalid Telegram webhook secret token." });
      }
      const update = await readJson(request);
      await deps.telegramBot.handleUpdate(update as Parameters<StickerFiestaBot["handleUpdate"]>[0]);
      return json(200, { ok: true });
    }
    if (path === "/api/auth/telegram/start") {
      const webhookActive = Boolean(deps.telegramBot && (deps.telegramWebhookSecret ?? process.env.TELEGRAM_WEBHOOK_SECRET ?? "").trim());
      if (!webhookActive && !store.hasRecentTelegramPoll()) {
        return json(503, { error: "Telegram sign-in requires an active bot. Run sticker-fiesta serve or start sticker-fiesta telegram-bot with the same data directory." });
      }
      const botUsername = await resolveBotUsername(store, deps);
      const challenge = store.createAuthChallenge();
      return json(200, {
        nonce: challenge.nonce,
        bot_username: botUsername,
        bot_url: `https://t.me/${botUsername}?start=login_${challenge.nonce}`,
        expires_at: challenge.expires_at,
      });
    }
    if (path === "/api/auth/logout") {
      const token = bearerToken(request);
      if (token) {
        store.revokeAuthSession(token);
        await pendingUploads.discardSession(token);
      }
      return json(200, { ok: true });
    }
    if (path === "/api/auth/telegram/cancel") {
      const nonce = text((await readJson(request)).nonce);
      if (!nonce) return json(400, { error: "Missing login nonce." });
      store.cancelAuthChallenge(nonce);
      return json(200, { ok: true });
    }
    if (path === "/api/tracked/register") {
      const input = await readJson(request);
      const reference = text(input.reference);
      if (!reference) throw new TransferError("Enter a sticker pack link or ID.");
      const title = text(input.title);
      const stickerCount = typeof input.sticker_count === "number" ? input.sticker_count : undefined;
      const chatId = ownerId === undefined ? "" : `web:${ownerId}`;
      const item = store.registerTrackedTelegramPack(reference, chatId, title, stickerCount);
      return json(200, { tracked: serializeTracked(store, item) });
    }
    if (path === "/api/convert" || path === "/api/tracked") {
      const input = await readJson(request);
      const source = text(input.source, "telegram");
      const enteredReference = text(input.reference);
      const receiver = text(input.receiver, "whatsapp");
      const target = text(input.target);
      if (!enteredReference) throw new TransferError("Enter a sticker pack link or ID.");
      if (!SOURCE_IDS.has(source)) {
        throw new TransferError("Choose a supported online source or upload a file.");
      }
      const reference = source === "whatsapp"
        ? `https://wa.me/stickerpack/${parseWhatsappLink(enteredReference)}`
        : enteredReference;
      return withSession(async () => {
        if (path === "/api/convert") {
          const record = await store.convertAndStore(source, reference, receiver, { target, title: text(input.title), ownerId });
          return json(200, serializeExport(store, record));
        }
        const chatId = ownerId === undefined ? "" : `web:${ownerId}`;
        const item = store.addTracked(source, reference, receiver, { target, chatId });
        const result = await store.syncTracked(item.id);
        return json(200, { ...serializeSync(store, result), error: result.error });
      });
    }
    if (path === "/api/upload") {
      const params = searchParams();
      const source = text(params.get("source"), "files");
      if (source !== "files" && source !== "whatsapp" && source !== "line") {
        throw new TransferError("Choose a supported upload source: files, whatsapp, or line.");
      }
      const rawName = params.get("filename") || "upload.zip";
      const filename = basename(rawName);
      if (!filename || filename === "." || filename === ".." || INVALID_UPLOAD_FILENAME_RE.test(filename)) {
        throw new TransferError("Invalid upload filename.");
      }
      const bytes = declaredBodyLength(request, MAX_PACK_BYTES);
      if (!bytes) throw new TransferError("Uploaded file is empty.");
      const temporary = await mkdtemp(join(tmpdir(), "sf-upload-"));
      let held = false;
      try {
        const uploadPath = join(temporary, filename);
        await pipeline(request, createWriteStream(uploadPath, { flags: "wx" }));
        return await withSession(async () => {
          try {
            const record = await store.convertAndStore(source, uploadPath, text(params.get("receiver"), "whatsapp"), {
              target: text(params.get("target")), title: text(params.get("title")),
              selection: params.get("selection") || undefined, ownerId,
            });
            return json(200, serializeExport(store, record));
          } catch (error) {
            if (!(error instanceof ArchiveSelectionRequired)) throw error;
            const retain = params.get("hold_for_selection") === "1" &&
              (!session || store.getAuthSession(session.token));
            const token = retain ? pendingUploads.hold({
              directory: temporary, path: uploadPath, bytes, source, ownerId, sessionToken: session?.token ?? "",
              selections: new Set(error.choices.map(({ id }) => id)),
            }) : undefined;
            held = Boolean(token);
            return json(422, { error: error.message, pack_choices: error.choices, ...(token && { upload_token: token }) });
          }
        });
      } finally {
        if (!held) await rm(temporary, { recursive: true, force: true });
      }
    }
    if (path === "/api/upload/select") {
      const input = await readJson(request);
      const token = text(input.upload_token);
      const selection = typeof input.selection === "string" ? input.selection : "";
      return withSession(async () => {
        const selected = await pendingUploads.use(token, session?.token ?? "", selection, (archive) =>
          store.convertAndStore(archive.source, archive.path, text(input.receiver, "whatsapp"), {
            target: text(input.target), title: text(input.title), selection, ownerId,
          }));
        if (!selected) return json(404, { error: "The temporary upload is no longer available.", upload_expired: true });
        if (selected.status === "busy") return json(409, { error: "A pack from this archive is still processing." });
        if (selected.status === "already-converted") return json(409, { error: "This pack was already transferred from this upload." });
        return json(200, {
          ...serializeExport(store, selected.result),
          ...(selected.hasRemaining && { upload_token: token }),
        });
      });
    }
    if (path === "/api/tracked/sync-all") {
      const results = await store.syncAll(scope);
      const inProgress = results.filter((item) => item.busy).length;
      const duplicates = results.filter((item) => item.duplicateOf).length;
      const repaired = results.filter((item) => item.repaired).length;
      return json(200, {
        checked: results.length - inProgress - duplicates,
        updated: results.filter((item) => item.changed).length,
        failed: results.filter((item) => item.error && !item.busy && !item.duplicateOf).length,
        ...(repaired ? { repaired } : {}),
        ...(inProgress ? { in_progress: inProgress } : {}),
        ...(duplicates ? { duplicates } : {}),
      });
    }
    const sync = trackingRoute ? TRACKED_SYNC_ROUTE_RE.exec(path) : null;
    if (sync) {
      if (!store.getTracked(Number(sync[1]), scope)) return json(404, { error: "Tracked pack not found." });
      const result = await store.syncTracked(Number(sync[1]));
      if (result.busy) return json(409, { error: result.error, busy: true });
      if (result.duplicateOf) return json(409, { error: result.error, duplicate_of: result.duplicateOf });
      return result.error ? json(502, { error: result.error }) : json(200, serializeSync(store, result));
    }
  }

  if (method === "DELETE") {
    if (path === "/api/auth/account") {
      const token = bearerToken(request);
      const accountId = store.getAuthSession(token)?.user.id;
      const result = store.deleteAccount(token);
      if (result === "unauthorized") return signInRequired();
      if (result === "active") {
        return json(409, { error: "Wait for your active pack transfers to finish, then try again." });
      }
      if (accountId !== undefined) await pendingUploads.discardAccount(accountId);
      return json(200, { deleted: true });
    }
    const match = trackingRoute ? TRACKED_ITEM_ROUTE_RE.exec(path) : null;
    if (match) {
      const result = store.removeTracked(Number(match[1]), scope);
      if (result === "busy") {
        return json(409, { error: "Wait for this pack to finish syncing, then try removing it again." });
      }
      return result === "removed" ? json(200, { deleted: true }) : json(404, { error: "Tracked pack not found." });
    }
  }
  json(404, { error: "Not found." });
}

export function createWebServer(store: FiestaStore, deps: WebServerDeps = {}): Server {
  const pendingUploads = new PendingArchiveUploads();
  const publicConfig = loadPublicServerConfig(deps.publicConfig);
  const rateLimiter = new SlidingRateLimiter();
  const telegramCache = {
    sets: new TelegramProxyCache(60_000, 128, 4 * 1024 * 1024),
    files: new TelegramProxyCache(86_400_000, 1024, 32 * 1024 * 1024),
  };
  const authRequired = !publicConfig.publicMode && (deps.requireAuth === true || process.env.STICKER_FIESTA_REQUIRE_AUTH === "1" ||
    (deps.host !== undefined && !LOOPBACK_HOSTS.has(deps.host.toLowerCase())));
  let cachedNonLoopback: boolean | null = null;
  const server = createServer((request, response) => {
    if (cachedNonLoopback === null) {
      const address = server.address();
      if (address !== null) {
        cachedNonLoopback = typeof address !== "string" && !LOOPBACK_HOSTS.has(address.address);
      }
    }
    let hasProxyHeader = false;
    for (let i = 0; i < PROXY_HEADERS.length; i += 1) {
      if (request.headers[PROXY_HEADERS[i]] !== undefined) {
        hasProxyHeader = true;
        break;
      }
    }
    const directLocalRequest = !hasProxyHeader && LOOPBACK_AUTHORITY.test(request.headers.host ?? "");
    const effectiveRequireAuth = !publicConfig.publicMode && (authRequired || cachedNonLoopback === true || !directLocalRequest);
    void handleRequest(store, pendingUploads, request, response, deps, effectiveRequireAuth, publicConfig, rateLimiter, telegramCache).catch((error: unknown) => {
      const expected = error instanceof TransferError;
      if (!expected) reportUnexpectedError(error, "web");
      if (response.headersSent) {
        response.destroy();
        return;
      }
      const message = expected ? error.message : "Request failed.";
      send(response, expected ? 400 : 500, JSON.stringify({ error: message }), "application/json; charset=utf-8");
    });
  });
  server.once("close", () => { void pendingUploads.close(); });
  return server;
}

export async function serveWebApp(dataDir: string, {
  host = "127.0.0.1", port = 8765, syncIntervalMinutes = 0, withTelegramBot = false, allowedUsersRaw, requireAuth,
}: {
  host?: string; port?: number; syncIntervalMinutes?: number; withTelegramBot?: boolean; allowedUsersRaw?: string;
  requireAuth?: boolean;
} = {}): Promise<number> {
  const webhookSecret = (process.env.TELEGRAM_WEBHOOK_SECRET ?? "").trim();
  const useWebhook = Boolean(webhookSecret && process.env.TELEGRAM_BOT_TOKEN?.trim());
  const client = (withTelegramBot || useWebhook) ? new TelegramBotClient(getTelegramToken()) : null;
  const allowedUsers = client ? parseAllowedUsers(allowedUsersRaw ?? process.env.TELEGRAM_ALLOWED_USERS) : undefined;
  const publicConfig = loadPublicServerConfig();
  const store = new FiestaStore(dataDir, { allowPublishing: !publicConfig.publicMode });
  const webhookBot = (useWebhook && client) ? new StickerFiestaBot(store, client, { allowedUsers }) : undefined;
  const controller = new AbortController();
  const { signal } = controller;
  const shutdown = onShutdown(controller);
  const server = createWebServer(store, {
    host,
    publicConfig,
    requireAuth: requireAuth ?? withTelegramBot,
    syncIntervalMinutes,
    telegramBot: webhookBot,
    telegramWebhookSecret: useWebhook ? webhookSecret : undefined,
  });
  const background: Promise<void>[] = [];
  try {
    server.listen(port, host);
    await once(server, "listening");
    const address = server.address();
    if (!address || typeof address === "string") throw new TransferError("Could not listen for HTTP requests.");
    const displayHost = address.family === "IPv6" ? `[${address.address}]` : address.address;
    console.log(`Sticker Fiesta web app listening on http://${displayHost}:${address.port}`);
    if (client) {
      try {
        const me = await client.call("getMe", { method: "GET", signal }) as { username?: string } | null;
        if (typeof me?.username === "string" && BOT_USERNAME_RE.test(me.username)) {
          store.setState("telegram_bot_username", me.username);
        }
      } catch {
        if (!signal.aborted) console.warn("Could not read Telegram bot username on startup.");
      }
      if (signal.aborted) return shutdown.exitCode();
      if (webhookBot) {
        background.push(runSyncLoop(() => webhookBot.checkAllAndNotify(), syncIntervalMinutes || 60, signal));
        const apiUrl = (process.env.API_URL ?? process.env.STICKER_FIESTA_URL ?? "").trim().replace(TRAILING_SLASH_RE, "");
        if (apiUrl) {
          try {
            await client.call("setWebhook", {
              method: "POST",
              payload: { url: `${apiUrl}/api/telegram/webhook`, secret_token: webhookSecret },
              signal,
            });
            console.log(`Sticker Fiesta Telegram webhook registered at ${apiUrl}/api/telegram/webhook`);
          } catch {
            if (!signal.aborted) console.warn("Could not register Telegram webhook on startup.");
          }
        }
      } else {
        background.push(startBotLoop(new StickerFiestaBot(store, client, { allowedUsers }), {
          signal, checkIntervalMinutes: syncIntervalMinutes || 60,
        }));
        console.log("Sticker Fiesta Telegram bot polling active.");
      }
    }
    background.push(runSyncLoop(async () => {
      for (const item of store.listTracked()) {
        if (signal.aborted) break;
        if ((!item.chat_id || item.chat_id.startsWith("web:")) && store.getTracked(item.id)) await store.syncTracked(item.id);
      }
    }, syncIntervalMinutes, signal));
    if (!signal.aborted) await once(signal, "abort");
    return shutdown.exitCode();
  } finally {
    controller.abort();
    if (server.listening) await new Promise<void>((resolve) => server.close(() => resolve()));
    await Promise.allSettled(background);
    shutdown.dispose();
    store.close();
  }
}
