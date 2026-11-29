import { randomBytes } from "node:crypto";
import { mkdirSync, readdirSync, readFileSync, statSync } from "node:fs";
import { lstat, writeFile } from "node:fs/promises";
import { homedir } from "node:os";
import { basename, join, resolve } from "node:path";
import { DatabaseSync } from "node:sqlite";
import { zipSync } from "fflate";
import sharp from "sharp";
import { renderFrames } from "./media.ts";
import { TransferError } from "./model.ts";
import type { Pack, Sticker } from "./model.ts";
import { executeTransfer, PROVIDERS, readPack } from "./registry.ts";
import { digest, verifyDelivery } from "./transfer.ts";
import type { Delivery } from "./transfer.ts";

export interface ExportFile {
  name: string;
  download_name: string;
  size: number;
  path: string;
}

interface ExportRow {
  token: string;
  source: string;
  reference: string;
  receiver: string;
  target: string;
  title: string;
  publisher: string;
  sticker_count: number;
  part_count: number;
  digest: string;
  directory: string | null;
  publish_result: string | null;
  preview_count: number;
  created_at: number;
}

export interface ExportRecord extends ExportRow {
  files: ExportFile[];
}

export type TrackedPartStatus = "sent" | "warned";

export interface TrackedPack {
  id: number;
  source: string;
  reference: string;
  receiver: string;
  target: string;
  title: string;
  chat_id: string | null;
  last_digest: string;
  last_notified_digest: string;
  last_notified_parts: string;
  last_export_token: string | null;
  last_publish_result: string | null;
  sticker_count: number;
  last_checked_at: number;
  last_changed_at: number;
  last_error: string;
  created_at: number;
}

export interface SyncResult {
  tracked: TrackedPack;
  changed: boolean;
  export: ExportRecord | null;
  error: string;
}

export interface AuthUser {
  id: number;
  username: string;
  name: string;
}

export interface AuthChallenge {
  nonce: string;
  expires_at: number;
}

export interface AuthSession {
  token: string;
  user: AuthUser;
  created_at: number;
  last_used_at: number;
  expires_at: number;
}

export type AuthPollResult =
  | { status: "pending"; expires_at: number }
  | { status: "approved"; session_token: string; user: AuthUser }
  | { status: "expired" };

export interface FiestaStoreDeps {
  readPack?: (...args: Parameters<typeof readPack>) => Pack | Promise<Pack>;
  executeTransfer?: (...args: Parameters<typeof executeTransfer>) =>
    [Delivery | null, string | null] | ReturnType<typeof executeTransfer>;
}

const MAX_PREVIEW_STICKERS = 40;
const AUTH_SESSION_TTL_SECONDS = 30 * 24 * 60 * 60;
const VALID_TOKEN = /^[A-Za-z0-9_-]{16,64}$/;
const isArchive = (name: string) => /\.(?:wastickers|zip|stickerfiesta)$/.test(name);
const timestamp = () => Math.floor(Date.now() / 1000);

export function expandHome(path: string): string {
  return path === "~" ? homedir() : path.startsWith("~/") ? join(homedir(), path.slice(2)) : path;
}

export function safeSlug(value: string, fallback = "sticker-pack"): string {
  return value.trim().replace(/[^A-Za-z0-9._-]+/g, "-").replace(/^[-._]+|[-._]+$/g, "").slice(0, 64) || fallback;
}

export function buildDownloadName(title: string, filename: string, receiver: string): string {
  const slug = safeSlug(title);
  if (filename.endsWith(".wastickers")) {
    const part = /^pack-(\d+)\.wastickers$/.exec(filename)?.[1];
    return part ? `${slug}-part-${part}.wastickers` : `${slug}.wastickers`;
  }
  if (filename.endsWith(".zip")) return `${slug}-${receiver}.zip`;
  if (filename.endsWith(".stickerfiesta")) return `${slug}.stickerfiesta`;
  return filename;
}

async function renderPreviewPng(sticker: Sticker): Promise<Buffer | null> {
  try {
    const { frames } = await renderFrames(sticker);
    const frame = frames[0];
    if (!frame) return null;
    return await sharp(frame.rgba, { raw: { width: frame.width, height: frame.height, channels: 4 } }).resize(128, 128, {
      fit: "inside", withoutEnlargement: true,
    }).png().toBuffer();
  } catch {
    return null;
  }
}

