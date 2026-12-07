import { lstat, realpath, stat } from "node:fs/promises";
import { dirname, isAbsolute, relative, resolve, sep, parse } from "node:path";
import { DatabaseSync } from "node:sqlite";
import { pathToFileURL } from "node:url";
import sharp from "sharp";
import { imageInfo } from "../media.ts";
import { createPack, createSticker, MAX_ASSET_BYTES, MAX_PACK_BYTES, MAX_STICKERS, TransferError, validateText } from "../model.ts";
import type { Pack, Sticker } from "../model.ts";
import { isRecord } from "./whatsapp.ts";
import { expandHome, readAtMost } from "./whatsapp-business.ts";

const PACK_TABLE = "ZWACDABSTRACTSTICKERPACK";
const STICKER_TABLE = "ZWACDSTICKER";
const REQUIRED_COLUMNS = {
  [PACK_TABLE]: ["Z_PK", "ZSTICKERPACKID", "ZNAME", "ZPUBLISHER", "ZSTICKERCOUNT", "ZTRAYIMAGEFILEPATH", "ZTRAYFILELENGTH"],
  [STICKER_TABLE]: ["ZSTICKERPACK", "ZSORT", "ZRELATIVEIMAGEPATH", "ZACCESSIBILITYTEXT", "ZFILELENGTH"],
};

async function rejectSidecars(database: string): Promise<void> {
  for (const suffix of ["-wal", "-shm", "-journal"]) {
    try {
      await lstat(database + suffix);
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code === "ENOENT") continue;
      throw error;
    }
    throw new TransferError("Supply a standalone, checkpointed WhatsApp Sticker.sqlite snapshot.");
  }
}

function verifySnapshotSchema(db: DatabaseSync): void {
  for (const [table, expected] of Object.entries(REQUIRED_COLUMNS)) {
    const schema = db.prepare("SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ?").get(table)?.sql;
    const columns = new Set(db.prepare(`PRAGMA table_info(${table})`).all().map((row) => row.name));
    if (typeof schema !== "string" || !schema.toUpperCase().startsWith("CREATE TABLE ") ||
        expected.some((column) => !columns.has(column))) {
      throw new TransferError("Unsupported WhatsApp Sticker.sqlite schema.");
    }
  }
}

async function withSnapshot<T>(path: string, read: (db: DatabaseSync) => T): Promise<T> {
  try {
    const database = await realpath(resolve(expandHome(validateText(path, "database path", { maximum: 4096 }))));
    if (!(await stat(database)).isFile()) throw new TransferError("Select a WhatsApp Sticker.sqlite file.");
    await rejectSidecars(database);
    const uri = pathToFileURL(database);
    uri.search = "?mode=ro&immutable=1";
    const db = new DatabaseSync(uri, { readOnly: true });
    try {
      db.exec("PRAGMA trusted_schema = OFF; BEGIN");
      verifySnapshotSchema(db);
      return read(db);
    } finally {
      db.close();
    }
  } catch (error) {
    if (error instanceof TransferError) throw error;
    throw new TransferError("Could not read the selected WhatsApp desktop snapshot.");
  }
}

export async function listWhatsappDesktopPacks(database: string) {
  return withSnapshot(database, (db) => db.prepare(`
    WITH membership AS (
      SELECT ZSTICKERPACK, COUNT(*) AS sticker_rows FROM ${STICKER_TABLE} GROUP BY ZSTICKERPACK
    ), inventory AS (
      SELECT Z_PK, ZSTICKERPACKID AS pack_id, ZNAME AS title, COALESCE(ZPUBLISHER, '') AS publisher,
        ZSTICKERCOUNT AS sticker_count, COUNT(*) OVER (PARTITION BY ZSTICKERPACKID COLLATE BINARY) AS duplicates
      FROM ${PACK_TABLE}
    )
    SELECT pack_id, title, publisher, sticker_count, COALESCE(sticker_rows, 0) AS sticker_rows
    FROM inventory LEFT JOIN membership ON ZSTICKERPACK = Z_PK
    WHERE duplicates = 1 AND typeof(Z_PK) = 'integer'
      AND typeof(pack_id) = 'text' AND trim(pack_id) <> ''
      AND typeof(title) = 'text' AND trim(title) <> ''
      AND typeof(publisher) = 'text'
      AND typeof(sticker_count) = 'integer' AND sticker_count BETWEEN 1 AND ?
    ORDER BY title COLLATE NOCASE, pack_id COLLATE BINARY
  `).all(MAX_STICKERS));
}

