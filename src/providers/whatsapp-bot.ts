import { createHash, randomBytes } from "node:crypto";
import { createServer } from "node:http";
import type { IncomingMessage, ServerResponse } from "node:http";
import { mkdirSync, readdirSync, renameSync, rmSync, statSync } from "node:fs";
import { mkdtemp, open, readdir, rm, stat } from "node:fs/promises";
import type { FileHandle } from "node:fs/promises";
import { join } from "node:path";
import { DatabaseSync } from "node:sqlite";
import { pipeline } from "node:stream/promises";
import { streamZipFiles, streamZipSize } from "../archives.ts";
import { HTTPStatusError, jsonRequest, splitHttps } from "../http.ts";
import { createPack, createSticker, MAX_PACK_BYTES, STICKER_FIESTA_PACK_MIME, TransferError, validateText } from "../model.ts";
import type { Pack, Sticker } from "../model.ts";
import { writeWhatsappDownloads } from "../receivers.ts";
import { findPackLinks } from "../registry.ts";
import { catalog, identifyPublicPack, isRecord, packFromCatalog, parseWhatsappLink } from "./whatsapp.ts";
import { downloadBusinessMedia } from "./whatsapp-business.ts";
import { inboundMessages, listenWebhook, webhookHandler, webhookRespond } from "./whatsapp-webhook.ts";

const DAY = 86_400;
const DOWNLOAD_TTL = 3600;
const SEND_DELAYS = [5, 30, 120];
const MAX_COLLECTION_STICKERS = 120;
const MAX_DOWNLOAD_BYTES = 512 * 1024 * 1024;
const TOKEN = /^[A-Za-z0-9_-]{43}$/;
const DOWNLOAD_ROUTE = /^\/download\/([A-Za-z0-9_-]{43})(?:\/(pack\.stickerfiesta|pack-\d{2}\.wastickers|pack-all\.zip))?$/;
const BSUID = /^[A-Z]{2}\.[A-Za-z0-9]{1,128}$/;
const PHONE = /^[0-9]{1,15}$/;
const GRAPH_ID = /^[0-9]{1,30}$/;
const FILE_NAME = "pack.stickerfiesta";
const BUNDLE_NAME = "pack-all.zip";
const HELP = "Send a public WhatsApp sticker pack link or one sticker. " +
  "To make a pack from multiple stickers, send collect, send the stickers, then send finish. " +
  "You can name the pack with collect followed by its title. " +
  "Send status to check the count or cancel to discard the collection.";

type Metadata = Record<string, unknown>;
type Content =
  | { kind: "link"; value: string }
  | { kind: "sticker"; value: Metadata }
  | { kind: "collect"; value: string }
  | { kind: "finish" | "cancel" | "status" | "help" | "bad_title" | "multiple_links" };
interface InboundJob { key: string; sender: string; deadline: number; content: Content }
interface Job {
  key: string;
  sender: string;
  deadline: number;
  content: string | null;
  stage: "queued" | "ready";
  attempts: number;
  reply: string;
  download: string | null;
  download_expires: number | null;
}
interface Collection { title: string; stickers: Metadata[] }
interface Download { token: string; size: number; expires: number; collectionFingerprint?: string }
type PreparedFinish = Pick<Download, "token" | "size"> & { reply: string };
interface Settings { phoneNumberId: string; token: string; version: string; origin: string }

class CapacityExceeded extends Error {}

const timestamp = () => Math.floor(Date.now() / 1000);
const hash = (data: string | Buffer) => createHash("sha256").update(data);

async function downloadFiles(directory: string) {
  const names = (await readdir(directory)).filter((name) => name === FILE_NAME || /^pack-\d{2}\.wastickers$/.test(name)).sort();
  const files = new Map<string, number>();
  let size = 0;
  for (const name of names) {
    const info = await stat(join(directory, name));
    if (!info.isFile() || !info.size) throw new TransferError("The WhatsApp bot download is incomplete.");
    files.set(name, info.size);
    size += info.size;
  }
  return { files, size };
}