async function exportIsIntact(record: ExportRecord | null): Promise<boolean> {
  if (!record?.directory || !record.files.length) return false;
  try {
    // Standard deliveries include SHA-256 checksums in the transfer manifest.
    const hasManifest = await lstat(join(record.directory, "transfer.json")).then(() => true, (error: NodeJS.ErrnoException) => {
      if (error.code !== "ENOENT") throw error;
      return false;
    });
    if (hasManifest) return verifyDelivery(record.directory, { expectedFiles: record.files });
    for (const file of record.files) {
      const info = await lstat(file.path);
      if (!info.isFile() || !info.size || info.size !== file.size) return false;
    }
    return true;
  } catch {
    return false;
  }
}

export class FiestaStore {
  readonly root: string;
  readonly exportsDir: string;
  readonly previewsDir: string;
  readonly dbPath: string;
  private readonly db: DatabaseSync;
  private readonly deps: Required<FiestaStoreDeps>;
  private readonly activeSyncs = new Map<number, Promise<SyncResult>>();

  constructor(root: string, deps: FiestaStoreDeps = {}) {
    this.root = resolve(expandHome(root));
    this.exportsDir = join(this.root, "exports");
    this.previewsDir = join(this.root, "previews");
    this.dbPath = join(this.root, "fiesta.sqlite3");
    this.deps = { readPack: deps.readPack ?? readPack, executeTransfer: deps.executeTransfer ?? executeTransfer };
    mkdirSync(this.exportsDir, { recursive: true });
    mkdirSync(this.previewsDir, { recursive: true });
    this.db = new DatabaseSync(this.dbPath);
    this.db.exec(`
      PRAGMA busy_timeout=10000;
      PRAGMA journal_mode=WAL;
      CREATE TABLE IF NOT EXISTS exports (
        token TEXT PRIMARY KEY,
        source TEXT NOT NULL,
        reference TEXT NOT NULL,
        receiver TEXT NOT NULL,
        target TEXT NOT NULL,
        title TEXT NOT NULL,
        publisher TEXT NOT NULL,
        sticker_count INTEGER NOT NULL,
        part_count INTEGER NOT NULL,
        digest TEXT NOT NULL,
        directory TEXT,
        files_json TEXT NOT NULL,
        publish_result TEXT,
        preview_count INTEGER NOT NULL DEFAULT 0,
        created_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS tracked_packs (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        source TEXT NOT NULL,
        reference TEXT NOT NULL,
        receiver TEXT NOT NULL,
        target TEXT NOT NULL DEFAULT '',
        title TEXT NOT NULL DEFAULT '',
        chat_id TEXT,
        last_digest TEXT NOT NULL DEFAULT '',
        last_notified_digest TEXT NOT NULL DEFAULT '',
        last_notified_parts TEXT NOT NULL DEFAULT '{}',
        last_export_token TEXT,
        last_publish_result TEXT,
        sticker_count INTEGER NOT NULL DEFAULT 0,
        last_checked_at INTEGER NOT NULL DEFAULT 0,
        last_changed_at INTEGER NOT NULL DEFAULT 0,
        last_error TEXT NOT NULL DEFAULT '',
        created_at INTEGER NOT NULL,
        UNIQUE(source, reference, receiver, target, chat_id)
      );
      CREATE TABLE IF NOT EXISTS bot_state (key TEXT PRIMARY KEY, value TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS auth_challenges (
        nonce TEXT PRIMARY KEY,
        status TEXT NOT NULL,
        session_token TEXT,
        telegram_user_id INTEGER,
        telegram_username TEXT NOT NULL DEFAULT '',
        telegram_name TEXT NOT NULL DEFAULT '',
        expires_at INTEGER NOT NULL,
        created_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS auth_sessions (
        token TEXT PRIMARY KEY,
        telegram_user_id INTEGER NOT NULL,
        telegram_username TEXT NOT NULL DEFAULT '',
        telegram_name TEXT NOT NULL DEFAULT '',
        created_at INTEGER NOT NULL,
        last_used_at INTEGER NOT NULL,
        expires_at INTEGER NOT NULL
      );
    `);
    this.db.exec("BEGIN IMMEDIATE");
    try {
      const trackedColumns = new Set(this.db.prepare("PRAGMA table_info(tracked_packs)").all().map(({ name }) => name));
      if (!trackedColumns.has("last_notified_digest")) {
        this.db.exec("ALTER TABLE tracked_packs ADD COLUMN last_notified_digest TEXT NOT NULL DEFAULT ''");
      }
      if (!trackedColumns.has("last_notified_parts")) {
        this.db.exec("ALTER TABLE tracked_packs ADD COLUMN last_notified_parts TEXT NOT NULL DEFAULT '{}'");
      }
      if (!this.db.prepare("PRAGMA table_info(auth_sessions)").all().some(({ name }) => name === "expires_at")) {
        this.db.exec("ALTER TABLE auth_sessions ADD COLUMN expires_at INTEGER NOT NULL DEFAULT 0");
        this.db.prepare("UPDATE auth_sessions SET expires_at = created_at + ?").run(AUTH_SESSION_TTL_SECONDS);
      }
      this.db.exec("COMMIT");
    } catch (error) {
      this.db.exec("ROLLBACK");
      this.db.close();
      throw error;
    }
  }

