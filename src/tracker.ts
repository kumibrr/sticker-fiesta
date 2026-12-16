import { randomBytes } from "node:crypto";
import { existsSync, mkdirSync, readdirSync, rmSync, statSync } from "node:fs";
import { lstat, readFile, rename, writeFile } from "node:fs/promises";
import { homedir } from "node:os";
import { basename, dirname, join, resolve } from "node:path";
import { DatabaseSync } from "node:sqlite";
import sharp from "sharp";
import { streamZipFiles, streamZipSize } from "./archives.ts";
import { parseTelegramName, renderFrames } from "./media.ts";
import { MAX_STICKERS, TransferError } from "./model.ts";
import type { Pack, Sticker } from "./model.ts";
import { parseDiscordDestination, parseDiscordReference } from "./providers/discord.ts";
import { normalizeMatrixReference } from "./providers/matrix.ts";
import { isWhatsappCatalogReference, parseWhatsappLink } from "./providers/whatsapp.ts";
import { whatsappArchiveVariant } from "./receivers.ts";
import { executeTransfer, PROVIDERS, readPack, trackingIssue } from "./registry.ts";
import { digest, verifyDelivery } from "./transfer.ts";
import type { Delivery } from "./transfer.ts";
import { WorkerLock } from "./worker-lock.ts";

export interface ExportFile {
  name: string;
  download_name: string;
  size: number;
  path: string;
}

interface ExportRow {
  token: string;
  owner_id: number | null;
  source: string;
  reference: string;
  receiver: string;
  target: string;
  title: string;
  publisher: string;
  sticker_count: number;
  part_count: number;
  digest: string;
  delivery_digest: string | null;
  directory: string | null;
  publish_result: string | null;
  preview_count: number;
  created_at: number;
}

export interface ExportRecord extends ExportRow {
  files: ExportFile[];
  missing_file_count?: number;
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
  repaired?: true;
  export: ExportRecord | null;
  error: string;
  busy?: true;
  duplicateOf?: number;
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
  allowPublishing?: boolean;
  readPack?: (...args: Parameters<typeof readPack>) => Pack | Promise<Pack>;
  executeTransfer?: (...args: Parameters<typeof executeTransfer>) =>
    [Delivery | null, string | null] | ReturnType<typeof executeTransfer>;
}

type TrackerScope = { chatId?: string | null; accountId?: number };

function trackerOwner(chatId: string | null): number | undefined {
  const match = /^(?:web:)?([1-9][0-9]*)$/.exec(chatId ?? "");
  const id = Number(match?.[1]);
  return Number.isSafeInteger(id) ? id : undefined;
}

function trackerFilter({ chatId, accountId }: TrackerScope): [string, string[]] {
  if (accountId !== undefined) return ["chat_id IN (?, ?)", [String(accountId), `web:${accountId}`]];
  if (chatId === "") return ["(chat_id = '' OR chat_id IS NULL)", []];
  return chatId == null ? ["1", []] : ["chat_id = ?", [chatId]];
}

function trackedSourceReference(source: string, reference: string): string {
  const value = reference.trim();
  if (source === "telegram") return parseTelegramName(value);
  if (source === "discord") return parseDiscordReference(value).reference;
  if (source === "matrix") return normalizeMatrixReference(value);
  if (source === "whatsapp" && isWhatsappCatalogReference(value)) {
    return `https://wa.me/stickerpack/${parseWhatsappLink(value)}`;
  }
  return value;
}

function trackedDestination(receiver: string, value: string): string {
  if (receiver === "discord") return parseDiscordDestination(value);
  if (receiver === "matrix") return normalizeMatrixReference(value);
  return value.trim();
}

const PREVIEWS_COMPLETE = ".complete-v2";
const TELEGRAM_POLL_WINDOW_SECONDS = 120;
const AUTH_SESSION_TTL_SECONDS = 30 * 24 * 60 * 60;
const VALID_TOKEN = /^[A-Za-z0-9_-]{16,64}$/;
const isArchive = (name: string) => /\.(?:wastickers|zip|stickerfiesta)$/.test(name);
const timestamp = () => Math.floor(Date.now() / 1000);

export function expandHome(path: string): string {
  return path === "~" ? homedir() : path.startsWith("~/") ? join(homedir(), path.slice(2)) : path;
}