function downloadHeaders(response: ServerResponse, filename: string, size?: number): void {
  response.writeHead(200, {
    "Content-Type": filename === FILE_NAME ? STICKER_FIESTA_PACK_MIME : "application/zip",
    ...(size === undefined ? {} : { "Content-Length": size }),
    "Content-Disposition": `attachment; filename="${filename}"`,
    "Cache-Control": "no-store",
    "Referrer-Policy": "no-referrer",
    "X-Content-Type-Options": "nosniff",
  });
}

function textContent(body: unknown): Content | null {
  if (typeof body !== "string" || body.length > 4096) return null;
  const value = body.trim();
  const command = /^\/?(collect|finish|cancel|status|help)(?:\s+(.+))?$/i.exec(value);
  if (command) {
    const kind = command[1].toLowerCase();
    if (kind === "collect") {
      try {
        return { kind, value: command[2] === undefined ? "WhatsApp stickers" :
          validateText(command[2].trim(), "pack title", { maximum: 128 }) };
      } catch {
        return { kind: "bad_title" };
      }
    }
    if (command[2] !== undefined) return null;
    if (kind === "finish" || kind === "cancel" || kind === "status" || kind === "help") return { kind };
    return null;
  }

  const links = findPackLinks(value);
  const publicLink = links.find(([source]) => source === "whatsapp");
  if (!publicLink) return null;
  try {
    const packId = parseWhatsappLink(publicLink[1]);
    return links.length === 1 ? { kind: "link", value: packId } : { kind: "multiple_links" };
  } catch {
    return null;
  }
}

function normalizedMessage(message: Metadata, now: number): InboundJob | null {
  if (message.group_id || message.recipient_type === "group") return null;
  const sender = typeof message.from_user_id === "string" && BSUID.test(message.from_user_id)
    ? message.from_user_id : message.from;
  if (typeof sender !== "string" || (!BSUID.test(sender) && !PHONE.test(sender))) return null;
  const id = message.id;
  if (typeof id !== "string" || !/^[\x00-\x7f]{1,512}$/.test(id)) return null;
  if (typeof message.timestamp !== "string" || !/^[0-9]{1,10}$/.test(message.timestamp)) return null;
  const received = Number(message.timestamp);
  if (received > now + 300 || received + DAY <= now) return null;

  let content: Content | null = null;
  if (message.type === "text" && isRecord(message.text)) {
    content = textContent(message.text.body);
  } else if (message.type === "sticker" && isRecord(message.sticker)) {
    const { id: mediaId, sha256, mime_type: mime } = message.sticker;
    if (typeof mediaId !== "string" || !GRAPH_ID.test(mediaId)) return null;
    const sticker: Metadata = { id: mediaId };
    if (typeof sha256 === "string" && /^[\x00-\x7f]{0,128}$/.test(sha256)) sticker.sha256 = sha256;
    if (typeof mime === "string" && /^[\x00-\x7f]{0,128}$/.test(mime)) sticker.mime_type = mime;
    content = { kind: "sticker", value: sticker };
  }
  return content ? { key: hash(id).digest("hex"), sender, deadline: Math.min(now, received) + DAY, content } : null;
}

class Store {
  readonly directory: string;
  readonly downloads: string;
  readonly db: DatabaseSync;
  readonly lock: DatabaseSync;