  close(): void {
    this.db.close();
  }

  getState(key: string, fallback = ""): string {
    return (this.db.prepare("SELECT value FROM bot_state WHERE key = ?").get(key)?.value as string | undefined) ?? fallback;
  }

  setState(key: string, value: string): void {
    this.db.prepare("INSERT INTO bot_state VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value")
      .run(key, value);
  }

  createAuthChallenge(ttlSeconds = 600): AuthChallenge {
    const now = timestamp();
    this.db.prepare("DELETE FROM auth_challenges WHERE expires_at < ? OR status = 'consumed'").run(now);
    const nonce = randomBytes(24).toString("base64url");
    const expiresAt = now + Math.max(60, Math.min(ttlSeconds, 1800));
    this.db.prepare(`
      INSERT INTO auth_challenges (nonce, status, session_token, telegram_user_id, telegram_username, telegram_name, expires_at, created_at)
      VALUES (?, 'pending', NULL, NULL, '', '', ?, ?)
    `).run(nonce, expiresAt, now);
    return { nonce, expires_at: expiresAt };
  }

  approveAuthChallenge(nonce: string, user: { id: number; username?: string; name?: string }): { session_token: string; user: AuthUser } | null {
    if (!VALID_TOKEN.test(nonce) || !Number.isSafeInteger(user.id) || user.id <= 0) return null;
    const now = timestamp();
    const row = this.db.prepare("SELECT status, expires_at FROM auth_challenges WHERE nonce = ?").get(nonce) as
      { status: string; expires_at: number } | undefined;
    if (!row || row.status !== "pending" || row.expires_at < now) return null;
    const sessionToken = randomBytes(32).toString("base64url");
    const normalized: AuthUser = {
      id: user.id,
      username: (user.username ?? "").trim().replace(/^@+/, "").slice(0, 64),
      name: (user.name ?? "").trim().slice(0, 128),
    };
    this.db.prepare(`
      INSERT INTO auth_sessions (token, telegram_user_id, telegram_username, telegram_name, created_at, last_used_at, expires_at)
      VALUES (?, ?, ?, ?, ?, ?, ?)
    `).run(sessionToken, normalized.id, normalized.username, normalized.name, now, now, now + AUTH_SESSION_TTL_SECONDS);
    const updated = this.db.prepare(`
      UPDATE auth_challenges
      SET status = 'approved', session_token = ?, telegram_user_id = ?, telegram_username = ?, telegram_name = ?
      WHERE nonce = ? AND status = 'pending' AND expires_at >= ?
    `).run(sessionToken, normalized.id, normalized.username, normalized.name, nonce, now);
    if (!Number(updated.changes)) {
      this.db.prepare("DELETE FROM auth_sessions WHERE token = ?").run(sessionToken);
      return null;
    }
    return { session_token: sessionToken, user: normalized };
  }