function selectedRows(db: DatabaseSync, id: string) {
  const packQuery = db.prepare(`
    SELECT Z_PK, ZNAME, ZPUBLISHER, ZSTICKERCOUNT, ZTRAYIMAGEFILEPATH, ZTRAYFILELENGTH,
      typeof(Z_PK) AS pk_type, typeof(ZTRAYFILELENGTH) AS length_type
    FROM ${PACK_TABLE} WHERE ZSTICKERPACKID COLLATE BINARY = ? LIMIT 2
  `);
  packQuery.setReadBigInts(true);
  const packs = packQuery.all(id);
  if (packs.length !== 1) throw new TransferError("The selected WhatsApp pack ID must match exactly one pack.");
  const pack = packs[0];
  const count = pack.ZSTICKERCOUNT;
  if (pack.pk_type !== "integer" || typeof count !== "bigint" || count < 1n || count > MAX_STICKERS) {
    throw new TransferError("The selected WhatsApp pack has an invalid sticker count or record ID.");
  }
  const query = db.prepare(`
    SELECT ZSORT, ZRELATIVEIMAGEPATH, ZACCESSIBILITYTEXT, ZFILELENGTH,
      typeof(ZSORT) AS sort_type, typeof(ZFILELENGTH) AS length_type
    FROM ${STICKER_TABLE} WHERE ZSTICKERPACK = ?
    ORDER BY ZSORT LIMIT ?
  `);
  query.setReadBigInts(true);
  const entries = query.all(pack.Z_PK, Number(count) + 1);
  if (entries.length !== Number(count)) {
    throw new TransferError("The WhatsApp snapshot rows do not match the selected pack's sticker count.");
  }
  if (entries.some((row) => row.sort_type !== "integer") || new Set(entries.map((row) => row.ZSORT)).size !== Number(count)) {
    throw new TransferError("The selected WhatsApp pack has an ambiguous sticker order.");
  }
  return { pack, entries };
}

async function localAsset(root: string, name: unknown, expected: unknown, lengthType: unknown, tray = false): Promise<Buffer> {
  const kind = tray ? "tray image" : "sticker";
  if (name == null || name === "") throw new TransferError(`A WhatsApp ${kind} is missing from the selected snapshot.`);
  const unsafe = () => new TransferError(`The WhatsApp snapshot contains an unsafe ${kind} path.`);
  if (typeof name !== "string" || /[\\:\0]/.test(name) || name.split("/").some((part) => ["", ".", ".."].includes(part))) {
    throw unsafe();
  }
  const path = await realpath(resolve(root, name));
  const inside = relative(root, path);
  if (inside === ".." || inside.startsWith(".." + sep) || isAbsolute(inside)) throw unsafe();
  const data = await readAtMost(path, MAX_ASSET_BYTES + 1);
  if (!data.length || data.length > MAX_ASSET_BYTES) throw new TransferError(`A WhatsApp ${kind} is empty or exceeds 16 MiB.`);
  if (expected != null && expected !== 0 && expected !== 0n && (lengthType !== "integer" || Number(expected) !== data.length)) {
    throw new TransferError(`A WhatsApp ${kind} does not match its recorded length.`);
  }
  try {
    const image = sharp(data, { animated: true, limitInputPixels: 68_000_000, failOn: "error" });
    const info = await imageInfo(data);
    const count = info.pages;
    if (tray && (!["png", "webp", "jpeg"].includes(info.format) || count !== 1)) {
      throw new TransferError("The WhatsApp tray image must be a static PNG, WebP or JPEG.");
    }
    if (!tray && info.format !== "webp") throw new TransferError("The WhatsApp desktop snapshot requires WebP stickers.");
    if (count > 240 || info.width * info.height * count > 68_000_000) {
      throw new TransferError(`The WhatsApp ${kind} has too many image pixels.`);
    }
    await image.raw().toBuffer();
  } catch (error) {
    if (error instanceof TransferError) throw error;
    throw new TransferError(`The WhatsApp ${kind} is not a readable image.`);
  }
  return data;
}