  constructor(directory: string, phoneNumberId: string) {
    this.directory = directory;
    mkdirSync(directory, { recursive: true, mode: 0o700 });
    if (process.platform !== "win32" && (statSync(directory).mode & 0o077) !== 0) {
      throw new TransferError("The WhatsApp bot state directory must be private (mode 0700).");
    }
    this.downloads = join(directory, "downloads");
    mkdirSync(this.downloads, { recursive: true, mode: 0o700 });
    this.lock = new DatabaseSync(join(directory, "worker.lock"));
    try {
      this.lock.exec("BEGIN EXCLUSIVE");
    } catch {
      this.lock.close();
      throw new TransferError("The WhatsApp bot inbox already has a worker or cannot be locked.");
    }
    try {
      this.db = new DatabaseSync(join(directory, "bot.sqlite3"));
    } catch (error) {
      this.lock.close();
      throw error;
    }
    try {
      this.db.exec(`
        PRAGMA secure_delete = ON;
        PRAGMA foreign_keys = ON;
        PRAGMA busy_timeout = 750;
        CREATE TABLE IF NOT EXISTS settings (phone_number_id TEXT PRIMARY KEY);
        CREATE TABLE IF NOT EXISTS jobs (
          sequence INTEGER PRIMARY KEY, key TEXT NOT NULL UNIQUE, created INTEGER NOT NULL,
          sender TEXT, deadline INTEGER, content TEXT, stage TEXT NOT NULL, next_try INTEGER,
          attempts INTEGER NOT NULL DEFAULT 0, reply TEXT, download TEXT
        );
        CREATE INDEX IF NOT EXISTS jobs_by_sender ON jobs(sender, sequence) WHERE sender IS NOT NULL;
        CREATE TABLE IF NOT EXISTS collections (
          sender TEXT PRIMARY KEY, title TEXT NOT NULL, stickers TEXT NOT NULL, expires INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS downloads (
          token TEXT PRIMARY KEY, size INTEGER NOT NULL, expires INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS collection_downloads (
          sender TEXT PRIMARY KEY REFERENCES collections(sender) ON DELETE CASCADE,
          token TEXT NOT NULL REFERENCES downloads(token) ON DELETE CASCADE,
          fingerprint TEXT NOT NULL, reply TEXT NOT NULL
        );
      `);
      const stored = this.db.prepare("SELECT phone_number_id FROM settings").get();
      if (!stored) this.db.prepare("INSERT INTO settings VALUES (?)").run(phoneNumberId);
      else if (stored.phone_number_id !== phoneNumberId) {
        throw new TransferError("Use a separate WhatsApp bot inbox for each business phone number.");
      }
      this.complete("stage = 'sending' AND attempts > ?", SEND_DELAYS.length);
      this.db.exec("UPDATE jobs SET stage = 'ready' WHERE stage = 'sending'");
      const known = new Set(this.db.prepare("SELECT token FROM downloads").all().map((row) => row.token));
      for (const name of readdirSync(this.downloads)) {
        if (TOKEN.test(name) && !known.has(name)) rmSync(join(this.downloads, name), { recursive: true, force: true });
      }
      for (const entry of readdirSync(directory, { withFileTypes: true })) {
        if (entry.isDirectory() && entry.name.startsWith("render-")) {
          rmSync(join(directory, entry.name), { recursive: true, force: true });
        }
      }
    } catch (error) {
      this.close();
      throw error;
    }
  }

  close(): void {
    try { this.db.close(); } finally { this.lock.close(); }
  }

  transaction(work: () => void): void {
    this.db.exec("BEGIN IMMEDIATE");
    try {
      work();
      this.db.exec("COMMIT");
    } catch (error) {
      this.db.exec("ROLLBACK");
      throw error;
    }
  }

  enqueue(jobs: InboundJob[], now: number): void {
    if (!jobs.length) return;
    this.transaction(() => {
      let pending = Number(this.db.prepare("SELECT COUNT(*) AS count FROM jobs WHERE sender IS NOT NULL").get()?.count);
      let total = Number(this.db.prepare("SELECT COUNT(*) AS count FROM jobs").get()?.count);
      const insert = this.db.prepare(`
        INSERT INTO jobs (key, created, sender, deadline, content, stage, next_try)
        VALUES (?, ?, ?, ?, ?, 'queued', ?) ON CONFLICT(key) DO NOTHING
      `);
      for (const job of jobs) {
        const added = Number(insert.run(job.key, now, job.sender, job.deadline, JSON.stringify(job.content), now).changes);
        pending += added;
        total += added;
        if (added && (pending > 1000 || total > 20_000)) throw new CapacityExceeded();
      }
    });
  }