  pollAuthChallenge(nonce: string): AuthPollResult {
    if (!VALID_TOKEN.test(nonce)) return { status: "expired" };
    const now = timestamp();
    const row = this.db.prepare(`
      SELECT status, session_token, telegram_user_id, telegram_username, telegram_name, expires_at
      FROM auth_challenges WHERE nonce = ?
    `).get(nonce) as {
      status: string;
      session_token: string | null;
      telegram_user_id: number | null;
      telegram_username: string;
      telegram_name: string;
      expires_at: number;
    } | undefined;
    if (!row || row.expires_at < now || row.status === "consumed") return { status: "expired" };
    if (row.status === "approved" && row.session_token && row.telegram_user_id != null) {
      this.db.prepare("UPDATE auth_challenges SET status = 'consumed', session_token = NULL WHERE nonce = ?").run(nonce);
      return {
        status: "approved",
        session_token: row.session_token,
        user: { id: row.telegram_user_id, username: row.telegram_username, name: row.telegram_name },
      };
    }
    return { status: "pending", expires_at: row.expires_at };
  }

  getAuthSession(token: string): AuthSession | null {
    if (!VALID_TOKEN.test(token)) return null;
    const now = timestamp();
    const row = this.db.prepare(`
      SELECT token, telegram_user_id, telegram_username, telegram_name, created_at, expires_at
      FROM auth_sessions WHERE token = ? AND expires_at > ?
    `).get(token, now) as {
      token: string;
      telegram_user_id: number;
      telegram_username: string;
      telegram_name: string;
      created_at: number;
      expires_at: number;
    } | undefined;
    if (!row) return null;
    this.db.prepare("UPDATE auth_sessions SET last_used_at = ? WHERE token = ?").run(now, token);
    return {
      token: row.token,
      user: { id: row.telegram_user_id, username: row.telegram_username, name: row.telegram_name },
      created_at: row.created_at,
      last_used_at: now,
      expires_at: row.expires_at,
    };
  }

  revokeAuthSession(token: string): boolean {
    if (!VALID_TOKEN.test(token)) return false;
    return Number(this.db.prepare("DELETE FROM auth_sessions WHERE token = ?").run(token).changes) > 0;
  }

  async saveExport(
    pack: Pack, source: string, reference: string, receiver: string, target: string,
    delivery: Delivery | null, publishResult: string | null, { generatePreviews = true } = {},
  ): Promise<ExportRecord> {
    const token = randomBytes(18).toString("base64url");
    const directory = delivery?.directory ?? null;
    const files: ExportFile[] = [];
    if (directory) {
      const names = readdirSync(directory, { withFileTypes: true })
        .filter((entry) => entry.isFile() && entry.name !== "transfer.json").map((entry) => entry.name)
        .sort((a, b) => Number(isArchive(b)) - Number(isArchive(a)) || (a < b ? -1 : Number(a > b)));
      for (const name of names) {
        const path = join(directory, name);
        files.push({ name, download_name: buildDownloadName(pack.title, name, receiver), size: statSync(path).size, path });
      }
    }
    let previewCount = 0;
    if (generatePreviews) {
      const previewDir = join(this.previewsDir, token);
      mkdirSync(previewDir);
      for (const [index, sticker] of pack.stickers.slice(0, MAX_PREVIEW_STICKERS).entries()) {
        const png = await renderPreviewPng(sticker);
        if (!png) continue;
        await writeFile(join(previewDir, `${String(index).padStart(3, "0")}.png`), png);
        previewCount += 1;
      }
    }
    const record: ExportRecord = {
      token, source, reference, receiver, target, title: pack.title, publisher: pack.publisher,
      sticker_count: pack.stickers.length,
      part_count: files.filter(({ name }) => name.endsWith(".wastickers")).length
        || files.filter(({ name }) => isArchive(name)).length || files.length,
      digest: digest(pack, receiver, target), directory, files, publish_result: publishResult,
      preview_count: previewCount, created_at: timestamp(),
    };
    this.db.prepare(`
      INSERT INTO exports (
        token, source, reference, receiver, target, title, publisher, sticker_count, part_count,
        digest, directory, files_json, publish_result, preview_count, created_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    `).run(token, source, reference, receiver, target, record.title, record.publisher, record.sticker_count,
      record.part_count, record.digest, directory, JSON.stringify(files.map(({ name, download_name, size }) =>
        ({ name, download_name, size }))), publishResult, previewCount, record.created_at);
    return record;
  }