export function safeSlug(value: string, fallback = "sticker-pack"): string {
  const allowed = value.normalize("NFC").trim()
    .replace(/[^\p{L}\p{M}\p{N}\p{Extended_Pictographic}\p{Emoji_Modifier}\p{Regional_Indicator}._-]+/gu, "-")
    .replace(/^[-._]+/, "");
  let slug = "";
  let size = 0;
  for (const character of Array.from(allowed).slice(0, 64)) {
    size += Buffer.byteLength(character);
    if (size > 200) break;
    slug += character;
  }
  slug = slug.replace(/[-._]+$/, "") || fallback;
  return /^(?:CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])(?:\.|$)/i.test(slug) ? "_" + slug : slug;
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
    const { frames } = await renderFrames(sticker, { firstFrameOnly: true });
    const frame = frames[0];
    if (!frame) return null;
    return await sharp(frame.rgba, { raw: { width: frame.width, height: frame.height, channels: 4 } }).resize(128, 128, {
      fit: "inside", withoutEnlargement: true,
    }).png().toBuffer();
  } catch {
    return null;
  }
}

async function exportIsIntact(record: ExportRecord | null, file?: ExportFile): Promise<boolean> {
  if (!record?.directory || !record.files.length) return false;
  try {
    const expectedFiles = record.files;
    const fileName = file?.name;
    if (record.delivery_digest) {
      return verifyDelivery(record.directory, { revision: record.delivery_digest, expectedFiles, fileName });
    }
    // Standard deliveries include SHA-256 checksums in the transfer manifest.
    const hasManifest = await lstat(join(record.directory, "transfer.json")).then(() => true, (error: NodeJS.ErrnoException) => {
      if (error.code !== "ENOENT") throw error;
      return false;
    });
    if (hasManifest) {
      // Older ordinary exports used the same digest for the logical export and the delivery.
      const revision = record.receiver !== "mobile" && !record.target ? record.digest : undefined;
      return verifyDelivery(record.directory, { revision, expectedFiles, fileName });
    }
    for (const { path, size } of file ? [file] : record.files) {
      const info = await lstat(path);
      if (!info.isFile() || !info.size || info.size !== size) return false;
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
  private readonly worker: WorkerLock;

  constructor(root: string, deps: FiestaStoreDeps = {}) {
    this.root = resolve(expandHome(root));
    this.worker = new WorkerLock(join(this.root, ".worker-locks"));
    this.exportsDir = join(this.root, "exports");
    this.previewsDir = join(this.root, "previews");
    this.dbPath = join(this.root, "fiesta.sqlite3");
    this.deps = {
      allowPublishing: deps.allowPublishing ?? true,
      readPack: deps.readPack ?? readPack,
      executeTransfer: deps.executeTransfer ?? executeTransfer,
    };
    mkdirSync(this.exportsDir, { recursive: true });
    mkdirSync(this.previewsDir, { recursive: true });
    this.db = new DatabaseSync(this.dbPath);
    this.db.exec(`
      PRAGMA busy_timeout=10000;
      PRAGMA journal_mode=WAL;
      PRAGMA synchronous=NORMAL;
      PRAGMA temp_store=MEMORY;
      PRAGMA mmap_size=67108864;
      PRAGMA cache_size=-8192;
      CREATE TABLE IF NOT EXISTS exports (
        token TEXT PRIMARY KEY,
        owner_id INTEGER,
        source TEXT NOT NULL,
        reference TEXT NOT NULL,
        receiver TEXT NOT NULL,
        target TEXT NOT NULL,
        title TEXT NOT NULL,
        publisher TEXT NOT NULL,
        sticker_count INTEGER NOT NULL,
        part_count INTEGER NOT NULL,
        digest TEXT NOT NULL,
        delivery_digest TEXT,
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
      CREATE TABLE IF NOT EXISTS account_work (
        id TEXT PRIMARY KEY,
        owner_id INTEGER NOT NULL,
        host TEXT NOT NULL,
        pid INTEGER NOT NULL
      );
      CREATE INDEX IF NOT EXISTS account_work_owner ON account_work (owner_id);
      CREATE TABLE IF NOT EXISTS tracked_sync_work (
        tracked_id INTEGER PRIMARY KEY,
        host TEXT NOT NULL,
        pid INTEGER NOT NULL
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
      const exportColumns = new Set(this.db.prepare("PRAGMA table_info(exports)").all().map(({ name }) => name));
      if (!exportColumns.has("delivery_digest")) {
        this.db.exec("ALTER TABLE exports ADD COLUMN delivery_digest TEXT");
      }
      if (!exportColumns.has("owner_id")) {
        this.db.exec("ALTER TABLE exports ADD COLUMN owner_id INTEGER");
        const linked = this.db.prepare("SELECT chat_id, last_export_token FROM tracked_packs WHERE last_export_token IS NOT NULL")
          .all() as { chat_id: string | null; last_export_token: string }[];
        const update = this.db.prepare("UPDATE exports SET owner_id = ? WHERE token = ? AND owner_id IS NULL");
        for (const { chat_id, last_export_token } of linked) {
          const owner = trackerOwner(chat_id);
          if (owner !== undefined) update.run(owner, last_export_token);
        }
      }
      this.db.exec("CREATE INDEX IF NOT EXISTS exports_owner ON exports (owner_id)");
      this.db.exec("COMMIT");
    } catch (error) {
      this.db.exec("ROLLBACK");
      this.db.close();
      throw error;
    }
  }

  close(): void {
    this.db.close();
    this.worker.close();
  }

  getState(key: string, fallback = ""): string {
    return (this.db.prepare("SELECT value FROM bot_state WHERE key = ?").get(key)?.value as string | undefined) ?? fallback;
  }

  setState(key: string, value: string): void {
    this.db.prepare("INSERT INTO bot_state VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value")
      .run(key, value);
  }

  recordTelegramPoll(): void {
    this.setState("telegram_last_poll_at", String(timestamp()));
  }

  hasRecentTelegramPoll(): boolean {
    const lastPoll = Number(this.getState("telegram_last_poll_at"));
    const age = timestamp() - lastPoll;
    return lastPoll > 0 && age >= 0 && age < TELEGRAM_POLL_WINDOW_SECONDS;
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
      const consumed = this.db.prepare(`
        UPDATE auth_challenges SET status = 'consumed', session_token = NULL
        WHERE nonce = ? AND status = 'approved' AND session_token = ?
      `).run(nonce, row.session_token);
      if (!Number(consumed.changes)) return { status: "expired" };
      return {
        status: "approved",
        session_token: row.session_token,
        user: { id: row.telegram_user_id, username: row.telegram_username, name: row.telegram_name },
      };
    }
    return { status: "pending", expires_at: row.expires_at };
  }

  cancelAuthChallenge(nonce: string): void {
    if (!VALID_TOKEN.test(nonce)) return;
    this.db.exec("BEGIN IMMEDIATE");
    try {
      const removed = this.db.prepare(`
        DELETE FROM auth_challenges WHERE nonce = ? AND status IN ('pending', 'approved')
        RETURNING session_token
      `).get(nonce) as { session_token: string | null } | undefined;
      if (removed?.session_token) this.revokeAuthSession(removed.session_token);
      this.db.exec("COMMIT");
    } catch (error) {
      this.db.exec("ROLLBACK");
      throw error;
    }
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

  deleteAccount(token: string): "deleted" | "active" | "unauthorized" {
    this.db.exec("BEGIN IMMEDIATE");
    try {
      const session = this.getAuthSession(token);
      if (!session) {
        this.db.exec("COMMIT");
        return "unauthorized";
      }
      const ownerId = session.user.id;
      if (this.hasAccountWork(ownerId)) {
        this.db.exec("COMMIT");
        return "active";
      }
      const exports = this.db.prepare("SELECT token, directory FROM exports WHERE owner_id = ?")
        .all(ownerId) as { token: string; directory: string | null }[];
      for (const { token } of exports) {
        if (VALID_TOKEN.test(token)) rmSync(join(this.previewsDir, token), { recursive: true, force: true });
      }
      rmSync(this.exportDirectory(ownerId), { recursive: true, force: true });
      // Older bot exports may share a directory with other accounts.
      const legacyDirectories = new Set(exports.map(({ directory }) => directory));
      const shared = this.db.prepare("SELECT 1 FROM exports WHERE directory = ? AND owner_id IS NOT ? LIMIT 1");
      for (const directory of legacyDirectories) {
        if (directory && dirname(directory) === this.exportsDir && basename(directory) !== "accounts" &&
            !shared.get(directory, ownerId)) {
          rmSync(directory, { recursive: true, force: true });
        }
      }
      this.db.prepare("DELETE FROM exports WHERE owner_id = ?").run(ownerId);
      const [where, params] = trackerFilter({ accountId: ownerId });
      this.db.prepare(`DELETE FROM tracked_packs WHERE ${where}`).run(...params);
      this.db.prepare("DELETE FROM auth_challenges WHERE telegram_user_id = ?").run(ownerId);
      this.db.prepare("DELETE FROM auth_sessions WHERE telegram_user_id = ?").run(ownerId);
      this.db.exec("COMMIT");
      return "deleted";
    } catch (error) {
      this.db.exec("ROLLBACK");
      throw error;
    }
  }

  private hasAccountWork(ownerId: number): boolean {
    const jobs = this.db.prepare("SELECT id, host, pid FROM account_work WHERE owner_id = ?")
      .all(ownerId) as { id: string; host: string; pid: number }[];
    for (const { id, host, pid } of jobs) {
      if (this.worker.isRunning(host, pid)) return true;
      this.db.prepare("DELETE FROM account_work WHERE id = ?").run(id);
    }
    return false;
  }

  async withAuthSession<T>(session: AuthSession, work: () => T | Promise<T>): Promise<T | null> {
    return this.withAccountWork(session.user.id, async () => this.getAuthSession(session.token) ? work() : null);
  }

  private async withAccountWork<T>(ownerId: number | undefined, work: () => Promise<T>): Promise<T> {
    if (ownerId === undefined) return work();
    // The web server and the standalone Telegram bot can share this database.
    const id = randomBytes(18).toString("base64url");
    this.db.prepare("INSERT INTO account_work (id, owner_id, host, pid) VALUES (?, ?, ?, ?)")
      .run(id, ownerId, this.worker.acquire(), process.pid);
    try {
      return await work();
    } finally {
      this.db.prepare("DELETE FROM account_work WHERE id = ?").run(id);
    }
  }

  async saveExport(
    pack: Pack, source: string, reference: string, receiver: string, target: string,
    delivery: Delivery | null, publishResult: string | null,
    { generatePreviews = true, ownerId, repair }: { generatePreviews?: boolean; ownerId?: number; repair?: ExportRecord } = {},
  ): Promise<ExportRecord> {
    const directory = delivery?.directory ?? null;
    const deliveryDigest = delivery?.revision ?? null;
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
    const revision = digest(pack, receiver, target);
    const owner = ownerId ?? null;
    if (repair && directory && files.length && !publishResult && !repair.publish_result &&
        repair.owner_id === owner && repair.digest === revision && repair.source === source &&
        repair.reference === reference && repair.receiver === receiver && repair.target === target &&
        (repair.delivery_digest === null || repair.delivery_digest === deliveryDigest) &&
        repair.files.length === files.length && repair.files.every(({ name, size }, index) => {
          const rebuilt = files[index];
          return name === rebuilt.name && size === rebuilt.size;
        })) {
      // Keep the existing token and download names when only the stored files need replacement.
      const updated = this.db.prepare("UPDATE exports SET directory = ?, delivery_digest = ? WHERE token = ? AND directory = ?")
        .run(directory, deliveryDigest, repair.token, repair.directory);
      if (updated.changes) {
        const record = {
          ...repair,
          directory,
          delivery_digest: deliveryDigest,
          files: files.map((file, index) => ({ ...file, download_name: repair.files[index].download_name })),
        };
        if (generatePreviews) await this.restorePreviews(record, pack);
        return record;
      }
    }
    const token = randomBytes(18).toString("base64url");
    const record: ExportRecord = {
      token, owner_id: owner, source, reference, receiver, target, title: pack.title, publisher: pack.publisher,
      sticker_count: pack.stickers.length,
      part_count: files.filter(({ name }) => name.endsWith(".wastickers")).length
        || files.filter(({ name }) => isArchive(name)).length || files.length,
      digest: revision, delivery_digest: deliveryDigest, directory, files, publish_result: publishResult,
      preview_count: 0, created_at: timestamp(),
    };
    this.db.prepare(`
      INSERT INTO exports (
        token, source, reference, receiver, target, title, publisher, sticker_count, part_count,
        digest, delivery_digest, directory, files_json, publish_result, preview_count, created_at, owner_id
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    `).run(token, source, reference, receiver, target, record.title, record.publisher, record.sticker_count,
      record.part_count, record.digest, deliveryDigest, directory, JSON.stringify(files.map(({ name, download_name, size }) =>
        ({ name, download_name, size }))), publishResult, record.preview_count, record.created_at, record.owner_id);
    if (generatePreviews) await this.restorePreviews(record, pack);
    return record;
  }

  getExport(token: string, ownerId?: number | null): ExportRecord | null {
    const record = this.readExportRecord(token);
    if (!record || (ownerId !== undefined && record.owner_id !== ownerId)) return null;
    const files = record.files.filter(({ path, size }) => {
      const current = statSync(path, { throwIfNoEntry: false });
      return size > 0 && current?.isFile() && current.size === size;
    });
    const missing = record.files.length - files.length;
    if (missing) return { ...record, files, missing_file_count: missing };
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

  async getExportFile(token: string, filename: string): Promise<ExportFile | null> {
    const record = this.readExportRecord(token);
    const file = record?.files.find(({ name }) => name === filename);
    return file && await exportIsIntact(record, file) ? file : null;
  }

  async bundleExportZip(token: string) {
    const record = this.readExportRecord(token);
    if (!record || !await exportIsIntact(record)) return null;
    if (record.receiver === "whatsapp" && record.files.length !== record.part_count) return null;
    return {
      name: `${safeSlug(record.title)}-${record.receiver}-all.zip`,
      body: streamZipFiles(new Map(record.files.map((file) => [file.download_name, file.path]))),
      size: streamZipSize(new Map(record.files.map((file) => [file.download_name, file.size]))),
    };
  }

  getPreview(token: string, index: number): string | null {
    if (!VALID_TOKEN.test(token) || !Number.isInteger(index) || index < 0 || index >= MAX_STICKERS) return null;
    const path = join(this.previewsDir, token, `${String(index).padStart(3, "0")}.png`);
    try {
      const info = statSync(path, { throwIfNoEntry: false });
      return info?.isFile() && info.size > 0 ? path : null;
    } catch {
      return null;
    }
  }

  listPreviewIndices(token: string): number[] {
    if (!VALID_TOKEN.test(token)) return [];
    try {
      return readdirSync(join(this.previewsDir, token))
        .filter((name) => /^\d{3}\.png$/.test(name))
        .map((name) => Number(name.slice(0, 3)))
        .filter((index) => this.getPreview(token, index) !== null)
        .sort((a, b) => a - b);
    } catch {
      return [];
    }
  }

  private async fillPreviews(pack: Pack, token: string, cached: number[]): Promise<number> {
    const directory = join(this.previewsDir, token);
    mkdirSync(directory, { recursive: true });
    const available = new Set(cached);
    for (const [index, sticker] of pack.stickers.entries()) {
      if (available.has(index)) continue;
      const png = await renderPreviewPng(sticker);
      if (!png) continue;
      const path = join(directory, `${String(index).padStart(3, "0")}.png`);
      await writeFile(path + ".tmp", png);
      await rename(path + ".tmp", path);
      available.add(index);
    }
    // An attempted gallery can legitimately have no renderable artworks.
    await writeFile(join(directory, PREVIEWS_COMPLETE), "");
    return available.size;
  }

  private async restorePreviews(record: ExportRecord, pack: Pack): Promise<void> {
    try {
      const cached = this.listPreviewIndices(record.token);
      // The old .complete marker only covered the first 40 stickers.
      const completed = existsSync(join(this.previewsDir, record.token, PREVIEWS_COMPLETE));
      const count = !completed || cached.length < record.preview_count
        ? await this.fillPreviews(pack, record.token, cached) : cached.length;
      if (count !== record.preview_count) {
        this.db.prepare("UPDATE exports SET preview_count = ? WHERE token = ?").run(count, record.token);
        record.preview_count = count;
      }
    } catch {
      // The export remains usable if optional thumbnails cannot be restored.
    }
  }

  private assertPublishingAllowed(receiver: string): void {
    if (!this.deps.allowPublishing && PROVIDERS[receiver]?.publish) {
      throw new TransferError("Direct publishing is disabled on this instance.");
    }
  }

  async convertAndStore(source: string, reference: string, receiver = "whatsapp",
    { target = "", title = "", selection, generatePreviews = true, ownerId }:
      { target?: string; title?: string; selection?: string; generatePreviews?: boolean; ownerId?: number } = {}): Promise<ExportRecord> {
    this.assertPublishingAllowed(receiver);
    return this.withAccountWork(ownerId, async () => {
      const pack = await this.deps.readPack(source, reference, selection === undefined ? { title } : { title, selection });
      const [delivery, result] = await this.deps.executeTransfer(pack, source, reference, receiver, {
        outputDir: this.exportDirectory(ownerId), target,
      });
      return this.saveExport(pack, source, reference, receiver, target, delivery, result, { generatePreviews, ownerId });
    });
  }

  private exportDirectory(ownerId?: number): string {
    return ownerId === undefined ? this.exportsDir : join(this.exportsDir, "accounts", String(ownerId));
  }

  addTracked(source: string, reference: string, receiver = "whatsapp",
    { target = "", chatId = "" }: { target?: string; chatId?: string | null } = {}): TrackedPack {
    if (!PROVIDERS[source] || source === "files" || source === "mobile") {
      throw new TransferError(`Tracking is not supported for source '${source}'.`);
    }
    this.assertPublishingAllowed(receiver);
    const provider = PROVIDERS[receiver];
    if (!provider) throw new TransferError(`Unsupported receiver '${receiver}'.`);
    if (!provider.write && !provider.publish) throw new TransferError(`Provider '${receiver}' cannot receive packs.`);
    const issue = trackingIssue(receiver);
    if (issue) throw new TransferError(issue);
    if (provider.publish && !target.trim()) throw new TransferError(`Receiver '${receiver}' requires a destination target.`);
    const sourceReference = trackedSourceReference(source, reference);
    const destination = trackedDestination(receiver, target);
    const chat = chatId ?? "";
    const keys = [source, sourceReference, receiver, destination, chat] as const;
    const existing = this.findTrackedAlias(...keys);
    if (existing) return existing;
    this.db.prepare(`
      INSERT INTO tracked_packs (source, reference, receiver, target, chat_id, created_at)
        VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(source, reference, receiver, target, chat_id) DO NOTHING
    `).run(...keys, timestamp());
    return this.db.prepare(`
      SELECT * FROM tracked_packs WHERE source = ? AND reference = ? AND receiver = ? AND target = ? AND chat_id = ?
    `).get(...keys) as unknown as TrackedPack;
  }

  registerTrackedTelegramPack(reference: string, chatId: string, title?: string, stickerCount?: number): TrackedPack {
    const item = this.addTracked("telegram", reference, "whatsapp", { chatId });
    const nextTitle = title?.trim() || "";
    const nextCount = typeof stickerCount === "number" && stickerCount > 0 ? stickerCount : 0;
    if ((nextTitle && !item.title) || (nextCount > 0 && item.sticker_count === 0)) {
      this.db.prepare(`
        UPDATE tracked_packs
           SET title = CASE WHEN title = '' AND ? != '' THEN ? ELSE title END,
               sticker_count = CASE WHEN sticker_count = 0 AND ? > 0 THEN ? ELSE sticker_count END
         WHERE id = ?
      `).run(nextTitle, nextTitle, nextCount, nextCount, item.id);
      return this.db.prepare("SELECT * FROM tracked_packs WHERE id = ?").get(item.id) as unknown as TrackedPack;
    }
    return item;
  }

  private telegramCoverPath(name: string): string {
    const safe = name.toLowerCase().replace(/[^a-z0-9_]/g, "");
    return join(this.previewsDir, "covers", `${safe}.png`);
  }

  async getTelegramCover(name: string): Promise<Buffer | null> {
    try {
      return await readFile(this.telegramCoverPath(name));
    } catch {
      return null;
    }
  }

  async saveTelegramCover(name: string, png: Buffer): Promise<void> {
    const dir = join(this.previewsDir, "covers");
    mkdirSync(dir, { recursive: true });
    const target = this.telegramCoverPath(name);
    const tmp = `${target}.${process.pid}.${Date.now()}.tmp`;
    await writeFile(tmp, png);
    await rename(tmp, target);
  }

  private findTrackedAlias(source: string, reference: string, receiver: string, target: string, chatId: string): TrackedPack | undefined {
    if (!["discord", "telegram", "whatsapp", "matrix"].includes(source) &&
        receiver !== "discord" && receiver !== "matrix") return undefined;
    const [where, params] = trackerFilter({ chatId });
    const candidates = this.db.prepare(`
      SELECT * FROM tracked_packs WHERE source = ? AND receiver = ? AND ${where} ORDER BY id
    `).all(source, receiver, ...params) as unknown as TrackedPack[];
    return candidates.find((item) => {
      try {
        return trackedDestination(receiver, item.target) === target &&
          trackedSourceReference(source, item.reference) === reference;
      } catch (error) {
        if (error instanceof TransferError) return false;
        throw error;
      }
    });
  }

  listTracked(scope: TrackerScope = {}): TrackedPack[] {
    const [where, params] = trackerFilter(scope);
    const rows = this.db.prepare(`SELECT * FROM tracked_packs WHERE ${where} ORDER BY id DESC`).all(...params);
    return rows as unknown as TrackedPack[];
  }

  getTracked(id: number, scope: TrackerScope = {}): TrackedPack | null {
    const [where, params] = trackerFilter(scope);
    const row = this.db.prepare(`SELECT * FROM tracked_packs WHERE id = ? AND ${where}`).get(id, ...params);
    return (row as unknown as TrackedPack) ?? null;
  }

  recordTrackedPartStatus(id: number, exportToken: string, part: number | "bundle", status: TrackedPartStatus): boolean {
    const result = this.db.prepare(`
      UPDATE tracked_packs SET last_notified_parts = json_patch(last_notified_parts, ?)
      WHERE id = ? AND last_export_token = ? AND chat_id != ''
    `).run(JSON.stringify({ [part]: status }), id, exportToken);
    return Number(result.changes) > 0;
  }

  markTrackedNotified(id: number, exportToken: string): void {
    this.db.prepare(`
      UPDATE tracked_packs SET last_notified_digest = last_digest
      WHERE id = ? AND last_export_token = ? AND chat_id != ''
    `).run(id, exportToken);
  }

  async deliverTracked(id: number, chatId: string, exportToken: string,
    send: (current: TrackedPack, record: ExportRecord) => Promise<boolean>): Promise<boolean> {
    if (!this.acquireTrackedSync(id)) return false;
    try {
      return await this.withAccountWork(trackerOwner(chatId), async () => {
        const current = this.getTracked(id);
        if (!current || current.chat_id !== chatId || current.last_export_token !== exportToken ||
            current.last_notified_digest === current.last_digest) return false;
        const record = this.readExportRecord(exportToken);
        if (!record || !await send(current, record)) return false;
        this.markTrackedNotified(id, exportToken);
        return true;
      });
    } finally {
      this.releaseTrackedSync(id);
    }
  }

  removeTracked(id: number, scope: TrackerScope = {}): "removed" | "busy" | "missing" {
    if (!this.getTracked(id, scope)) return "missing";
    if (!this.acquireTrackedSync(id)) return "busy";
    try {
      const [where, params] = trackerFilter(scope);
      const result = this.db.prepare(`DELETE FROM tracked_packs WHERE id = ? AND ${where}`).run(id, ...params);
      return result.changes ? "removed" : "missing";
    } finally {
      this.releaseTrackedSync(id);
    }
  }

  async syncTracked(id: number, { generatePreviews = true } = {}): Promise<SyncResult> {
    const active = this.activeSyncs.get(id);
    if (active) {
      const result = await active;
      return { ...result, changed: false, repaired: undefined };
    }
    const item = this.getTracked(id);
    if (!item) throw new TransferError("Tracked pack not found.");
    if (!this.acquireTrackedSync(id)) {
      return { tracked: item, changed: false, export: null, error: "This pack is already syncing.", busy: true };
    }
    try {
      const work = this.withAccountWork(trackerOwner(item.chat_id), () => this.syncItem(item, generatePreviews));
      this.activeSyncs.set(id, work);
      return await work;
    } finally {
      this.activeSyncs.delete(id);
      this.releaseTrackedSync(id);
    }
  }

  private releaseTrackedSync(id: number): void {
    this.db.prepare("DELETE FROM tracked_sync_work WHERE tracked_id = ? AND host = ? AND pid = ?")
      .run(id, this.worker.label, process.pid);
  }

  private acquireTrackedSync(id: number): boolean {
    const worker = this.worker.acquire();
    const insert = this.db.prepare("INSERT OR IGNORE INTO tracked_sync_work VALUES (?, ?, ?)");
    if (insert.run(id, worker, process.pid).changes) return true;
    const existing = this.db.prepare("SELECT host, pid FROM tracked_sync_work WHERE tracked_id = ?")
      .get(id) as { host: string; pid: number } | undefined;
    if (!existing) return Boolean(insert.run(id, worker, process.pid).changes);
    if (this.worker.isRunning(existing.host, existing.pid)) return false;
    // Replace only the inspected entry, in case another worker recovered it first.
    return Boolean(this.db.prepare("UPDATE tracked_sync_work SET host = ?, pid = ? WHERE tracked_id = ? AND host = ? AND pid = ?")
      .run(worker, process.pid, id, existing.host, existing.pid).changes);
  }

  private async syncItem(item: TrackedPack, generatePreviews: boolean): Promise<SyncResult> {
    const { id, source, reference, receiver, target } = item;
    const ownerId = trackerOwner(item.chat_id);
    const now = timestamp();
    try {
      if (!this.getTracked(id)) return { tracked: item, changed: false, export: null, error: "Tracked pack not found." };
      this.assertPublishingAllowed(receiver);
      const issue = trackingIssue(receiver);
      if (issue) throw new TransferError(issue);
      const active = this.findTrackedAlias(source, trackedSourceReference(source, reference), receiver,
        trackedDestination(receiver, target), item.chat_id ?? "");
      if (active && active.id < id) {
        const error = `Duplicate of tracked pack #${active.id}. Sync runs on that rule.`;
        this.db.prepare("UPDATE tracked_packs SET last_error = ? WHERE id = ?").run(error, id);
        const tracked = this.getTracked(id) ?? item;
        return { tracked, changed: false, export: null, error, duplicateOf: active.id };
      }
      const pack = await this.deps.readPack(source, reference);
      const newDigest = digest(pack, receiver, target);
      const sameRevision = item.last_digest === newDigest;
      const existing = item.last_export_token ? this.readExportRecord(item.last_export_token) : null;
      // Rebuild an older WhatsApp delivery on sync, keeping its original download token usable.
      const needsEmojiArchive = sameRevision && receiver === "whatsapp" && existing?.directory && whatsappArchiveVariant(pack) &&
        (existing.delivery_digest !== null
          ? existing.delivery_digest === newDigest
          : await verifyDelivery(existing.directory, { revision: newDigest }));
      if (sameRevision && !needsEmojiArchive && (item.last_publish_result || await exportIsIntact(existing))) {
        if (existing && generatePreviews) await this.restorePreviews(existing, pack);
        this.db.prepare(`
          UPDATE tracked_packs SET title = ?, sticker_count = ?, last_checked_at = ?, last_error = '' WHERE id = ?
        `).run(pack.title, pack.stickers.length, now, id);
        return { tracked: this.getTracked(id) ?? item, changed: false, export: existing, error: "" };
      }
      if (!this.getTracked(id)) return { tracked: item, changed: false, export: null, error: "Tracked pack not found." };
      const [delivery, published] = await this.deps.executeTransfer(pack, source, reference, receiver, {
        outputDir: this.exportDirectory(ownerId), target,
      });
      const record = await this.saveExport(pack, source, reference, receiver, target, delivery, published,
        { generatePreviews: false, ownerId, repair: sameRevision ? existing ?? undefined : undefined });
      // A reused token also preserves the file positions used by Telegram delivery progress.
      const sameDeliveredFiles = record.token === existing?.token;
      this.db.prepare(`
        UPDATE tracked_packs SET title = ?, last_digest = ?, last_export_token = ?, last_publish_result = ?,
          last_notified_parts = ?, sticker_count = ?, last_checked_at = ?, last_changed_at = ?, last_error = ''
        WHERE id = ?
      `).run(pack.title, newDigest, record.token, published, sameDeliveredFiles ? item.last_notified_parts : "{}",
        pack.stickers.length, now, sameRevision ? item.last_changed_at : now, id);
      const tracked = this.getTracked(id);
      if (tracked && generatePreviews) await this.restorePreviews(record, pack);
      return {
        tracked: tracked ?? item, changed: Boolean(tracked), export: tracked ? record : null, error: "",
        ...(tracked && sameRevision && record.files.length ? { repaired: true } : {}),
      };
    } catch (error) {
      const message = error instanceof TransferError ? error.message : "Sync failed.";
      this.db.prepare("UPDATE tracked_packs SET last_checked_at = ?, last_error = ? WHERE id = ?")
        .run(now, message.slice(0, 500), id);
      return { tracked: this.getTracked(id) ?? item, changed: false, export: null, error: message };
    }
  }

  async syncAll({ generatePreviews = true, ...scope }: TrackerScope & { generatePreviews?: boolean } = {}): Promise<SyncResult[]> {
    const results: SyncResult[] = [];
    for (const item of this.listTracked(scope)) {
      if (this.getTracked(item.id, scope)) results.push(await this.syncTracked(item.id, { generatePreviews }));
    }
    return results;
  }
}