  nextJob(now: number): Job | undefined {
    return this.db.prepare(`
      SELECT jobs.*, downloads.expires AS download_expires
      FROM jobs LEFT JOIN downloads ON jobs.download = downloads.token
      WHERE jobs.stage IN ('queued', 'ready') AND jobs.deadline > ? AND jobs.next_try <= ?
        AND NOT EXISTS (SELECT 1 FROM jobs AS prior WHERE prior.sender = jobs.sender AND prior.sequence < jobs.sequence
          AND prior.deadline > ? AND prior.stage IN ('queued', 'ready', 'sending'))
      ORDER BY jobs.sequence LIMIT 1
    `).get(now, now, now) as Job | undefined;
  }

  collection(sender: string, now: number): Collection | null {
    const row = this.db.prepare("SELECT title, stickers FROM collections WHERE sender = ? AND expires > ?").get(sender, now);
    return row ? { title: String(row.title), stickers: JSON.parse(String(row.stickers)) } : null;
  }

  preparedFinish(sender: string, fingerprint: string, now: number): PreparedFinish | undefined {
    return this.db.prepare(`
      SELECT downloads.token, downloads.size, prepared.reply
      FROM collection_downloads AS prepared JOIN downloads ON prepared.token = downloads.token
      WHERE prepared.sender = ? AND prepared.fingerprint = ? AND downloads.expires > ?
    `).get(sender, fingerprint, now) as PreparedFinish | undefined;
  }

  prepare(job: Job, reply: string | null,
    options: { collection?: Collection; close?: boolean; download?: Download | string } = {}): void {
    const now = timestamp();
    this.transaction(() => {
      const { collection, close, download } = options;
      const token = typeof download === "string" ? download : download?.token ?? null;
      if (collection) {
        const count = this.db.prepare("SELECT COUNT(*) AS count FROM collections WHERE expires > ? AND sender != ?").get(now, job.sender);
        if (Number(count?.count) >= 1000) throw new CapacityExceeded();
        this.db.prepare(`
          INSERT INTO collections VALUES (?, ?, ?, ?) ON CONFLICT(sender)
          DO UPDATE SET title = excluded.title, stickers = excluded.stickers, expires = excluded.expires
        `).run(job.sender, collection.title, JSON.stringify(collection.stickers), now + DAY);
        this.db.prepare("DELETE FROM collection_downloads WHERE sender = ?").run(job.sender);
      }
      if (close && !download) this.db.prepare("DELETE FROM collections WHERE sender = ?").run(job.sender);
      if (reply === null) return this.complete("key = ?", job.key);
      if (download && typeof download !== "string") {
        this.db.prepare("INSERT INTO downloads VALUES (?, ?, ?)").run(download.token, download.size, download.expires);
        if (download.collectionFingerprint) {
          this.db.prepare(`
            INSERT INTO collection_downloads VALUES (?, ?, ?, ?) ON CONFLICT(sender)
            DO UPDATE SET token = excluded.token, fingerprint = excluded.fingerprint, reply = excluded.reply
          `).run(job.sender, download.token, download.collectionFingerprint, reply);
        }
      }
      this.db.prepare(`
        UPDATE jobs SET stage = 'ready', reply = ?, content = ?, attempts = 0, next_try = ?, download = ? WHERE key = ?
      `).run(reply, close && token ? "finish" : null, now, token, job.key);
    });
  }

  complete(predicate: string, value: number | string): void {
    this.db.prepare(`
      UPDATE jobs SET stage = 'done', sender = NULL, deadline = NULL, content = NULL,
        reply = NULL, download = NULL, next_try = NULL WHERE ${predicate}
    `).run(value);
  }

  done(job: Job, close = false): void {
    this.transaction(() => {
      if (close) this.db.prepare("DELETE FROM collections WHERE sender = ?").run(job.sender);
      this.complete("key = ?", job.key);
    });
  }

  retry(job: Job, stage: "queued" | "ready" | "sending", next: number): void {
    this.db.prepare("UPDATE jobs SET stage = ?, next_try = ?, attempts = attempts + ? WHERE key = ?")
      .run(stage, next, stage === "ready" ? 0 : 1, job.key);
  }