  getExport(token: string): ExportRecord | null {
    const record = this.readExportRecord(token);
    if (record) record.files = record.files.filter(({ path }) => statSync(path, { throwIfNoEntry: false })?.isFile());
    return record;
  }

  private readExportRecord(token: string): ExportRecord | null {
    if (!VALID_TOKEN.test(token)) return null;
    const row = this.db.prepare("SELECT * FROM exports WHERE token = ?").get(token) as
      (ExportRow & { files_json: string }) | undefined;
    if (!row) return null;
    const { files_json, ...record } = row;
    const files: ExportFile[] = [];
    if (record.directory) {
      for (const file of JSON.parse(files_json) as Omit<ExportFile, "path">[]) {
        if (basename(file.name) !== file.name) continue;
        files.push({ ...file, path: join(record.directory, file.name) });
      }
    }
    return { ...record, files };
  }

  getExportFile(token: string, filename: string): ExportFile | null {
    return this.getExport(token)?.files.find((file) => file.name === filename) ?? null;
  }

  bundleExportZip(token: string): [string, Uint8Array] | null {
    const record = this.getExport(token);
    if (!record?.files.length) return null;
    const entries = Object.fromEntries(record.files.map((file) => [file.download_name, readFileSync(file.path)]));
    return [`${safeSlug(record.title)}-${record.receiver}-all.zip`, zipSync(entries)];
  }

  getPreview(token: string, index: number): string | null {
    if (!VALID_TOKEN.test(token) || !Number.isInteger(index) || index < 0 || index >= MAX_PREVIEW_STICKERS) return null;
    const path = join(this.previewsDir, token, `${String(index).padStart(3, "0")}.png`);
    return statSync(path, { throwIfNoEntry: false })?.isFile() ? path : null;
  }

  listPreviewIndices(token: string): number[] {
    return Array.from({ length: MAX_PREVIEW_STICKERS }, (_, index) => index)
      .filter((index) => this.getPreview(token, index) !== null);
  }

  async convertAndStore(source: string, reference: string, receiver = "whatsapp",
    { target = "", title = "", generatePreviews = true } = {}): Promise<ExportRecord> {
    const pack = await this.deps.readPack(source, reference, { title });
    const [delivery, result] = await this.deps.executeTransfer(pack, source, reference, receiver, {
      outputDir: this.exportsDir, target,
    });
    return this.saveExport(pack, source, reference, receiver, target, delivery, result, { generatePreviews });
  }

  addTracked(source: string, reference: string, receiver = "whatsapp",
    { target = "", chatId = "" }: { target?: string; chatId?: string | null } = {}): TrackedPack {
    if (!PROVIDERS[source] || source === "files" || source === "mobile") {
      throw new TransferError(`Tracking is not supported for source '${source}'.`);
    }
    const provider = PROVIDERS[receiver];
    if (!provider) throw new TransferError(`Unsupported receiver '${receiver}'.`);
    if (!provider.write && !provider.publish) throw new TransferError(`Provider '${receiver}' cannot receive packs.`);
    if (provider.publish && !target.trim()) throw new TransferError(`Receiver '${receiver}' requires a destination target.`);
    const keys = [source, reference.trim(), receiver, target.trim(), chatId ?? ""] as const;
    this.db.prepare(`
      INSERT INTO tracked_packs (source, reference, receiver, target, chat_id, created_at)
        VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(source, reference, receiver, target, chat_id) DO NOTHING
    `).run(...keys, timestamp());
    return this.db.prepare(`
      SELECT * FROM tracked_packs WHERE source = ? AND reference = ? AND receiver = ? AND target = ? AND chat_id = ?
    `).get(...keys) as unknown as TrackedPack;
  }

  listTracked({ chatId }: { chatId?: string | null } = {}): TrackedPack[] {
    const rows = chatId == null
      ? this.db.prepare("SELECT * FROM tracked_packs ORDER BY id DESC").all()
      : this.db.prepare("SELECT * FROM tracked_packs WHERE chat_id = ? ORDER BY id DESC").all(chatId);
    return rows as unknown as TrackedPack[];
  }