export async function readWhatsappDesktop(reference: string): Promise<Pack> {
  try {
    const path = resolve(expandHome(reference));
    const raw = await readAtMost(path, 16_385);
    if (raw.length > 16_384) throw new TransferError("The WhatsApp desktop pack JSON file exceeds 16 KiB.");
    const configuration: unknown = JSON.parse(raw.toString("utf8"));
    if (!isRecord(configuration) || !["database", "assets", "pack_id"].every((field) => Object.hasOwn(configuration, field))) {
      throw new TransferError("The WhatsApp desktop pack JSON file needs database, assets and pack_id fields.");
    }
    const directory = dirname(path);
    const database = resolve(directory, expandHome(validateText(configuration.database, "database path", { maximum: 4096 })));
    const assets = resolve(directory, expandHome(validateText(configuration.assets, "assets path", { maximum: 4096 })));
    return await readWhatsappDesktopPack(database, assets, validateText(configuration.pack_id, "WhatsApp pack ID"));
  } catch (error) {
    if (error instanceof TransferError) throw error;
    throw new TransferError("Could not read the selected WhatsApp desktop snapshot.");
  }
}

export async function readWhatsappDesktopPack(database: string, assetsDirectory: string, packId: string): Promise<Pack> {
  try {
    const id = validateText(packId, "WhatsApp pack ID");
    const assets = await realpath(resolve(expandHome(validateText(assetsDirectory, "assets path", { maximum: 4096 }))));
    if (!(await stat(assets)).isDirectory()) throw new TransferError("Select a WhatsApp sticker assets folder.");
    const { pack, entries } = await withSnapshot(database, (db) => selectedRows(db, id));
    const cover = pack.ZTRAYIMAGEFILEPATH == null || pack.ZTRAYIMAGEFILEPATH === "" ? null :
      await localAsset(assets, pack.ZTRAYIMAGEFILEPATH, pack.ZTRAYFILELENGTH, pack.length_type, true);
    let total = cover?.length ?? 0;
    const stickers: Sticker[] = [];
    for (const entry of entries) {
      const data = await localAsset(assets, entry.ZRELATIVEIMAGEPATH, entry.ZFILELENGTH, entry.length_type);
      total += data.length;
      if (total > MAX_PACK_BYTES) throw new TransferError("The WhatsApp pack exceeds 128 MiB.");
      stickers.push(createSticker({
        name: parse(entry.ZRELATIVEIMAGEPATH as string).name,
        data, format: "webp",
        description: validateText(entry.ZACCESSIBILITYTEXT ?? "", "sticker description", { maximum: 1024, allowEmpty: true }),
      }));
    }
    return createPack({
      title: validateText(pack.ZNAME, "pack title"),
      publisher: validateText(pack.ZPUBLISHER ?? "", "pack publisher", { allowEmpty: true }),
      stickers, source: `whatsapp-desktop:${id}`, cover,
    });
  } catch (error) {
    if (error instanceof TransferError) throw error;
    throw new TransferError("Could not read the selected WhatsApp desktop snapshot.");
  }
}