  available(size: number): boolean {
    const row = this.db.prepare("SELECT COUNT(*) AS count, COALESCE(SUM(size), 0) AS used FROM downloads").get();
    return Number(row?.count) < 1024 && Number(row?.used) + size <= MAX_DOWNLOAD_BYTES;
  }

  prune(now: number): void {
    this.complete("deadline <= ?", now);
    this.db.prepare("DELETE FROM jobs WHERE stage = 'done' AND created <= ?").run(now - 8 * DAY);
    this.db.prepare("DELETE FROM collections WHERE expires <= ?").run(now);
    for (const { token } of this.db.prepare("SELECT token FROM downloads WHERE expires <= ?").all(now)) {
      if (typeof token !== "string" || !TOKEN.test(token)) continue;
      try {
        rmSync(join(this.downloads, token), { force: true, recursive: true });
        this.db.prepare("DELETE FROM downloads WHERE token = ?").run(token);
      } catch {
        // Retry file removal during the next maintenance pass.
      }
    }
  }
}

class Bot {
  readonly store: Store;
  readonly settings: Settings;
  nextMaintenance = 0;

  constructor(store: Store, settings: Settings) {
    this.store = store;
    this.settings = settings;
  }

  accept(body: Buffer): number {
    const now = timestamp();
    const jobs = inboundMessages(body, this.settings.phoneNumberId).flatMap((message) => normalizedMessage(message, now) ?? []);
    try {
      this.store.enqueue(jobs, now);
      return 200;
    } catch {
      return 503;
    }
  }

  async workOnce(): Promise<boolean> {
    const now = timestamp();
    if (now >= this.nextMaintenance) {
      this.store.prune(now);
      this.nextMaintenance = now + 60;
    }
    const job = this.store.nextJob(now);
    if (!job) return false;
    if (job.stage === "ready") await this.send(job, now);
    else await this.prepare(job, now);
    return true;
  }

  async loadSticker(metadata: Metadata, index: number): Promise<Sticker> {
    const { data, format } = await downloadBusinessMedia(metadata, this.settings);
    return createSticker({ name: `Sticker ${index}`, data, format });
  }

  async loadCollection(collection: Collection): Promise<Pack> {
    const stickers: Sticker[] = [];
    let total = 0;
    for (const metadata of collection.stickers) {
      const sticker = await this.loadSticker(metadata, stickers.length + 1);
      total += sticker.data.length;
      if (total > MAX_PACK_BYTES) throw new TransferError("The WhatsApp collection exceeds 128 MiB.");
      stickers.push(sticker);
    }
    return createPack({ title: collection.title, stickers, source: "whatsapp-business" });
  }