  getTracked(id: number): TrackedPack | null {
    return (this.db.prepare("SELECT * FROM tracked_packs WHERE id = ?").get(id) as unknown as TrackedPack) ?? null;
  }

  recordTrackedPartStatus(id: number, exportToken: string, index: number, status: TrackedPartStatus): boolean {
    const result = this.db.prepare(`
      UPDATE tracked_packs SET last_notified_parts = json_patch(last_notified_parts, ?)
      WHERE id = ? AND last_export_token = ? AND chat_id != ''
    `).run(JSON.stringify({ [index]: status }), id, exportToken);
    return Number(result.changes) > 0;
  }

  markTrackedNotified(id: number, exportToken: string): void {
    this.db.prepare(`
      UPDATE tracked_packs SET last_notified_digest = last_digest
      WHERE id = ? AND last_export_token = ? AND chat_id != ''
    `).run(id, exportToken);
  }

  removeTracked(id: number, { chatId }: { chatId?: string | null } = {}): boolean {
    const result = chatId == null ? this.db.prepare("DELETE FROM tracked_packs WHERE id = ?").run(id)
      : this.db.prepare("DELETE FROM tracked_packs WHERE id = ? AND chat_id = ?").run(id, chatId);
    return Number(result.changes) > 0;
  }

  async syncTracked(id: number, { generatePreviews = true } = {}): Promise<SyncResult> {
    const active = this.activeSyncs.get(id);
    if (active) {
      const result = await active;
      return { ...result, changed: false };
    }
    const item = this.getTracked(id);
    if (!item) throw new TransferError("Tracked pack not found.");
    const work = this.syncItem(item, generatePreviews);
    this.activeSyncs.set(id, work);
    try {
      return await work;
    } finally {
      this.activeSyncs.delete(id);
    }
  }

  private async syncItem(item: TrackedPack, generatePreviews: boolean): Promise<SyncResult> {
    const { id, source, reference, receiver, target } = item;
    const now = timestamp();
    try {
      const pack = await this.deps.readPack(source, reference);
      const newDigest = digest(pack, receiver, target);
      const existing = item.last_export_token ? this.readExportRecord(item.last_export_token) : null;
      if (item.last_digest === newDigest && (item.last_publish_result || await exportIsIntact(existing))) {
        this.db.prepare(`
          UPDATE tracked_packs SET title = ?, sticker_count = ?, last_checked_at = ?, last_error = '' WHERE id = ?
        `).run(pack.title, pack.stickers.length, now, id);
        return { tracked: this.getTracked(id) ?? item, changed: false, export: existing, error: "" };
      }
      if (!this.getTracked(id)) return { tracked: item, changed: false, export: null, error: "Tracked pack not found." };
      const [delivery, published] = await this.deps.executeTransfer(pack, source, reference, receiver, {
        outputDir: this.exportsDir, target,
      });
      const record = await this.saveExport(pack, source, reference, receiver, target, delivery, published, { generatePreviews });
      this.db.prepare(`
        UPDATE tracked_packs SET title = ?, last_digest = ?, last_export_token = ?, last_publish_result = ?,
          last_notified_parts = '{}', sticker_count = ?, last_checked_at = ?, last_changed_at = ?, last_error = ''
        WHERE id = ?
      `).run(pack.title, newDigest, record.token, published, pack.stickers.length, now, now, id);
      const tracked = this.getTracked(id);
      return { tracked: tracked ?? item, changed: Boolean(tracked), export: tracked ? record : null, error: "" };
    } catch (error) {
      const message = error instanceof TransferError ? error.message : "Sync failed.";
      this.db.prepare("UPDATE tracked_packs SET last_checked_at = ?, last_error = ? WHERE id = ?")
        .run(now, message.slice(0, 500), id);
      return { tracked: this.getTracked(id) ?? item, changed: false, export: null, error: message };
    }
  }

  async syncAll({ chatId, generatePreviews = true }: { chatId?: string | null; generatePreviews?: boolean } = {}): Promise<SyncResult[]> {
    const results: SyncResult[] = [];
    for (const item of this.listTracked({ chatId })) {
      if (this.getTracked(item.id)) results.push(await this.syncTracked(item.id, { generatePreviews }));
    }
    return results;
  }
}