  async prepare(job: Job, now: number): Promise<void> {
    const content: Content = JSON.parse(job.content ?? "");
    try {
      switch (content.kind) {
        case "link":
          return await this.publish(job, await packFromCatalog(await catalog(content.value)));
        case "sticker": {
          const collection = this.store.collection(job.sender, now);
          if (collection) {
            if (collection.stickers.length >= MAX_COLLECTION_STICKERS) {
              return this.store.prepare(job, `This collection already has ${MAX_COLLECTION_STICKERS} stickers. Send finish.`);
            }
            collection.stickers.push(content.value);
            return this.store.prepare(job, null, { collection });
          }
          const sticker = await this.loadSticker(content.value, 1);
          const matched = await identifyPublicPack(sticker.data, sticker.format);
          const pack = matched ?? createPack({ title: "WhatsApp sticker", stickers: [sticker], source: "whatsapp-business" });
          return await this.publish(job, pack, { fallback: !matched });
        }
        case "collect":
          if (this.store.collection(job.sender, now)) {
            return this.store.prepare(job, "A collection is already open. Send stickers, finish, or cancel.");
          }
          return this.store.prepare(job, `Send up to ${MAX_COLLECTION_STICKERS} stickers, then send finish. ` +
            "Send status to check the count or cancel to discard the collection.",
            { collection: { title: content.value, stickers: [] } });
        case "status": {
          const collection = this.store.collection(job.sender, now);
          if (!collection) return this.store.prepare(job, "No collection is open. Send collect to start one.");
          const count = collection.stickers.length;
          const next = count ? "Send finish when you're ready." : "Send stickers, then send finish.";
          return this.store.prepare(job,
            `“${collection.title}” · ${count} ${count === 1 ? "sticker" : "stickers"} received. ${next}`);
        }
        case "finish": {
          const collection = this.store.collection(job.sender, now);
          if (!collection?.stickers.length) {
            return this.store.prepare(job, "Send collect to start a collection, then send stickers before finish.");
          }
          const fingerprint = hash(JSON.stringify([this.settings.origin, collection.title, collection.stickers])).digest("hex");
          const prior = this.store.preparedFinish(job.sender, fingerprint, now);
          if (prior && await this.canReuseDownload(prior)) {
            return this.store.prepare(job, prior.reply, { close: true, download: prior.token });
          }
          return await this.publish(job, await this.loadCollection(collection), { collectionFingerprint: fingerprint });
        }
        case "cancel":
          return this.store.prepare(job, "Collection cleared.", { close: true });
        case "help":
          return this.store.prepare(job, HELP);
        case "bad_title":
          return this.store.prepare(job, "Use collect followed by a pack title up to 128 characters.");
        case "multiple_links":
          return this.store.prepare(job, "Send one public WhatsApp pack link at a time.");
      }
    } catch (error) {
      if (error instanceof CapacityExceeded) {
        this.store.prepare(job, "The bot is at capacity. Please try again later.");
      } else if (job.attempts < 2) {
        this.store.retry(job, "queued", timestamp() + SEND_DELAYS[job.attempts]);
      } else {
        const reply = content.kind === "link" ? "I couldn't import this WhatsApp pack. Check that the link opens a public pack."
          : content.kind === "finish" ? "I couldn't import the collection. Send finish to retry, or cancel and start again."
            : "I couldn't import this sticker. Send it again, or share a public pack link.";
        this.store.prepare(job, reply);
      }
    }
  }

  async canReuseDownload(download: PreparedFinish): Promise<boolean> {
    if (!TOKEN.test(download.token)) return false;
    try {
      const { files, size } = await downloadFiles(join(this.store.downloads, download.token));
      return files.has(FILE_NAME) && size === download.size;
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code === "ENOENT" || error instanceof TransferError) return false;
      throw error;
    }
  }

  async publish(job: Job, pack: Pack, options: { collectionFingerprint?: string; fallback?: boolean } = {}): Promise<void> {
    const publicPack = pack.source.startsWith("https://wa.me/stickerpack/");
    const identity = hash(publicPack ? `whatsapp\0${pack.source}` : `whatsapp-business\0${pack.title}\0`);
    if (!publicPack) for (const sticker of pack.stickers) identity.update(hash(sticker.data).digest());
    const work = await mkdtemp(join(this.store.directory, "render-"));
    try {
      await writeWhatsappDownloads(pack, work, identity.digest("hex"));
      const { files, size } = await downloadFiles(work);
      if (!files.has(FILE_NAME)) throw new TransferError("The WhatsApp bot could not prepare the mobile download.");
      if (!this.store.available(size)) throw new CapacityExceeded();
      const now = timestamp();
      if (now >= job.deadline) return this.store.done(job);
      const token = randomBytes(32).toString("base64url");
      const destination = join(this.store.downloads, token);
      const base = `${this.settings.origin}/download/${token}`;
      const parts = [...files.keys()].filter((file) => file !== FILE_NAME);
      const fallback = options.fallback ? "I could access only this sticker. Send a public pack link for the full pack, " +
        "or use collect to make a pack from several stickers.\n" : "";
      const reply = `${fallback}Open this download in Sticker Fiesta. The links expire one hour after creation.\n${base}/${FILE_NAME}` +
        (parts.length > 1 ? `\nDownload all ${parts.length} parts for Sticker Maker. Unzip the file, then open each part.\n${base}/${BUNDLE_NAME}`
          : parts.length ? `\nSticker Maker download:\n${base}/${parts[0]}` : "");
      renameSync(work, destination);
      try {
        this.store.prepare(job, reply, { close: Boolean(options.collectionFingerprint),
          download: { token, size, expires: now + DOWNLOAD_TTL, collectionFingerprint: options.collectionFingerprint } });
      } catch (error) {
        await rm(destination, { recursive: true, force: true });
        throw error;
      }
    } finally {
      await rm(work, { recursive: true, force: true });
    }
  }

  async send(job: Job, now: number): Promise<void> {
    const expired = job.download !== null && (job.download_expires === null || job.download_expires <= now);
    const reply = expired ? "This download expired before delivery. Send the link or sticker again, or send finish." : job.reply;
    let delay = SEND_DELAYS[Math.min(job.attempts, SEND_DELAYS.length - 1)];
    this.store.retry(job, "sending", now + delay);
    try {
      const { version, phoneNumberId, token } = this.settings;
      const response = await jsonRequest(`https://graph.facebook.com/${version}/${phoneNumberId}/messages`, {
        method: "POST", headers: { Authorization: `Bearer ${token}` },
        payload: {
          messaging_product: "whatsapp", recipient_type: "individual",
          ...(BSUID.test(job.sender) ? { recipient: job.sender } : { to: job.sender }),
          type: "text", text: { body: reply, preview_url: false },
        },
      });
      if (!isRecord(response) || !Array.isArray(response.messages) ||
          !isRecord(response.messages[0]) || !response.messages[0].id) {
        throw new TransferError("Meta did not confirm the WhatsApp reply.");
      }
    } catch (error) {
      if (error instanceof HTTPStatusError && error.status === 429) delay = Math.max(delay, error.retryAfter ?? 30);
      const retryable = !(error instanceof HTTPStatusError) || error.status === 408 ||
        error.status === 429 || (error.status >= 500 && error.status <= 599);
      if (retryable && job.attempts < SEND_DELAYS.length && delay <= 900 && now + delay < job.deadline) {
        return this.store.retry(job, "ready", now + delay);
      }
      console.warn("WhatsApp bot reply could not be confirmed.");
      return this.store.done(job);
    }
    this.store.done(job, job.content === "finish" && !expired);
  }

  async download(request: IncomingMessage, response: ServerResponse): Promise<void> {
    const match = DOWNLOAD_ROUTE.exec(request.url ?? "");
    if (!match || (request.method !== "GET" && request.method !== "HEAD")) return webhookRespond(response, 404);
    const [, token, filename = FILE_NAME] = match;
    try {
      const saved = this.store.db.prepare("SELECT size FROM downloads WHERE token = ? AND expires > ?").get(token, timestamp());
      if (!saved) {
        return webhookRespond(response, 404);
      }
      const path = join(this.store.downloads, token);
      if (filename === BUNDLE_NAME) {
        return await this.downloadBundle(request, response, path, Number(saved.size));
      }
      // Python bot inboxes stored the mobile download as a single token-named file.
      const legacy = filename === FILE_NAME && (await stat(path)).isFile();
      const handle = await open(legacy ? path : join(path, filename), "r");
      try {
        const file = await handle.stat();
        if (!file.isFile()) return webhookRespond(response, 404);
        downloadHeaders(response, filename, file.size);
        if (request.method === "HEAD") {
          response.end();
        } else {
          const stream = handle.createReadStream({ autoClose: false });
          await new Promise<void>((resolve) => {
            response.once("close", () => { stream.destroy(); resolve(); });
            stream.once("error", () => response.destroy());
            stream.pipe(response);
          });
        }
      } finally {
        await handle.close();
      }
    } catch (error) {
      if (response.headersSent) response.destroy();
      else webhookRespond(response, ["ENOENT", "ENOTDIR"].includes((error as NodeJS.ErrnoException).code ?? "") ||
        error instanceof TransferError ? 404 : 503);
    }
  }

  private async downloadBundle(request: IncomingMessage, response: ServerResponse, path: string, expectedSize: number): Promise<void> {
    const { files, size } = await downloadFiles(path);
    const hasCollection = files.delete(FILE_NAME);
    const parts = [...files.keys()];
    if (size !== expectedSize || !hasCollection || parts.length < 2 ||
        parts.some((file, index) => file !== `pack-${String(index + 1).padStart(2, "0")}.wastickers`)) {
      return webhookRespond(response, 404);
    }
    const bundleSize = streamZipSize(files);
    if (request.method === "HEAD") {
      downloadHeaders(response, BUNDLE_NAME, bundleSize);
      response.end();
      return;
    }
    const opened = new Map<string, FileHandle>();
    try {
      // Pin the parts before sending headers so expiry cleanup cannot interrupt a download in progress.
      for (const part of parts) opened.set(part, await open(join(path, part), "r"));
      downloadHeaders(response, BUNDLE_NAME, bundleSize);
      await pipeline(streamZipFiles(opened), response);
    } finally {
      await Promise.all([...opened.values()].map((file) => file.close()));
    }
  }
}

function publicOrigin(value: string): string {
  const url = /^https:\/\/([A-Za-z0-9.:[\]-]+)\/?$/.exec(value);
  if (url) {
    try { return splitHttps(value).origin; } catch { /* report the configuration field below */ }
  }
  throw new TransferError("Set --public-base-url or WHATSAPP_PUBLIC_BASE_URL to a public HTTPS origin.");
}

export async function serveWhatsappBot(inbox: string, port: number, publicBaseUrl?: string, host?: string): Promise<number> {
  const verifyToken = process.env.WHATSAPP_WEBHOOK_VERIFY_TOKEN;
  const secret = process.env.WHATSAPP_APP_SECRET;
  const token = process.env.WHATSAPP_ACCESS_TOKEN?.trim() ?? "";
  if (!verifyToken || !secret || !/^[!-~]{1,4096}$/.test(token)) {
    throw new TransferError("Set WHATSAPP_WEBHOOK_VERIFY_TOKEN, WHATSAPP_APP_SECRET and WHATSAPP_ACCESS_TOKEN.");
  }
  const phoneNumberId = process.env.WHATSAPP_PHONE_NUMBER_ID ?? "";
  const version = process.env.WHATSAPP_GRAPH_API_VERSION ?? "v27.0";
  if (!GRAPH_ID.test(phoneNumberId) || !/^v[0-9]{1,3}\.0$/.test(version)) {
    throw new TransferError("Set WHATSAPP_PHONE_NUMBER_ID and use a valid WHATSAPP_GRAPH_API_VERSION.");
  }
  const origin = publicOrigin(publicBaseUrl || process.env.WHATSAPP_PUBLIC_BASE_URL || "");
  let store: Store;
  try {
    store = new Store(join(inbox, ".whatsapp-bot"), phoneNumberId);
  } catch (error) {
    if (error instanceof TransferError) throw error;
    throw new TransferError("The WhatsApp bot could not open its local queue.");
  }
  const bot = new Bot(store, { phoneNumberId, version, token, origin });
  const webhook = webhookHandler(inbox, verifyToken, secret, { maxEvent: 3 * 1024 * 1024, acceptEvents: (body) => bot.accept(body) });
  const server = createServer((request, response) => {
    if (request.url?.startsWith("/download/")) return void bot.download(request, response);
    void webhook(request, response);
  });
  server.setTimeout(10_000, (socket) => socket.destroy());
  let active: Promise<void> | undefined;
  let stopping = false;
  const timer = setInterval(() => {
    if (active) return;
    active = (async () => {
      try {
        while (!stopping && await bot.workOnce()) {
          // Drain ready jobs in order before waiting for another tick.
        }
      } catch {
        console.warn("WhatsApp bot storage is temporarily unavailable.");
      } finally {
        active = undefined;
      }
    })();
  }, 250);
  try {
    return await listenWebhook(server, port, host);
  } finally {
    stopping = true;
    clearInterval(timer);
    await active;
    store.close();
  }
}
