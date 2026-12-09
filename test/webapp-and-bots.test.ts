import assert from "node:assert/strict";
import { test } from "node:test";

import { spawn } from "node:child_process";
import { once } from "node:events";
import { access, mkdtemp, readFile, readdir, rm, rmdir, truncate, writeFile } from "node:fs/promises";
import { get as httpGet } from "node:http";
import { createServer } from "node:net";
import { hostname, tmpdir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";
import { DatabaseSync } from "node:sqlite";
import type { TestContext } from "node:test";
import { fileURLToPath } from "node:url";
import { runInNewContext } from "node:vm";
import { unzipSync, zipSync } from "fflate";
import sharp from "sharp";
import { encodeFrames } from "../src/media.ts";
import { createPack, createSticker } from "../src/model.ts";
import { PendingArchiveUploads } from "../src/pending-uploads.ts";
import { detectSource, envStatus, executeTransfer, readPack, RECEIVER_CATALOG } from "../src/registry.ts";
import { writeWhatsapp } from "../src/receivers.ts";
import { parseAllowedUsers, StickerFiestaBot } from "../src/telegram-bot.ts";
import type { BotClient, TelegramUpdate } from "../src/telegram-bot.ts";
import { buildDownloadName, FiestaStore } from "../src/tracker.ts";
import type { FiestaStoreDeps } from "../src/tracker.ts";
import { createWebServer } from "../src/webapp.ts";
import type { WebServerDeps } from "../src/webapp.ts";
import { deliver } from "../src/transfer.ts";

test("provider registry detects shared pack links and reports credential availability", () => {
  assert.deepEqual(detectSource(" https://t.me/addstickers/Cats "), ["telegram", "https://t.me/addstickers/Cats"]);
  assert.deepEqual(detectSource("https://wa.me/stickerpack/Cats"), ["whatsapp", "https://wa.me/stickerpack/Cats"]);
  assert.deepEqual(detectSource("https://www.whatsapp.com/stickerpack/Cats"), ["whatsapp", "https://www.whatsapp.com/stickerpack/Cats"]);
  assert.deepEqual(detectSource("https://discord.com/channels/42/99"), ["discord", "https://discord.com/channels/42/99"]);
  const discordShare = "Try this channel: <https://discord.com/channels/42/99>.";
  assert.deepEqual(detectSource(discordShare), ["discord", "https://discord.com/channels/42/99"]);
  assert.deepEqual(detectSource("Check out these stickers!\n“https://wa.me/stickerpack/Cats”"),
    ["whatsapp", "https://wa.me/stickerpack/Cats"]);
  assert.deepEqual(detectSource("Check out these stickers!\nWA.ME/stickerpack/Cats."),
    ["whatsapp", "WA.ME/stickerpack/Cats"]);
  assert.deepEqual(detectSource("Sticker set: https://t.me/addstickers/Cats."),
    ["telegram", "https://t.me/addstickers/Cats"]);
  assert.throws(() => detectSource("https://t.me/addstickers/Cats and https://wa.me/stickerpack/Cats"),
    /one pack link/i);
  assert.deepEqual(detectSource("https://example.test/?ref=https://wa.me/stickerpack/Cats"),
    ["telegram", "https://example.test/?ref=https://wa.me/stickerpack/Cats"]);
  assert.equal(typeof envStatus().TELEGRAM_BOT_TOKEN, "boolean");
});

test("Telegram allowlist parses comma-separated IDs", () => {
  assert.deepEqual(parseAllowedUsers(" 123,,456 "), new Set([123, 456]));
  assert.throws(() => parseAllowedUsers("alice"), /numeric Telegram user IDs/);
});

async function temporaryDirectory(t: TestContext): Promise<string> {
  const dir = await mkdtemp(join(tmpdir(), "sticker-fiesta-test-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  return dir;
}

async function makeStore(t: TestContext, deps: FiestaStoreDeps = {}): Promise<FiestaStore> {
  const dir = await mkdtemp(join(tmpdir(), "sticker-fiesta-test-"));
  const store = new FiestaStore(dir, deps);
  t.after(async () => {
    store.close();
    await rm(dir, { recursive: true, force: true });
  });
  return store;
}

function makePng(index = 0): Promise<Buffer> {
  return sharp({ create: {
    width: 128, height: 128, channels: 4, background: { r: 30 + index * 5, g: 140, b: 100, alpha: 1 },
  } }).png().toBuffer();
}

async function makePack(title: string, count: number, animated?: Buffer) {
  const stickers = await Promise.all(Array.from({ length: count }, async (_, index) => createSticker({
    name: `Sticker ${index + 1}`, data: animated ?? await makePng(index), format: animated ? "apng" : "png", emojis: ["🎉"],
  })));
  return createPack({ title, publisher: "Telegram", stickers, source: "https://t.me/addstickers/DemoPack" });
}

class FakeBotClient implements BotClient {
  updates: TelegramUpdate[] = [];
  offsets: number[] = [];
  messages: { chatId: number | string; text: string; replyTo?: number }[] = [];
  documents: { chatId: number | string; filename: string; data: Buffer; caption?: string; replyTo?: number }[] = [];
  failNextDocument?: string;

  getUpdates(offset = 0) {
    this.offsets.push(offset);
    return this.updates.splice(0);
  }

  sendMessage(chatId: number | string, text: string, replyTo?: number) {
    this.messages.push({ chatId, text, replyTo });
  }

  sendDocument(chatId: number | string, filename: string, data: Buffer, caption?: string, replyTo?: number) {
    if (filename === this.failNextDocument) {
      this.failNextDocument = undefined;
      throw new Error("Telegram is temporarily unavailable");
    }
    this.documents.push({ chatId, filename, data, caption, replyTo });
  }
}

function update(message: NonNullable<TelegramUpdate["message"]>, updateId = 1): TelegramUpdate {
  return { update_id: updateId, message: { message_id: 10, chat: { id: 555 }, from: { id: 999 }, ...message } };
}

test("a forwarded Telegram sticker is tracked and receives an escaped app link", async (t) => {
  const previous = process.env.API_URL;
  process.env.API_URL = "https://example.com/test&links";
  t.after(() => {
    if (previous === undefined) delete process.env.API_URL;
    else process.env.API_URL = previous;
  });
  const store = await makeStore(t);
  const client = new FakeBotClient();
  const bot = new StickerFiestaBot(store, client);
  await bot.handleUpdate(update({ sticker: { set_name: "CatsPack" } }));
  assert.deepEqual(store.listTracked({ chatId: "555" }).map((item) => item.reference), ["CatsPack"]);
  assert.match(client.messages[0].text, /href="https:\/\/example.com\/test&amp;links\/open\/pack\/CatsPack"/);
  assert.equal(client.messages[0].replyTo, 10);
  assert.equal(client.documents.length, 0);
});

test("a WhatsApp share message with 31 stickers sends a single restorable ZIP", async (t) => {
  const pack = await makePack("Big Set", 31);
  const loadPack = t.mock.fn(() => pack);
  const store = await makeStore(t, { readPack: loadPack });
  const client = new FakeBotClient();
  const bot = new StickerFiestaBot(store, client);
  await bot.handleUpdate(update({ text: "Pick one: https://wa.me/stickerpack/BigSet or https://t.me/addstickers/SmallSet" }));
  assert.match(client.messages.at(-1)?.text ?? "", /one pack link at a time/i);
  assert.equal(loadPack.mock.callCount(), 0);
  await bot.handleUpdate(update({ text: "Check out this sticker pack!\nhttps://wa.me/stickerpack/BigSet." }));
  assert.deepEqual(loadPack.mock.calls.map((call) => call.arguments),
    [["whatsapp", "https://wa.me/stickerpack/BigSet", { title: "" }]]);
  assert.equal(client.documents.length, 1);
  const [bundle] = client.documents;
  assert.match(bundle.filename, /-whatsapp-all\.zip$/);
  assert.equal(bundle.replyTo, 10);
  assert.match(bundle.caption ?? "", /31 stickers.*2 parts/);
  assert.match(bundle.caption ?? "", /Open the ZIP in Sticker Fiesta.*whole collection/i);
  const numberedParts = Object.entries(unzipSync(bundle.data));
  assert.deepEqual(numberedParts.map(([name, data]) =>
    [name, Object.keys(unzipSync(data)).filter((entry) => entry.endsWith(".webp")).length]), [
    ["Big-Set-part-01.wastickers", 28], ["Big-Set-part-02.wastickers", 3],
  ]);
  const partArtwork = numberedParts.flatMap(([, data]) =>
    Object.entries(unzipSync(data)).filter(([name]) => name.endsWith(".webp"))
      .sort(([nameA], [nameB]) => nameA.localeCompare(nameB))
      .map(([, image]) => Buffer.from(image).toString("base64")));
  const archive = join(await temporaryDirectory(t), bundle.filename);
  await writeFile(archive, bundle.data);
  const restored = await readPack("files", archive);
  assert.equal(restored.title, pack.title);
  assert.deepEqual(restored.stickers.map(({ data }) => data.toString("base64")), partArtwork);

  await bot.handleUpdate(update({ text: "/export mobile https://wa.me/stickerpack/BigSet" }));
  assert.equal(client.documents.length, 2);
  const grouped = client.documents[1];
  assert.match(grouped.filename, /\.stickerfiesta$/);
  const collection = JSON.parse(grouped.data.toString()) as { stickers: { data: string }[] };
  assert.equal(collection.stickers.length, 31);
  assert.deepEqual(collection.stickers.map(({ data }) => data), partArtwork);
});

test("Telegram retries a failed tracked ZIP and sends the next revision as one collection", async (t) => {
  let pack = await makePack("Tracked Collection", 31);
  const store = await makeStore(t, { readPack: () => pack });
  const item = store.addTracked("telegram", "TrackedCollection", "whatsapp", { chatId: "555" });
  const client = new FakeBotClient();
  client.failNextDocument = "Tracked-Collection-whatsapp-all.zip";
  await new StickerFiestaBot(store, client).handleUpdate(update({ text: "/sync" }));
  assert.equal(client.documents.length, 0);
  assert.match(client.messages.at(-1)?.text ?? "", /0 updated, 1 failed/);
  const pending = store.getTracked(item.id)!;
  assert.ok(pending.last_export_token);
  assert.equal(pending.last_notified_digest, "");
  const restarted = new FiestaStore(store.root, { readPack: () => pack });
  try {
    const bot = new StickerFiestaBot(restarted, client);
    await bot.checkAllAndNotify();
    assert.deepEqual(client.documents.map(({ filename }) => filename), ["Tracked-Collection-whatsapp-all.zip"]);
    assert.equal(restarted.getTracked(item.id)?.last_export_token, pending.last_export_token);
    await bot.checkAllAndNotify();
    assert.equal(client.documents.length, 1);
    pack = await makePack("Tracked Collection", 32);
    await bot.checkAllAndNotify();
    assert.equal(client.documents.length, 2);
    assert.match(client.documents[1].caption ?? "", /32 stickers.*2 parts/);
  } finally {
    restarted.close();
  }
});

test("Telegram commands export to every downloadable provider", async (t) => {
  const staticPack = await makePack("Universal Pack", 8);
  let current = staticPack;
  const store = await makeStore(t, { readPack: () => current });
  const client = new FakeBotClient();
  const bot = new StickerFiestaBot(store, client);
  for (const { id, category } of [...RECEIVER_CATALOG, { id: "mobile", category: "download" }]) {
    if (category === "publish") continue;
    await t.test(id, async () => {
      if (id === "line-animated") {
        const durations = [200, 200, 200, 200, 200];
        const frames = durations.map((_, index) => ({ width: 1, height: 1, rgba: Buffer.from([index * 50, 0, 255, 255]) }));
        current = await makePack("Animated Pack", 8, await encodeFrames(frames, durations, "PNG", [32, 32]));
      } else {
        current = staticPack;
      }
      client.documents.length = 0;
      client.messages.length = 0;
      await bot.handleUpdate(update({ text: `/export ${id} https://t.me/addstickers/UniversalPack` }));
      assert.ok(client.documents.length, client.messages.at(-1)?.text);
      const suffix = id === "whatsapp" ? /\.wastickers$/ : id === "mobile" ? /\.stickerfiesta$/ : /\.zip$/;
      assert.match(client.documents[0].filename, suffix);
    });
  }
});

test("Telegram completes a checkpointed collection without sending the ZIP again", async (t) => {
  const pack = await makePack("Sent Collection", 31);
  const store = await makeStore(t, { readPack: () => pack });
  const item = store.addTracked("telegram", "SentCollection", "whatsapp", { chatId: "555" });
  const initial = await store.syncTracked(item.id, { generatePreviews: false });
  assert.ok(initial.export);
  assert.equal(store.recordTrackedPartStatus(item.id, initial.export.token, "bundle", "sent"), true);
  const client = new FakeBotClient();

  await new StickerFiestaBot(store, client).checkAllAndNotify();

  assert.deepEqual(client.documents, []);
  assert.equal(store.getTracked(item.id)?.last_notified_digest, initial.export.digest);
});

test("an export command replying to a sticker publishes to an API target", async (t) => {
  const pack = await makePack("Reply Pack", 3);
  const executeTransfer = t.mock.fn<NonNullable<FiestaStoreDeps["executeTransfer"]>>(() =>
    [null, "https://discord.com/guilds/123"]);
  const store = await makeStore(t, { readPack: () => pack, executeTransfer });
  const client = new FakeBotClient();
  await new StickerFiestaBot(store, client).handleUpdate(update({
    text: "/export discord 123456789", reply_to_message: { sticker: { set_name: "ReplyPack" } },
  }));
  assert.equal(executeTransfer.mock.callCount(), 1);
  const [, source, reference, receiver, options] = executeTransfer.mock.calls[0].arguments;
  assert.deepEqual([source, reference, receiver, options.target], ["telegram", "ReplyPack", "discord", "123456789"]);
  assert.match(client.messages.at(-1)?.text ?? "", /https:\/\/discord\.com\/guilds\/123/);
});

test("Telegram supports tracking, manual sync, automatic delivery, listing and untracking", async (t) => {
  let pack = await makePack("Sync Pack", 3);
  const store = await makeStore(t, { readPack: () => pack });
  const client = new FakeBotClient();
  const bot = new StickerFiestaBot(store, client);
  await bot.handleUpdate(update({ text: "/track https://t.me/addstickers/SyncPack" }));
  assert.equal(client.documents.length, 1);
  client.documents.length = 0;
  await bot.handleUpdate(update({ text: "/sync" }));
  assert.equal(client.messages.at(-1)?.text, "Checked 1 tracked pack: 0 updated.");
  await bot.checkAllAndNotify();
  assert.equal(client.documents.length, 0);
  pack = await makePack("Sync Pack", 4);
  await bot.checkAllAndNotify();
  assert.equal(client.documents.length, 1);
  assert.match(client.documents[0].caption ?? "", /\[Auto-update #1\]/);
  await bot.handleUpdate(update({ text: "/list" }));
  assert.match(client.messages.at(-1)?.text ?? "", /Sync Pack/);
  await bot.handleUpdate(update({ text: "/untrack 1" }));
  assert.deepEqual(store.listTracked({ chatId: "555" }), []);
});

test("Telegram retries only the failed part of a tracked export after restart", async (t) => {
  const pack = await makePack("Retry Pack", 31);
  const store = await makeStore(t, { readPack: () => pack });
  const item = store.addTracked("telegram", "RetryPack", "whatsapp", { chatId: "555" });
  const initial = await store.syncTracked(item.id, { generatePreviews: false });
  assert.ok(initial.export);
  assert.equal(store.recordTrackedPartStatus(item.id, initial.export.token, 0, "sent"), true);
  const client = new FakeBotClient();
  client.failNextDocument = "Retry-Pack-part-02.wastickers";
  await new StickerFiestaBot(store, client).handleUpdate(update({ text: "/sync" }));
  assert.equal(client.documents.length, 0);
  assert.match(client.messages.at(-1)?.text ?? "", /0 updated, 1 failed/);
  const pending = store.getTracked(item.id)!;
  assert.ok(pending.last_export_token);
  assert.equal(pending.last_notified_digest, "");

  const restarted = new FiestaStore(store.root, { readPack: () => pack });
  try {
    const bot = new StickerFiestaBot(restarted, client);
    await bot.handleUpdate(update({ text: "/sync" }));
    assert.deepEqual(client.documents.map((file) => file.filename), [
      "Retry-Pack-part-02.wastickers",
    ]);
    assert.match(client.documents[0].caption ?? "", /Part 2\/2/);
    const delivered = restarted.getTracked(item.id)!;
    assert.equal(delivered.last_export_token, pending.last_export_token);
    assert.equal(delivered.last_notified_digest, pending.last_digest);

    await bot.handleUpdate(update({ text: "/sync" }));
    assert.equal(client.documents.length, 1);
    assert.match(client.messages.at(-1)?.text ?? "", /0 updated/);
  } finally {
    restarted.close();
  }
});

test("Telegram sends a combined ZIP for a new revision after a partial delivery", async (t) => {
  let pack = await makePack("Revision Pack", 31);
  const store = await makeStore(t, { readPack: () => pack });
  const item = store.addTracked("telegram", "RevisionPack", "whatsapp", { chatId: "555" });
  const initial = await store.syncTracked(item.id, { generatePreviews: false });
  assert.ok(initial.export);
  assert.equal(store.recordTrackedPartStatus(item.id, initial.export.token, 0, "sent"), true);
  const client = new FakeBotClient();
  client.failNextDocument = "Revision-Pack-part-02.wastickers";
  const bot = new StickerFiestaBot(store, client);
  await bot.handleUpdate(update({ text: "/sync" }));
  assert.equal(client.documents.length, 0);
  const previousToken = store.getTracked(item.id)?.last_export_token;
  assert.ok(previousToken);

  pack = await makePack("Revision Pack", 32);
  await bot.checkAllAndNotify();
  const delivered = store.getTracked(item.id)!;
  assert.ok(delivered.last_export_token);
  assert.notEqual(delivered.last_export_token, previousToken);
  assert.equal(delivered.last_notified_digest, delivered.last_digest);
  assert.deepEqual(client.documents.map((file) => file.filename), ["Revision-Pack-whatsapp-all.zip"]);
  assert.match(client.documents[0].caption ?? "", /32 stickers.*2 parts/);
});

test("Telegram only retries the remaining part after the same tracked revision is rebuilt", async (t) => {
  const pack = await makePack("Repair Pack", 31);
  const store = await makeStore(t, { readPack: () => pack });
  const item = store.addTracked("telegram", "RepairPack", "whatsapp", { chatId: "555" });
  const initial = await store.syncTracked(item.id, { generatePreviews: false });
  assert.ok(initial.export);
  assert.equal(store.recordTrackedPartStatus(item.id, initial.export.token, 0, "sent"), true);
  const client = new FakeBotClient();
  client.failNextDocument = "Repair-Pack-part-02.wastickers";
  const bot = new StickerFiestaBot(store, client);
  await bot.handleUpdate(update({ text: "/sync" }));
  assert.equal(client.documents.length, 0);
  const previous = store.getExport(store.getTracked(item.id)!.last_export_token!)!;
  await writeFile(previous.files[1].path, Buffer.alloc(1));

  await bot.handleUpdate(update({ text: "/sync" }));
  const current = store.getTracked(item.id)!;
  assert.equal(current.last_export_token, previous.token);
  assert.equal(current.last_notified_digest, previous.digest);
  assert.deepEqual(client.documents.map(({ filename }) => filename), [
    "Repair-Pack-part-02.wastickers",
  ]);
  assert.match(client.documents[0].caption ?? "", /\[Restored #1\]/);
  assert.match(client.messages.at(-1)?.text ?? "", /0 updated, 1 repaired/);
});

test("Telegram warns once about an oversized tracked part and retries only failed uploads", async (t) => {
  const pack = await makePack("Oversized Pack", 61);
  const directory = await temporaryDirectory(t);
  const oversized = join(directory, "pack-01.wastickers");
  await writeFile(oversized, "");
  await truncate(oversized, 51 * 1024 * 1024);
  await writeFile(join(directory, "pack-02.wastickers"), "part two");
  await writeFile(join(directory, "pack-03.wastickers"), "part three");
  const store = await makeStore(t, {
    readPack: () => pack,
    executeTransfer: () => [{ directory, changed: true }, null],
  });
  const item = store.addTracked("telegram", "OversizedPack", "whatsapp", { chatId: "555" });
  const client = new FakeBotClient();
  client.failNextDocument = "Oversized-Pack-part-03.wastickers";
  const bot = new StickerFiestaBot(store, client);

  await bot.handleUpdate(update({ text: "/sync" }));
  assert.deepEqual(client.documents.map((file) => file.filename), ["Oversized-Pack-part-02.wastickers"]);
  assert.match(client.messages.at(-1)?.text ?? "", /0 updated, 1 failed/);
  await bot.handleUpdate(update({ text: "/sync" }));
  await bot.checkAllAndNotify();

  assert.deepEqual(client.documents.map((file) => file.filename), [
    "Oversized-Pack-part-02.wastickers", "Oversized-Pack-part-03.wastickers",
  ]);
  assert.equal(client.messages.filter(({ text }) => text.includes("50 MB bot upload limit")).length, 1);
  assert.equal(store.getTracked(item.id)?.last_notified_digest, "");
});

test("older tracker databases migrate without discarding pending Telegram deliveries", async (t) => {
  const root = await temporaryDirectory(t);
  const fixture = await makePack("Legacy Pack", 1);
  const pack = createPack({ ...fixture, stickers: fixture.stickers.map((sticker) => ({ ...sticker, emojis: [] })) });
  const deps = { readPack: () => pack };
  const original = new FiestaStore(root, deps);
  const item = original.addTracked("telegram", "LegacyPack", "whatsapp", { chatId: "555" });
  const initial = await original.syncTracked(item.id, { generatePreviews: false });
  original.close();
  const db = new DatabaseSync(original.dbPath);
  const columns = new Set(db.prepare("PRAGMA table_info(tracked_packs)").all().map(({ name }) => name));
  for (const name of ["last_notified_digest", "last_notified_parts"]) {
    if (columns.has(name)) db.exec(`ALTER TABLE tracked_packs DROP COLUMN ${name}`);
  }
  db.exec("ALTER TABLE exports DROP COLUMN delivery_digest");
  db.close();

  const migrated = new FiestaStore(root, deps);
  try {
    const saved = migrated.getExport(initial.export!.token)!;
    assert.equal(saved.delivery_digest, null);
    assert.ok(await migrated.getExportFile(saved.token, saved.files[0].name));
    const client = new FakeBotClient();
    const bot = new StickerFiestaBot(migrated, client);
    await bot.checkAllAndNotify();
    assert.equal(client.documents.length, 1);
    assert.equal(migrated.getTracked(item.id)?.last_export_token, initial.export?.token);
    await bot.checkAllAndNotify();
    assert.equal(client.documents.length, 1);
  } finally {
    migrated.close();
  }
});

test("adding part progress preserves pending and completed tracked notifications", async (t) => {
  const root = await temporaryDirectory(t);
  const pack = await makePack("Legacy Multipart", 31);
  const deps = { readPack: () => pack };
  const original = new FiestaStore(root, deps);
  const pending = original.addTracked("telegram", "LegacyMultipart", "whatsapp", { chatId: "555" });
  const complete = original.addTracked("telegram", "LegacyMultipart", "whatsapp", { chatId: "556" });
  const pendingSync = await original.syncTracked(pending.id, { generatePreviews: false });
  const completeSync = await original.syncTracked(complete.id, { generatePreviews: false });
  assert.ok(pendingSync.export);
  assert.ok(completeSync.export);
  original.markTrackedNotified(complete.id, completeSync.export.token);
  original.close();

  const db = new DatabaseSync(original.dbPath);
  if (db.prepare("PRAGMA table_info(tracked_packs)").all().some(({ name }) => name === "last_notified_parts")) {
    db.exec("ALTER TABLE tracked_packs DROP COLUMN last_notified_parts");
  }
  db.close();

  const migrated = new FiestaStore(root, deps);
  try {
    const client = new FakeBotClient();
    client.failNextDocument = "Legacy-Multipart-whatsapp-all.zip";
    const bot = new StickerFiestaBot(migrated, client);
    await bot.handleUpdate(update({ text: "/sync" }));
    await bot.checkAllAndNotify();
    assert.deepEqual(client.documents.map(({ chatId, filename }) => [chatId, filename]), [
      [555, "Legacy-Multipart-whatsapp-all.zip"],
    ]);
    const delivered = migrated.getTracked(pending.id)!;
    assert.equal(delivered.last_export_token, pendingSync.export.token);
    assert.equal(delivered.last_notified_digest, delivered.last_digest);
    assert.equal(migrated.getTracked(complete.id)?.last_notified_digest, completeSync.export.digest);
  } finally {
    migrated.close();
  }
});

test("tracked sync repairs every missing, truncated or modified export part", async (t) => {
  const pack = await makePack("修復セット", 31);
  const store = await makeStore(t, { readPack: () => pack });
  const item = store.addTracked("telegram", "MultipartPack");
  let result = await store.syncTracked(item.id, { generatePreviews: false });
  assert.equal(result.export?.files.length, 2);
  const originalToken = result.export!.token;
  const originalUpdatedAt = 1_700_000_000;
  const legacyNames = ["sticker-pack-part-01.wastickers", "sticker-pack-part-02.wastickers"];
  const database = new DatabaseSync(store.dbPath);
  try {
    database.prepare("UPDATE tracked_packs SET last_changed_at = ? WHERE id = ?").run(originalUpdatedAt, item.id);
    database.prepare("UPDATE exports SET files_json = ? WHERE token = ?")
      .run(JSON.stringify(result.export!.files.map(({ name, size }, i) => ({
        name, size, download_name: legacyNames[i],
      }))), originalToken);
  } finally {
    database.close();
  }
  const original = await Promise.all(result.export!.files.map((file) => readFile(file.path)));
  const corrupt = Buffer.from(original[1]);
  corrupt[0] ^= 1;
  for (const damage of [undefined, Buffer.alloc(1), corrupt, "manifest"]) {
    const previous = result.export!;
    if (damage === "manifest") await rm(join(previous.directory!, "transfer.json"));
    else if (damage === undefined) await rm(previous.files[1].path);
    else await writeFile(previous.files[1].path, damage);
    result = await store.syncTracked(item.id, { generatePreviews: false });
    assert.equal(result.changed, true);
    assert.equal(result.repaired, true);
    assert.equal(result.tracked.last_changed_at, originalUpdatedAt);
    assert.equal(result.export?.token, originalToken);
    assert.equal(result.export?.files.length, 2);
    assert.deepEqual(result.export?.files.map(({ download_name }) => download_name), legacyNames);
    assert.deepEqual(store.getExport(originalToken)?.files.map(({ download_name }) => download_name), legacyNames);
    const repaired = await Promise.all(result.export!.files.map((file) => readFile(file.path)));
    assert.deepEqual(repaired.map((bytes) => unzipSync(bytes)), original.map((bytes) => unzipSync(bytes)));
  }
});

test("repairing a tracked revision with a different file layout creates a new export", async (t) => {
  const pack = await makePack("Layout change", 1);
  const originalDirectory = await temporaryDirectory(t);
  const replacementDirectory = await temporaryDirectory(t);
  let directory = originalDirectory;
  await writeFile(join(originalDirectory, "pack.zip"), "previous layout");
  await writeFile(join(replacementDirectory, "assets.zip"), "different layout");
  const store = await makeStore(t, { readPack: () => pack, executeTransfer: () => [{ directory, changed: true }, null] });
  const item = store.addTracked("telegram", "LayoutChange", "files");
  const first = await store.syncTracked(item.id, { generatePreviews: false });
  assert.ok(first.export);
  await rm(first.export.files[0].path);
  directory = replacementDirectory;

  const second = await store.syncTracked(item.id, { generatePreviews: false });
  assert.equal(second.repaired, true);
  assert.notEqual(second.export?.token, first.export.token);
  assert.equal(store.getExport(first.export.token)?.missing_file_count, 1);
  assert.equal(second.export?.files[0].name, "assets.zip");
});

test("Telegram rejects unauthorized users and persists the update offset across restarts", async (t) => {
  const store = await makeStore(t);
  const client = new FakeBotClient();
  client.updates.push(update({ from: { id: 222 }, text: "/help" }, 41));
  const allowedUsers = new Set([111]);
  assert.equal(await new StickerFiestaBot(store, client, { allowedUsers }).pollOnce({ timeout: 1 }), 1);
  assert.equal(store.getState("telegram_update_offset"), "42");
  assert.match(client.messages.at(-1)?.text ?? "", /restricted/);
  const restarted = new FiestaStore(store.root);
  try {
    await new StickerFiestaBot(restarted, client, { allowedUsers }).pollOnce({ timeout: 1 });
    assert.deepEqual(client.offsets, [0, 42]);
  } finally {
    restarted.close();
  }
});

async function startWeb(t: TestContext, deps: FiestaStoreDeps = {}, options: WebServerDeps = {}, bind = "127.0.0.1") {
  const dir = await mkdtemp(join(tmpdir(), "sticker-fiesta-web-test-"));
  const store = new FiestaStore(dir, deps);
  const server = createWebServer(store, options);
  t.after(async () => {
    await new Promise<void>((resolve) => server.close(() => resolve()));
    store.close();
    await rm(dir, { recursive: true, force: true });
  });
  server.listen(0, bind);
  await once(server, "listening");
  const address = server.address();
  assert.ok(address && typeof address !== "string");
  const origin = `http://127.0.0.1:${address.port}`;
  const request = (path: string, options?: RequestInit) => fetch(origin + path, options);
  const post = (path: string, body?: object, headers: Record<string, string> = {}) => request(path, {
    method: "POST", headers: { "Content-Type": "application/json", ...headers },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  return { request, post, origin, store };
}

test("Telegram delivers bot-owned revisions synchronized by either web endpoint", async (t) => {
  let pack = await makePack("Shared Pack", 1);
  const { store, post, request } = await startWeb(t, { readPack: () => pack });
  const client = new FakeBotClient();
  const bot = new StickerFiestaBot(store, client);
  await bot.handleUpdate(update({ text: "/track SharedPack" }));
  const [item] = store.listTracked();
  const session = store.approveAuthChallenge(store.createAuthChallenge().nonce, { id: Number(item.chat_id) });
  assert.ok(session);
  const headers = { Authorization: `Bearer ${session.session_token}` };
  const token = item.last_export_token!;
  assert.equal(store.getExport(token)?.preview_count, 0);
  const syncPath = `/api/tracked/${item.id}/sync`;
  const previewOnly = async () => {
    const response = await post(syncPath, undefined, headers);
    assert.equal(response.status, 200);
    const result = await response.json() as { changed: boolean; repaired?: true; export: { token: string; previews: string[] } };
    assert.equal(result.changed, false);
    assert.equal(result.repaired, undefined);
    assert.equal(result.export.token, token);
    assert.deepEqual(result.export.previews, [`/api/exports/${token}/preview/0.png`]);
    assert.equal((await request(result.export.previews[0])).headers.get("content-type"), "image/png");
  };
  await previewOnly();
  await truncate(store.getPreview(token, 0)!, 0);
  assert.equal((await request(`/api/exports/${token}/preview/0.png`)).status, 404);
  await previewOnly();
  await bot.checkAllAndNotify();
  assert.equal(client.documents.length, 1);
  for (const path of [`/api/tracked/${item.id}/sync`, "/api/tracked/sync-all"]) {
    pack = await makePack("Shared Pack", pack.stickers.length + 1);
    assert.equal((await post(path, undefined, headers)).status, 200);
    const before: number = client.documents.length;
    const [result] = await bot.checkAllAndNotify();
    assert.equal(result.changed, false);
    assert.equal(client.documents.length, before + 1);
    assert.match(client.documents.at(-1)?.caption ?? "", /Auto-update/);
    await bot.checkAllAndNotify();
    assert.equal(client.documents.length, before + 1);
  }
});

test("Telegram delivers a pending tracked revision only once across store connections", async (t) => {
  const pack = await makePack("Shared Delivery", 1);
  const deps = { readPack: () => pack };
  const store = await makeStore(t, deps);
  const otherStore = new FiestaStore(store.root, deps);
  const tracked = store.addTracked("telegram", "Fixture", "whatsapp", { chatId: "555" });
  const initial = await store.syncTracked(tracked.id);
  assert.ok(initial.export);
  const started = Promise.withResolvers<void>();
  const release = Promise.withResolvers<void>();
  const firstClient = new class extends FakeBotClient {
    override async sendDocument(...args: Parameters<FakeBotClient["sendDocument"]>) {
      super.sendDocument(...args);
      started.resolve();
      await release.promise;
    }
  }();
  const secondClient = new FakeBotClient();
  const firstBot = new StickerFiestaBot(store, firstClient);
  const secondBot = new StickerFiestaBot(otherStore, secondClient);
  const sending = firstBot.checkAllAndNotify();
  try {
    await started.promise;
    const [overlap] = await secondBot.checkAllAndNotify();
    assert.equal(secondClient.documents.length, 0);
    assert.equal(overlap.busy, true);
    assert.equal(otherStore.getTracked(tracked.id)?.last_notified_digest, "");
    await secondBot.handleUpdate(update({ text: "/sync" }));
    assert.match(secondClient.messages.at(-1)?.text ?? "", /^1 pack already syncing\.$/);
    await secondBot.handleUpdate(update({ text: "/track Fixture" }));
    assert.match(secondClient.messages.at(-1)?.text ?? "", /already tracked and syncing/);
    assert.ok(secondClient.messages.every(({ text }) => !text.includes("failed")));
    release.resolve();
    await sending;
    await secondBot.checkAllAndNotify();
    assert.equal(firstClient.documents.length, 1);
    assert.equal(secondClient.documents.length, 0);
    assert.equal(otherStore.getTracked(tracked.id)?.last_notified_digest, initial.tracked.last_digest);
  } finally {
    release.resolve();
    await sending;
    otherStore.close();
  }
});

test("web app renders the index and catalog without exposing token values", async (t) => {
  const { request } = await startWeb(t);
  const result = await request("/");
  assert.equal(result.status, 200);
  assert.match(result.headers.get("content-type") ?? "", /text\/html/);
  const html = await result.text();
  assert.match(html, /<body data-requires-sign-in="false">/);
  assert.match(html, /<div class="card auth-bar hidden" id="auth-bar">/);
  assert.match(html, /<a href="\/account" class="header-link">Account<\/a>/);
  assert.match(await (await request("/account")).text(), /<div class="card auth-bar" id="auth-bar">/);
  assert.match(html, /<section class="card" id="transfer-section">/);
  assert.match(html, /id="track-btn"[^>]*>Track pack<\/button>/);
  assert.match(html, /id="tracking-schedule"[^>]*>Use Sync now or Sync all to check for updates to packs tracked on the web\./);
  assert.ok(!html.includes("<summary>Server configuration</summary>"));
  for (const text of ["Sticker Fiesta", ".wastickers", "Sync all", "prefers-color-scheme", 'id="upload-file"']) {
    assert.ok(html.includes(text), text);
  }
  assert.match(html, /accept="\.stickerfiesta,\.wastickers,\.was,\.lottie,\.apng,\.tgs,\.webm,\.zip,image\/\*"/);
  assert.match(html, /<details class="transfer-options">\s*<summary id="upload-format-summary">Archive format options<\/summary>/);
  const oldToken = process.env.TELEGRAM_BOT_TOKEN;
  process.env.TELEGRAM_BOT_TOKEN = "123:secret-value-never-exposed";
  try {
    const response = await request("/api/providers");
    assert.equal(response.status, 200);
    const data = await response.text();
    assert.ok(!data.includes("secret-value-never-exposed"));
    const payload = JSON.parse(data);
    assert.equal(payload.env.TELEGRAM_BOT_TOKEN, true);
    const ids = new Set(payload.receivers.map((receiver: { id: string }) => receiver.id));
    for (const id of ["whatsapp", "signal", "imessage", "line", "discord", "matrix", "slack", "viber"]) assert.ok(ids.has(id));
    for (const receiver of payload.receivers) {
      if (receiver.category !== "publish") assert.ok(receiver.handoff, receiver.id);
    }
  } finally {
    if (oldToken === undefined) delete process.env.TELEGRAM_BOT_TOKEN;
    else process.env.TELEGRAM_BOT_TOKEN = oldToken;
  }
});

test("the localhost preview serves the bundled sample pack without a provider account", async (t) => {
  const { request } = await startWeb(t);
  const url = "/demo/Fiesta-Tickets.stickerfiesta";
  const home = await (await request("/")).text();
  assert.match(home, /id="try-sample-pack"[^>]+href="\/demo\/Fiesta-Tickets\.stickerfiesta"/);
  assert.doesNotMatch(await (await request("/account")).text(), /id="try-sample-pack"/);
  const download = await request(url);
  assert.equal(download.status, 200);
  assert.equal(download.headers.get("content-type"), "application/vnd.stickerfiesta.pack+json");
  assert.equal(download.headers.get("content-disposition"), 'attachment; filename="Fiesta-Tickets.stickerfiesta"');
  const expected = await readFile(new URL("../assets/release-demo/Fiesta-Tickets.stickerfiesta", import.meta.url));
  assert.deepEqual(Buffer.from(await download.arrayBuffer()), expected);
  const head = await request(url, { method: "HEAD" });
  assert.equal(head.status, 200);
  assert.equal(head.headers.get("content-length"), String(expected.length));
  assert.equal(await head.text(), "");
  const headers = { "X-Forwarded-Proto": "https" };
  assert.equal((await request(url, { headers })).status, 404);
  assert.doesNotMatch(await (await request("/", { headers })).text(), /id="try-sample-pack"/);
});

test("the web app serves its privacy policy without sign-in or a bot", async (t) => {
  const { request } = await startWeb(t, {}, { requireAuth: true });
  const policyFile = new URL("../assets/privacy/PrivacyPolicy.html", import.meta.url);
  const responses = await Promise.all([
    request("/privacy"),
    request("/privacy", { method: "HEAD" }),
    request("/"),
    request("/account"),
  ]);
  const [policy, head, home, account] = responses;
  assert.equal(policy.status, 200);
  assert.match(policy.headers.get("content-type") ?? "", /^text\/html; charset=utf-8$/);
  const html = await policy.text();
  assert.equal(html, await readFile(policyFile, "utf8"));
  assert.match(html, /<h1>Sticker Fiesta Privacy Policy<\/h1>/);
  assert.match(html, /Settings.*Telegram account.*Delete account/);
  assert.equal(head.status, 200);
  assert.equal(head.headers.get("content-length"), policy.headers.get("content-length"));
  assert.equal(await head.text(), "");
  for (const page of [home, account]) {
    assert.match(await page.text(), /href="\/privacy"[^>]*>Privacy policy<\/a>/);
  }
});

test("the web app serves public support and only shows a configured support email", async (t) => {
  const saved = process.env.STICKER_FIESTA_SUPPORT_EMAIL;
  t.after(() => {
    if (saved === undefined) delete process.env.STICKER_FIESTA_SUPPORT_EMAIL;
    else process.env.STICKER_FIESTA_SUPPORT_EMAIL = saved;
  });
  const { request } = await startWeb(t, {}, { requireAuth: true });
  delete process.env.STICKER_FIESTA_SUPPORT_EMAIL;
  const publicPage = await request("/support");
  assert.equal(publicPage.status, 200);
  assert.equal(publicPage.headers.get("content-type"), "text/html; charset=utf-8");
  const html = await publicPage.text();
  assert.match(html, /<h1>Sticker Fiesta support<\/h1>/);
  assert.match(html, /href="\/account"/);
  assert.match(html, /href="\/privacy"/);
  assert.doesNotMatch(html, /mailto:/);
  assert.match(await (await request("/")).text(), /href="\/support"/);
  assert.match(await (await request("/account")).text(), /href="\/support"/);

  process.env.STICKER_FIESTA_SUPPORT_EMAIL = 'help@example.test\"><script>alert(1)</script>';
  assert.doesNotMatch(await (await request("/support")).text(), /mailto:|alert\(1\)/);

  process.env.STICKER_FIESTA_SUPPORT_EMAIL = "help+fiesta@example.test";
  const [get, head] = await Promise.all([request("/support"), request("/support", { method: "HEAD" })]);
  assert.match(await get.text(), /href="mailto:help\+fiesta@example\.test"[^>]*>help\+fiesta@example\.test<\/a>/);
  assert.equal(head.status, 200);
  assert.equal(head.headers.get("content-length"), get.headers.get("content-length"));
  assert.equal(await head.text(), "");
});

test("web transfer recovers provider setup, scopes targets, and prevents competing submissions", async (t) => {
  const { request } = await startWeb(t);
  const html = await (await request("/")).text();
  const script = /<script>([\s\S]+)<\/script>/.exec(html)?.[1];
  assert.ok(script);
  const providers = await (await request("/api/providers")).json() as {
    sources: { id: string; configured: boolean; env_vars: string[] }[];
    receivers: { id: string; category: string; configured: boolean; handoff?: string }[];
    env: Record<string, boolean>;
  };
  providers.env.DISCORD_BOT_TOKEN = false;
  for (const source of providers.sources) {
    source.configured = source.id === "telegram" || source.env_vars.length === 0;
  }
  for (const receiver of providers.receivers) {
    receiver.configured = receiver.category !== "publish" || ["matrix", "telegram"].includes(receiver.id);
  }
  class Element {
    readonly tagName: string;
    constructor(tagName = "") { this.tagName = tagName; }
    children: Element[] = [];
    classes = new Set<string>();
    classList = {
      add: (value: string) => this.classes.add(value),
      remove: (value: string) => this.classes.delete(value),
      toggle() {},
    };
    className = "";
    src = "";
    alt = "";
    open = false;
    href = "";
    target = "";
    rel = "";
    style = {};
    value = "";
    label = "";
    textContent = "";
    disabled = false;
    required = false;
    focused = false;
    hidden = true;
    validationMessage = "";
    files: { name: string; size: number }[] = [];
    selectedOptions: { textContent: string }[] = [];
    onchange?: () => void;
    ontoggle?: () => void;
    oninput?: () => void;
    onpaste?: (event: { clipboardData: { getData(): string }; preventDefault(): void }) => void;
    onclick?: () => Promise<void>;
    onsubmit?: (event: { preventDefault(): void }) => Promise<void>;
    contains(node: Element | undefined): boolean {
      return this === node || this.children.some((child) => child.contains(node));
    }
    set innerHTML(_value: string) {
      if (this.children.some((child) => child.contains(activeElement))) activeElement = body;
      this.children = [];
    }
    appendChild(node: Element) { this.children.push(node); }
    setAttribute() {}
    setCustomValidity(message: string) { this.validationMessage = message; }
    removeAttribute(name: string) { if (name === "value") this.value = ""; }
    focus() { this.focused = true; activeElement = this; }
    reportValidity() { return true; }
  }
  const body = Object.assign(new Element("body"), { dataset: {} });
  let activeElement: Element = body;
  const elements = new Map<string, Element>();
  const el = (id: string) => {
    if (!elements.has(id)) elements.set(id, new Element());
    return elements.get(id)!;
  };
  const submitted: { path: string; input: unknown }[] = [];
  let response = Promise.withResolvers<Response>();
  const providerRetry = Promise.withResolvers<Response>();
  let providerRequests = 0;
  const browserStorage = new Map<string, string>();
  let pageShown: ((event: { persisted: boolean }) => Promise<void>) | undefined;
  let savedExportResponse: Response | undefined;
  let uploaded = Promise.withResolvers<FixtureUpload>();
  let uploadStarts = 0;
  class FixtureUpload {
    path = "";
    upload: {
      onprogress?: (event: { lengthComputable: boolean; loaded: number; total: number }) => void;
      onload?: () => void;
    } = {};
    onload?: () => void;
    onerror?: () => void;
    status = 200;
    response: unknown;
    open(_method: string, path: string) { this.path = path; }
    setRequestHeader() {}
    send() {
      uploadStarts++;
      uploaded.resolve(this);
    }
  }
  await runInNewContext(script, {
    document: { body, get activeElement() { return activeElement; }, getElementById: el, createElement: (tag: string) => new Element(tag) },
    sessionStorage: {
      getItem: (key: string) => browserStorage.get(key), setItem: (key: string, value: string) => browserStorage.set(key, value),
      removeItem: (key: string) => browserStorage.delete(key),
    },
    addEventListener: (name: string, handler: typeof pageShown) => { if (name === "pageshow") pageShown = handler; },
    Headers, URL, URLSearchParams, XMLHttpRequest: FixtureUpload,
    fetch: async (path: string, init: RequestInit = {}) => {
      if (path === "/api/providers") {
        if (++providerRequests === 1) return Response.json({ error: "Could not load providers." }, { status: 503 });
        return providerRequests === 2 ? providerRetry.promise : Response.json(providers);
      }
      if (path === "/api/tracked" && !init.method) return Response.json({ items: [] });
      if (path.startsWith("/api/exports/") && savedExportResponse) return savedExportResponse;
      submitted.push({ path, input: JSON.parse(String(init.body)) });
      return response.promise;
    },
  });
  assert.match(el("convert-status").textContent, /Could not load providers/);
  const retry = el("retry-providers");
  assert.equal(retry.hidden, false);
  assert.ok(retry.onclick);
  const retrying = retry.onclick();
  assert.equal(retry.disabled, true);
  assert.match(el("convert-status").textContent, /Loading providers/);
  await retry.onclick();
  assert.equal(providerRequests, 2);
  providerRetry.resolve(Response.json(providers));
  await retrying;
  assert.equal(retry.hidden, true);
  assert.equal(el("transfer-fields").disabled, false);
  assert.equal(el("convert-status").textContent, "");
  const action = el("transfer-action");
  const source = el("source");
  const receiver = el("receiver");
  const target = el("target");
  const track = el("track-btn");
  const submit = () => el("convert-form").onsubmit!({ preventDefault() {} });
  assert.deepEqual(source.children.map(({ tagName, label }) => [tagName, label]),
    [["optgroup", "Available"], ["optgroup", "Setup required"]]);
  assert.ok(source.children[0].children.some(({ value }) => value === "telegram"));
  assert.ok(source.children[1].children.some(({ value }) => value === "discord"));
  assert.equal(receiver.value, "whatsapp");
  assert.ok(receiver.children.every(({ tagName }) => tagName === "option"));
  assert.match(el("receiver-note").textContent, /up to 30 stickers/);
  assert.match(el("receiver-handoff").textContent, /Sticker Maker.*each pack.*WhatsApp/i);
  assert.equal(target.disabled, true);
  action.value = "publish";
  action.onchange!();
  assert.equal(receiver.value, "matrix");
  assert.equal(target.required, true);
  assert.equal(el("receiver-handoff").textContent, "");
  assert.equal(el("target-label").textContent, "Matrix room and pack key");
  assert.deepEqual(receiver.children.map(({ tagName, label }) => [tagName, label]),
    [["optgroup", "Available"], ["optgroup", "Setup required"]]);
  const [available, requiresSetup] = receiver.children;
  assert.deepEqual(available.children.map(({ value }) => value), ["matrix", "telegram"]);
  assert.ok(!receiver.children.flatMap((group) => group.children).some(({ value }) => value === "whatsapp"));
  const discord = requiresSetup.children.find(({ value }) => value === "discord");
  assert.match(discord?.textContent ?? "", /setup required/i);
  receiver.value = "discord";
  receiver.onchange!();
  assert.equal(el("convert-btn").disabled, true);
  assert.match(el("receiver-note").textContent, /server setup/i);
  assert.match(el("receiver-note").textContent, /DISCORD_BOT_TOKEN/);
  assert.equal(el("receiver-handoff").textContent, "");
  await submit();
  assert.equal(submitted.length, 0);
  target.value = "111111";
  receiver.value = "matrix";
  receiver.onchange!();
  assert.equal(target.value, "");
  source.value = "discord";
  source.onchange!();
  assert.equal(track.disabled, true);
  assert.match(el("source-note").textContent, /server setup/i);
  assert.match(el("source-note").textContent, /DISCORD_BOT_TOKEN/);
  assert.match(el("source-note").textContent, /message link.*server’s custom stickers/i);
  assert.match(el("source-note").textContent, /SERVER_ID\/STICKER_ID/);
  await track.onclick!();
  assert.equal(submitted.length, 0);
  el("tab-upload").onclick!();
  assert.equal(el("convert-btn").disabled, true);
  const uploadFormat = el("upload-source");
  uploadFormat.value = "line";
  uploadFormat.selectedOptions = [{ textContent: "LINE creator ZIP" }];
  uploadFormat.onchange!();
  assert.equal(el("upload-format-summary").textContent, "Archive format: LINE creator ZIP");
  uploadFormat.value = "files";
  uploadFormat.onchange!();
  assert.equal(el("upload-format-summary").textContent, "Archive format options");
  const upload = el("upload-file");
  upload.files = [{ name: "empty.zip", size: 0 }];
  upload.onchange?.();
  assert.equal(el("convert-btn").disabled, true);
  assert.match(el("upload-note").textContent, /empty/i);
  await submit();
  upload.files = [{ name: "large.zip", size: 128 * 1024 * 1024 + 1 }];
  upload.onchange?.();
  assert.equal(el("convert-btn").disabled, true);
  assert.match(el("upload-note").textContent, /exceeds 128 MiB/);
  await submit();
  assert.equal(submitted.length, 0);
  upload.files = [{ name: "still.png", size: 128 * 1024 * 1024 }];
  upload.onchange?.();
  assert.equal(el("convert-btn").disabled, false);
  assert.match(el("upload-note").textContent, /128 MiB/);
  el("tab-link").onclick!();
  assert.equal(el("convert-btn").disabled, true);
  source.value = "telegram";
  source.onchange!();
  const reference = el("reference");
  reference.value = "Fixture";
  receiver.value = "telegram";
  receiver.onchange!();
  target.value = "42/fixture_by_bot";
  target.oninput?.();
  assert.equal(el("convert-btn").disabled, false);
  assert.equal(track.disabled, true);
  assert.match(el("receiver-note").textContent, /Update Existing Set/);
  el("tab-upload").onclick!();
  assert.doesNotMatch(el("receiver-note").textContent, /Update Existing Set/);
  assert.equal(target.value, "42/fixture_by_bot");
  el("tab-link").onclick!();
  assert.match(el("receiver-note").textContent, /Update Existing Set/);
  assert.match(html, /<summary>Custom pack title<\/summary>/);
  await track.onclick!();
  assert.equal(submitted.length, 0);
  receiver.value = "matrix";
  receiver.onchange!();
  target.value = "!a:example.test#pack";
  reference.value = "https://wa.me/stickerpack/Fixture";
  reference.oninput?.();
  assert.equal(source.value, "whatsapp");
  assert.equal(el("reference-label").textContent, "Public WhatsApp pack link");
  assert.equal(receiver.value, "matrix");
  assert.equal(target.value, "!a:example.test#pack");
  reference.value = "https://example.test/?next=https://signal.art/addstickers/#fixture";
  reference.oninput?.();
  assert.equal(source.value, "whatsapp");
  reference.value = "Try this channel:\nhttps://discord.com/channels/42/99.";
  reference.oninput?.();
  assert.equal(source.value, "discord");
  assert.equal(receiver.value, "matrix");
  assert.equal(target.value, "!a:example.test#pack");
  reference.value = "tg://addstickers?set=StickerTest";
  reference.oninput?.();
  assert.equal(source.value, "telegram");
  assert.equal(submitted.length, 0);
  const paste = (text: string) => {
    let prevented = false;
    reference.onpaste!({ clipboardData: { getData: () => text }, preventDefault() { prevented = true; } });
    return prevented;
  };
  assert.equal(paste("Check out this sticker pack!\nwa.me/stickerpack/Cats."), true);
  assert.equal(reference.value, "wa.me/stickerpack/Cats");
  assert.equal(source.value, "whatsapp");
  assert.equal(target.value, "!a:example.test#pack");
  assert.equal(paste("https://t.me/addstickers/Cats\r\nhttps://wa.me/stickerpack/Cats"), true);
  assert.equal(reference.value, "https://t.me/addstickers/Cats https://wa.me/stickerpack/Cats");
  assert.equal(reference.validationMessage, "Enter one pack link at a time.");
  assert.equal(el("reference-note").textContent, reference.validationMessage);
  await submit();
  assert.equal(submitted.length, 0);
  assert.equal(paste("https://example.test/?ref=https://wa.me/stickerpack/Cats"), false);
  assert.equal(paste("Get it here <https://t.me/addstickers/StickerTest>."), true);
  assert.equal(source.value, "telegram");
  assert.equal(reference.value, "https://t.me/addstickers/StickerTest");
  assert.equal(reference.validationMessage, "");
  assert.equal(el("reference-note").textContent, "");
  source.value = "signal";
  source.onchange!();
  assert.equal(reference.validationMessage, "Choose Telegram as the source for this link.");
  assert.equal(el("reference-note").textContent, reference.validationMessage);
  assert.equal(el("convert-btn").disabled, true);
  assert.equal(track.disabled, true);
  await submit();
  await track.onclick!();
  assert.equal(submitted.length, 0);
  source.value = "telegram";
  source.onchange!();
  assert.equal(reference.validationMessage, "");
  reference.value = "StickerTest";
  target.value = "";
  await track.onclick!();
  assert.match(el("convert-status").textContent, /Enter a destination target/);
  target.value = "!a:example.test#pack";
  action.value = "export";
  action.onchange!();
  assert.equal(target.value, "");
  assert.equal(target.disabled, true);
  receiver.value = "mobile";
  receiver.onchange!();
  assert.match(el("receiver-handoff").textContent, /Import file in Sticker Fiesta/);
  action.value = "publish";
  action.onchange!();
  assert.equal(receiver.value, "matrix");
  assert.equal(target.value, "!a:example.test#pack");
  receiver.value = "telegram";
  receiver.onchange!();
  assert.equal(target.value, "42/fixture_by_bot");
  receiver.value = "matrix";
  receiver.onchange!();
  assert.equal(target.value, "!a:example.test#pack");
  action.value = "export";
  action.onchange!();
  assert.equal(receiver.value, "mobile");
  assert.equal(target.value, "");
  assert.equal(target.disabled, true);
  receiver.value = "whatsapp";
  receiver.onchange!();
  target.value = "old target";
  const pending = submit();
  assert.equal(el("transfer-fields").disabled, true);
  await track.onclick!();
  await submit();
  assert.deepEqual(submitted, [{
    path: "/api/convert",
    input: { source: "telegram", reference: "StickerTest", receiver: "whatsapp", target: "", title: "" },
  }]);
  const files = [1, 2].map((part) => ({
    url: "/file/" + part, download_name: "StickerTest-part-" + part + ".wastickers", size: 1024,
    part_number: part, sticker_count: part === 1 ? 28 : 3,
  }));
  const part_ranges = [{ first: 1, last: 28 }, { first: 29, last: 31 }];
  const bundleHandoff = "Open the ZIP in Sticker Fiesta to restore the whole collection. " +
    "For Sticker Maker or Sticker Maker Studio, unzip it and open each .wastickers file, then add each pack in WhatsApp.";
  response.resolve(Response.json({
    title: "StickerTest", sticker_count: 31, part_count: 2, receiver: "whatsapp", files, bundle_url: "/bundle.zip",
    part_ranges, previews: Array.from({ length: 31 }, (_, index) => "/api/exports/fixture/preview/" + index + ".png"),
    handoff: bundleHandoff,
  }));
  await pending;
  assert.equal(el("transfer-fields").disabled, false);
  assert.equal(el("convert-status").textContent, "");
  assert.equal(el("result-title").textContent, "StickerTest");
  assert.equal(el("result-title").focused, true);
  assert.match(el("result-meta").textContent, /31 stickers.*2 parts.*WhatsApp/);
  const [wholePack, handoff, individualParts] = el("result-downloads").children;
  const [partSummary, partLinks] = individualParts.children;
  const [firstPart, secondPart] = partLinks.children;
  assert.equal(firstPart.textContent, "Download Part 1 · Stickers 1–28 (1.0 KB)");
  assert.equal(firstPart.className, "btn-secondary");
  assert.equal(secondPart.textContent, "Download Part 2 · Stickers 29–31 (1.0 KB)");
  assert.equal(firstPart.href, files[0].url);
  assert.equal(firstPart.target, "_blank");
  assert.equal(firstPart.rel, "noopener");
  assert.equal(Object.hasOwn(firstPart, "download"), false);
  assert.equal(wholePack.textContent, "Download collection (.zip)");
  assert.equal(wholePack.className, "btn-primary");
  assert.equal(wholePack.href, "/bundle.zip");
  assert.equal(wholePack.target, "_blank");
  assert.equal(wholePack.rel, "noopener");
  assert.equal(handoff.textContent, bundleHandoff);
  assert.equal(individualParts.open, false);
  assert.equal(partSummary.textContent, "Individual parts (2)");
  const [gallery] = el("result-previews").children;
  assert.equal(gallery?.className, "sticker-previews");
  const [summary, , selectedDownload, navigation, thumbnails] = gallery.children;
  const [previous, range, next] = navigation.children;
  const partFilters = gallery.children.find(({ className }) => className === "preview-part")?.children[0];
  assert.ok(partFilters);
  assert.deepEqual(partFilters.children.map(({ textContent }) => textContent),
    ["All stickers", "Part 1 · Stickers 1–28", "Part 2 · Stickers 29–31"]);
  assert.equal(summary.textContent, "View 31 sticker previews");
  assert.equal(gallery.open, false);
  assert.equal(thumbnails.children.length, 0);
  gallery.open = true;
  gallery.ontoggle!();
  assert.equal(thumbnails.children.length, 12);
  assert.equal(thumbnails.children[0].alt, "Sticker 1 of 31");
  assert.equal(previous.disabled, true);
  assert.equal(range.textContent, "1–12 of 31");
  assert.equal(selectedDownload?.className, "preview-download");
  assert.equal(selectedDownload.hidden, true);
  partFilters.value = "2";
  partFilters.onchange!();
  assert.deepEqual(thumbnails.children.map(({ alt }) => alt),
    ["Sticker 29 of 31", "Sticker 30 of 31", "Sticker 31 of 31"]);
  assert.equal(navigation.hidden, true);
  assert.equal(selectedDownload.children[0].textContent, "Download Part 2");
  assert.equal(selectedDownload.children[0].href, files[1].url);
  assert.equal(selectedDownload.children[0].target, "_blank");
  partFilters.value = "";
  partFilters.onchange!();
  assert.equal(navigation.hidden, false);
  assert.equal(selectedDownload.hidden, true);
  await next.onclick!();
  await next.onclick!();
  assert.equal(next.disabled, true);
  assert.equal(thumbnails.children.at(-1)?.src, "/api/exports/fixture/preview/30.png");
  assert.equal(thumbnails.children.at(-1)?.alt, "Sticker 31 of 31");
  assert.equal(range.textContent, "25–31 of 31");
  await previous.onclick!();
  assert.equal(thumbnails.children[0].alt, "Sticker 13 of 31");
  gallery.open = false;
  gallery.ontoggle!();
  assert.equal(thumbnails.children.length, 0);

  el("tab-upload").onclick!();
  upload.files = [{ name: "still.png", size: 1024 }];
  upload.onchange!();
  const sending = submit();
  assert.match(el("convert-status").textContent, /Uploading file/);
  assert.equal(el("result-card").classes.has("hidden"), false);
  assert.equal(el("result-previous").hidden, false);
  const xhr = await uploaded.promise;
  assert.equal(el("upload-progress").hidden, false);
  xhr.upload.onprogress!({ lengthComputable: true, loaded: 512, total: 1024 });
  assert.equal(el("upload-progress").value, 50);
  xhr.upload.onload!();
  assert.match(el("convert-status").textContent, /Preparing sticker export/);
  assert.equal(el("upload-progress").value, "");
  xhr.response = { title: "Uploaded pack", sticker_count: 1, receiver: "whatsapp" };
  xhr.onload!();
  await sending;
  assert.equal(el("upload-progress").hidden, true);
  assert.equal(el("result-title").textContent, "Uploaded pack");
  assert.equal(el("result-previous").hidden, true);
  assert.equal(el("result-previews").children.length, 0);

  uploaded = Promise.withResolvers<FixtureUpload>();
  const incomplete = submit();
  const incompleteXhr = await uploaded.promise;
  incompleteXhr.response = {
    title: "StickerTest", sticker_count: 31, part_count: 2, receiver: "whatsapp", part_ranges,
    files: [files[1]], bundle_url: null, previews: ["/api/exports/fixture/preview/30.png"],
  };
  incompleteXhr.onload!();
  await incomplete;
  assert.equal(el("result-downloads").children[0].textContent, "Download Part 2 · Stickers 29–31 (1.0 KB)");
  assert.match(el("result-downloads").children[1].textContent, /1 of 2 parts.*available/i);
  const [partialGallery] = el("result-previews").children;
  const [, partialFilterLabel, partialDownload, partialNavigation, partialGrid, partialCoverage] = partialGallery.children;
  const [partialFilter] = partialFilterLabel.children;
  assert.equal(partialDownload?.className, "preview-download");
  assert.deepEqual(partialFilter.children.map(({ textContent }) => textContent),
    ["All stickers", "Part 1 · Stickers 1–28", "Part 2 · Stickers 29–31"]);
  partialGallery.open = true;
  partialGallery.ontoggle!();
  partialFilter.value = "1";
  partialFilter.onchange!();
  assert.equal(partialNavigation.hidden, true);
  assert.equal(partialGrid.children.length, 0);
  assert.equal(partialCoverage.textContent, "No previews are available for this part.");
  assert.equal(partialDownload.textContent, "Part 1 download unavailable.");
  assert.equal(partialDownload.children.length, 0);
  partialFilter.value = "2";
  partialFilter.onchange!();
  assert.deepEqual(partialGrid.children.map(({ alt }) => alt), ["Sticker 31 of 31"]);
  assert.equal(partialCoverage.textContent, "Showing 1 of 3 stickers.");
  assert.equal(partialDownload.children[0].href, files[1].url);

  uploaded = Promise.withResolvers<FixtureUpload>();
  const interruptedExport = submit();
  (await uploaded.promise).onerror!();
  await interruptedExport;
  assert.match(el("convert-status").textContent, /complete the export.*try again/i);
  assert.equal(el("upload-progress").hidden, true);
  assert.equal(upload.files[0]?.name, "still.png");
  assert.equal(el("result-card").classes.has("hidden"), false);
  assert.equal(el("result-previous").hidden, false);
  assert.equal(el("result-downloads").children[0].href, files[1].url);

  action.value = "publish";
  action.onchange!();
  target.value = "!a:example.test#pack";
  uploaded = Promise.withResolvers<FixtureUpload>();
  const interruptedUpload = submit();
  const publishXhr = await uploaded.promise;
  publishXhr.upload.onload!();
  publishXhr.onerror!();
  await interruptedUpload;
  assert.match(el("convert-status").textContent, /publishing could not be confirmed.*check the destination/i);
  assert.equal(el("upload-progress").hidden, true);
  assert.equal(el("transfer-fields").disabled, false);
  assert.equal(target.value, "!a:example.test#pack");

  uploaded = Promise.withResolvers<FixtureUpload>();
  const uploadGateway = submit();
  const gatewayXhr = await uploaded.promise;
  gatewayXhr.status = 502;
  gatewayXhr.response = { error: "Bad gateway." };
  gatewayXhr.onload!();
  await uploadGateway;
  assert.match(el("convert-status").textContent, /publishing could not be confirmed.*check the destination/i);
  assert.equal(el("upload-progress").hidden, true);

  el("tab-link").onclick!();
  response = Promise.withResolvers<Response>();
  const interruption = submit();
  response.reject(new TypeError("Failed to fetch"));
  await interruption;
  assert.match(el("convert-status").textContent, /publishing could not be confirmed.*check the destination/i);

  response = Promise.withResolvers<Response>();
  const gatewayError = submit();
  response.resolve(new Response("<h1>Gateway timeout</h1>", { status: 504 }));
  await gatewayError;
  assert.match(el("convert-status").textContent, /publishing could not be confirmed.*check the destination/i);

  response = Promise.withResolvers<Response>();
  const jsonGatewayError = submit();
  response.resolve(Response.json({ error: "Bad gateway." }, { status: 502 }));
  await jsonGatewayError;
  assert.match(el("convert-status").textContent, /publishing could not be confirmed.*check the destination/i);

  response = Promise.withResolvers<Response>();
  const incompletePublication = submit();
  response.resolve(Response.json({ title: "Unconfirmed pack", receiver: "matrix", publish_result: " " }));
  await incompletePublication;
  assert.match(el("convert-status").textContent, /publishing could not be confirmed.*check the destination/i);
  assert.notEqual(el("result-title").textContent, "Unconfirmed pack");

  response = Promise.withResolvers<Response>();
  const providerError = submit();
  response.resolve(Response.json({ error: "Your bot needs permission to upload stickers." }, { status: 400 }));
  await providerError;
  assert.equal(el("convert-status").textContent, "Your bot needs permission to upload stickers.");

  const publish = async (result: string, destination: string) => {
    response = Promise.withResolvers<Response>();
    const pending = submit();
    response.resolve(Response.json({
      title: "StickerTest", sticker_count: 31, receiver: destination, publish_result: result,
    }));
    await pending;
    return el("result-publish");
  };
  const destination = "https://t.me/addstickers/StickerTest";
  const linked = await publish(destination, "telegram");
  assert.equal(linked.children[0]?.href, destination);
  assert.equal(linked.children[0]?.textContent, "Open in Telegram");
  assert.equal(linked.children[0]?.target, "_blank");
  assert.equal(linked.children[0]?.rel, "noopener noreferrer");

  for (const result of [
    "$matrix-event", "javascript:alert(1)", "https://user@t.me/addstickers/Test",
    "https://t.me/example\nAdditional info", "https://t.me/example\n",
  ]) {
    const plain = await publish(result, "matrix");
    assert.equal(plain.children.length, 0);
    assert.equal(plain.textContent, result || "");
  }

  action.value = "export";
  action.onchange!();
  response = Promise.withResolvers<Response>();
  assert.equal(el("result-card").classes.has("hidden"), false);
  const exportGateway = submit();
  assert.equal(el("result-card").classes.has("hidden"), false);
  assert.equal(el("result-previous").hidden, false);
  response.resolve(Response.json({ error: "Export gateway unavailable." }, { status: 502 }));
  await exportGateway;
  assert.equal(el("convert-status").textContent, "Export gateway unavailable.");
  assert.equal(el("result-card").classes.has("hidden"), false);
  assert.equal(el("result-title").textContent, "StickerTest");

  assert.equal(el("transfer-action-field").hidden, false);
  action.value = "publish";
  action.onchange!();
  for (const destination of providers.receivers) {
    if (destination.category === "publish") destination.configured = false;
  }
  source.value = "matrix";
  source.onchange!();
  reference.value = "!room:example.test#pack";
  reference.oninput!();
  await retry.onclick();
  assert.equal(source.value, "matrix");
  assert.equal(reference.value, "!room:example.test#pack");
  source.value = "telegram";
  reference.value = "StickerTest";
  source.onchange!();
  assert.equal(el("transfer-action-field").hidden, true);
  assert.equal(action.value, "export");
  assert.equal(receiver.value, "whatsapp");
  assert.equal(target.disabled, true);
  assert.equal(target.value, "");

  providers.receivers.find(({ id }) => id === "matrix")!.configured = true;
  await retry.onclick();
  assert.equal(el("transfer-action-field").hidden, false);
  assert.equal(action.value, "export");
  action.value = "publish";
  action.onchange!();
  assert.equal(receiver.value, "matrix");
  assert.equal(target.value, "!a:example.test#pack");

  action.value = "export";
  action.onchange!();
  response = Promise.withResolvers<Response>();
  const savedResult = {
    token: "saved_fixture_export", title: "Saved pack", receiver: "whatsapp", sticker_count: 31,
    part_count: 2, part_ranges, files, bundle_url: "/bundle.zip",
  };
  const saving = submit();
  response.resolve(Response.json(savedResult));
  await saving;
  assert.ok(pageShown);
  assert.equal(el("result-downloads").children[0].href, "/bundle.zip");
  savedExportResponse = Response.json({ ...savedResult, files: [files[1]], bundle_url: null });
  await pageShown({ persisted: true });
  assert.equal(el("result-downloads").children[0].href, files[1].url);
  assert.match(el("result-downloads").children[1].textContent, /1 of 2 parts.*available/i);
  el("result-downloads").children[0].focus();
  savedExportResponse = Response.json(savedResult);
  await pageShown({ persisted: true });
  const [, restoredParts] = el("result-downloads").children;
  assert.equal(restoredParts.open, true, "The focused download stays visible when the collection is restored");
  assert.ok(activeElement === restoredParts.children[1].children[1], "Focus stays on Part 2");
  savedExportResponse = Response.json({ ...savedResult, files: [files[0]], bundle_url: null });
  await pageShown({ persisted: true });
  assert.ok(activeElement === el("result-downloads").children[0], "Focus moves to an available download");
  const publishedResult = { ...savedResult, receiver: "telegram", files: [], bundle_url: null, publish_result: destination };
  savedExportResponse = Response.json(publishedResult);
  await pageShown({ persisted: true });
  el("result-publish").children[0].focus();
  const revisedLink = destination + "Revised";
  savedExportResponse = Response.json({ ...publishedResult, publish_result: revisedLink });
  await pageShown({ persisted: true });
  assert.equal(el("result-publish").children[0].href, revisedLink);
  assert.ok(activeElement === el("result-publish").children[0], "Focus follows the updated result link");
  savedExportResponse = Response.json({ ...publishedResult, publish_result: "Published successfully." });
  await pageShown({ persisted: true });
  assert.ok(activeElement === el("result-title"), "Focus returns to the result heading when the link disappears");
  savedExportResponse = Response.json({ error: "Export not found." }, { status: 404 });
  await pageShown({ persisted: true });
  assert.equal(el("result-card").classes.has("hidden"), true);
  assert.equal(browserStorage.has("sticker-fiesta-last-export"), false);
  assert.match(el("convert-status").textContent, /Last export is no longer available.*Export the pack again/i);

  el("tab-upload").onclick!();
  upload.files = [{ name: "multiple-packs.zip", size: 1024 }];
  upload.onchange!();
  uploaded = Promise.withResolvers<FixtureUpload>();
  const discovering = submit();
  const multi = await uploaded.promise;
  multi.status = 422;
  multi.response = { error: "Choose a pack.", pack_choices: [
    { id: "first", label: "First pack", sticker_count: 1 },
    { id: "second#pack", label: "Second pack", sticker_count: 31 },
    { id: "third", label: "Third pack", sticker_count: 2 },
  ],
    upload_token: "retained-upload-token123" };
  multi.onload!();
  await discovering;
  const packPicker = el("upload-pack");
  assert.equal(el("upload-pack-field").hidden, false);
  assert.equal(packPicker.focused, true);
  assert.equal(el("convert-btn").disabled, true);
  assert.equal(el("upload-pack-note").textContent, "3 packs in this archive.");
  assert.deepEqual(packPicker.children.map(({ textContent }) => textContent),
    ["Choose a pack", "First pack · 1 sticker", "Second pack · 31 stickers", "Third pack · 2 stickers"]);
  assert.equal(el("convert-btn").textContent, "Export selected pack");
  el("tab-link").onclick!();
  assert.equal(packPicker.disabled, true);
  assert.equal(el("convert-btn").textContent, "Export pack");
  el("tab-upload").onclick!();
  assert.equal(packPicker.disabled, false);
  assert.equal(el("convert-btn").disabled, true);
  packPicker.value = "second#pack";
  packPicker.onchange!();
  response = Promise.withResolvers<Response>();
  uploaded = Promise.withResolvers<FixtureUpload>();
  const exporting = submit();
  assert.equal(submitted.at(-1)?.path, "/api/upload/select");
  assert.deepEqual(submitted.at(-1)?.input, {
    upload_token: "retained-upload-token123", selection: "second#pack", receiver: "whatsapp", target: "", title: "",
  });
  response.resolve(Response.json({
    title: "Second pack", sticker_count: 31, receiver: "whatsapp", upload_token: "retained-upload-token123",
  }));
  await exporting;
  assert.equal(el("result-title").textContent, "Second pack");
  assert.equal(el("result-choose-pack").hidden, false);
  assert.equal(el("upload-pack-note").textContent, "2 of 3 packs left to transfer.");
  el("result-choose-pack").onclick!();
  assert.equal(packPicker.value, "");
  assert.equal(packPicker.focused, true);
  packPicker.value = "first";
  packPicker.onchange!();
  response = Promise.withResolvers<Response>();
  const exportingAgain = submit();
  assert.equal(submitted.at(-1)?.path, "/api/upload/select");
  assert.deepEqual(submitted.at(-1)?.input, {
    upload_token: "retained-upload-token123", selection: "first", receiver: "whatsapp", target: "", title: "",
  });
  response.resolve(Response.json({ error: "Expired.", upload_expired: true }, { status: 404 }));
  const selected = await uploaded.promise;
  assert.equal(new URL(selected.path, "http://localhost").searchParams.get("selection"), "first");
  selected.response = { title: "First pack", sticker_count: 1, receiver: "whatsapp" };
  selected.onload!();
  await exportingAgain;
  assert.equal(el("result-title").textContent, "First pack");
  assert.equal(el("result-choose-pack").hidden, false);
  assert.equal(el("upload-pack-note").textContent, "1 of 3 packs left to transfer.");
  el("result-choose-pack").onclick!();
  assert.equal(packPicker.focused, true);
  packPicker.value = "third";
  packPicker.onchange!();
  uploaded = Promise.withResolvers<FixtureUpload>();
  const exportingLast = submit();
  const last = await uploaded.promise;
  assert.equal(new URL(last.path, "http://localhost").searchParams.get("selection"), "third");
  last.response = { title: "Third pack", sticker_count: 2, receiver: "whatsapp" };
  last.onload!();
  await exportingLast;
  assert.equal(el("result-title").textContent, "Third pack");
  assert.equal(el("result-choose-pack").hidden, true);
  assert.equal(el("upload-pack-note").textContent, "All 3 packs transferred.");
  upload.files = [{ name: "other.zip", size: 1024 }];
  upload.onchange!();
  assert.equal(el("upload-pack-field").hidden, true);
  assert.equal(el("upload-pack-note").textContent, "");
  assert.equal(packPicker.value, "");
  assert.equal(el("convert-btn").textContent, "Export pack");

  action.value = "publish";
  action.onchange!();
  receiver.value = "matrix";
  receiver.onchange!();
  target.value = "!a:example.test#pack";
  uploaded = Promise.withResolvers<FixtureUpload>();
  const discoveringForPublish = submit();
  const publishArchive = await uploaded.promise;
  publishArchive.status = 422;
  publishArchive.response = multi.response;
  publishArchive.onload!();
  await discoveringForPublish;
  packPicker.value = "first";
  packPicker.onchange!();
  response = Promise.withResolvers<Response>();
  const published = submit();
  const beforeExpiry = uploadStarts;
  response.resolve(Response.json({ error: "Expired.", upload_expired: true }, { status: 404 }));
  await published;
  assert.equal(uploadStarts, beforeExpiry);
  assert.match(el("convert-status").textContent, /upload expired.*check the destination/i);
});

test("web reports unexpected publishing failures as server errors without leaking details", async (t) => {
  const pack = await makePack("Publishing fixture", 1);
  const { post, request } = await startWeb(t, {
    readPack: () => pack,
    executeTransfer: () => { throw new Error("Private provider failure details"); },
  });
  const target = "!room:example.test#pack";
  const responses = await Promise.all([
    post("/api/convert", { source: "telegram", reference: "Fixture", receiver: "matrix", target }),
    request("/api/upload?" + new URLSearchParams({ filename: "sticker.png", receiver: "matrix", target }), {
      method: "POST", body: Buffer.from("fixture"),
    }),
  ]);
  for (const response of responses) {
    assert.equal(response.status, 500);
    assert.deepEqual(await response.json(), { error: "Request failed." });
  }
});

test("web UI displays load and removal errors and uses the Telegram session on API requests", async (t) => {
  const { request } = await startWeb(t, {}, { requireAuth: true });
  const html = await (await request("/")).text();
  assert.match(html, /<body data-requires-sign-in="true">/);
  assert.match(html, /<div class="card auth-bar" id="auth-bar">/);
  assert.match(html, /<section class="card" id="transfer-section" hidden>/);
  assert.match(html, /<section class="card" id="tracked-section" hidden>/);
  assert.match(html, /id="transfer-sign-in-note">Sign in to transfer packs<\/h2>/);
  const script = /<script>([\s\S]+)<\/script>/.exec(html)?.[1];
  assert.ok(script);
  class Element {
    id = "";
    children: Element[] = [];
    classList = { add() {}, remove() {}, toggle() {} };
    className = "";
    src = "";
    href = "";
    open = false;
    style = {};
    textContent = "";
    disabled = false;
    hidden = false;
    onclick?: () => Promise<void>;
    ontoggle?: () => void;
    contains(node: Element | undefined): boolean {
      return this === node || this.children.some((child) => child.contains(node));
    }
    set innerHTML(_value: string) {
      if (this.children.some((child) => child.contains(activeElement))) activeElement = body;
      this.children = [];
    }
    append(...nodes: Element[]) { this.children.push(...nodes); }
    appendChild(node: Element) { this.append(node); }
    setAttribute() {}
    focus() { activeElement = this; }
  }
  const body = Object.assign(new Element(), { dataset: { requiresSignIn: "true" } });
  let activeElement: Element = body;
  const elements = new Map<string, Element>();
  const el = (id: string) => {
    if (!elements.has(id)) elements.set(id, new Element());
    return elements.get(id)!;
  };
  const storage = new Map<string, string>();
  const token = "a".repeat(32);
  const canceledPoll = Promise.withResolvers<Response>();
  const waitingForCanceledPoll = Promise.withResolvers<void>();
  let signInStarts = 0;
  let canceledNonce = "";
  let pollCount = 0;
  let authorizedReads = 0;
  let anonymousReads = 0;
  let syncRequests = 0;
  let removeRequests = 0;
  let removeAllowed = false;
  let removeSucceeded = false;
  let trackedListUnavailable = false;
  let syncAllRequests = 0;
  let publishedLink = "";
  const previewUrls = (revision: string, count: number) => Array.from({ length: count },
    (_, index) => "/api/exports/" + revision + "/preview/" + index + ".png");
  const staleExport = {
    title: "Previous session export", receiver: "whatsapp", sticker_count: 31, part_count: 2,
    bundle_url: "/previous-bundle.zip",
    files: [1, 2].map((part) => ({
      url: "/previous-file-" + part, download_name: "previous-" + part + ".wastickers",
      size: 1024, part_number: part, sticker_count: part === 1 ? 28 : 3,
    })),
    previews: previewUrls("fixture", 31),
  };
  const staleBody = Promise.withResolvers<unknown>();
  const readingStaleBody = Promise.withResolvers<void>();
  const item = {
    id: 1, title: "Test pack", source: "telegram", receiver: "whatsapp", sticker_count: 31,
    last_error: "", latest_export: staleExport,
  };
  await runInNewContext(script, {
    document: {
      body,
      get activeElement() { return activeElement; },
      getElementById: (id: string) => id.startsWith("tracked-pack-status-")
        ? el("tracked-list").children.flatMap(({ children }) => children).find((child) => child.id === id)
        : el(id),
      createElement: () => new Element(),
    },
    sessionStorage: {
      getItem: (key: string) => storage.get(key), setItem: (key: string, value: string) => storage.set(key, value),
      removeItem: (key: string) => storage.delete(key),
    },
    Headers, URL, URLSearchParams, AbortController, encodeURIComponent,
    setTimeout: (callback: () => void) => callback(),
    fetch: async (path: string, init: RequestInit = {}) => {
      if (path === "/api/providers") return Response.json({ error: "Providers unavailable" }, { status: 502 });
      if (path === "/api/auth/telegram/start") {
        assert.equal(init.method, "POST");
        if (++signInStarts === 1) {
          return Response.json({ nonce: "cancel-first", bot_url: "https://t.me/StickerFiestaBot?start=login_cancel-first" });
        }
        return Response.json({ nonce: "nonce", bot_url: "https://t.me/StickerFiestaBot?start=login_nonce" });
      }
      if (path === "/api/auth/telegram/poll?nonce=cancel-first") {
        waitingForCanceledPoll.resolve();
        return canceledPoll.promise;
      }
      if (path === "/api/auth/telegram/cancel") {
        assert.equal(init.method, "POST");
        canceledNonce = JSON.parse(String(init.body)).nonce;
        return Response.json({ ok: true });
      }
      if (path === "/api/auth/telegram/poll?nonce=nonce") {
        pollCount++;
        return Response.json(pollCount === 1 ? { status: "pending" }
          : { status: "approved", session_token: token, user: { name: "Test User" } });
      }
      const bearer = new Headers(init.headers).get("authorization");
      if (path === "/api/tracked" && !bearer) {
        anonymousReads++;
        return Response.json({ error: "Sign in first" }, { status: 401 });
      }
      assert.equal(bearer, `Bearer ${token}`);
      if (path === "/api/tracked") {
        authorizedReads++;
        if (trackedListUnavailable) return Response.json({ error: "Tracked list unavailable" }, { status: 503 });
        const published = {
          ...item, id: 2, title: "Published pack", receiver: "telegram", last_error: "",
          latest_export: { title: "Published pack", receiver: "telegram", publish_result: publishedLink },
        };
        return Response.json({ items: removeSucceeded ? [] : publishedLink ? [item, published] : [item] });
      }
      if (path === "/api/auth/logout") {
        assert.equal(init.method, "POST");
        return Response.json({ ok: true });
      }
      if (path === "/api/tracked/1/sync") {
        assert.equal(init.method, "POST");
        syncRequests++;
        if (syncRequests === 1) {
          item.sticker_count = 32;
          item.latest_export = {
            ...staleExport, sticker_count: 32, previews: previewUrls("replacement", 32),
            bundle_url: "/replacement-bundle.zip",
            files: staleExport.files.map((file) => ({ ...file, url: "/replacement-file-" + file.part_number })),
          };
          return Response.json({ changed: true, export: item.latest_export });
        }
        if (syncRequests === 3) {
          item.last_error = "Source is temporarily unavailable";
          return Response.json({ error: item.last_error }, { status: 502 });
        }
        if (syncRequests === 4) return {
          ok: true, status: 200, json() {
            readingStaleBody.resolve();
            return staleBody.promise;
          },
        };
        return Response.json({ changed: false });
      }
      if (path === "/api/tracked/sync-all") {
        syncAllRequests++;
        if (publishedLink) publishedLink = syncAllRequests === 1 ? "https://t.me/addstickers/Updated" : "Published successfully.";
        return Response.json({ checked: 5, updated: 2, repaired: 1, failed: 1, in_progress: 1, duplicates: 2 });
      }
      assert.equal(path, "/api/tracked/1");
      assert.equal(init.method, "DELETE");
      removeRequests++;
      if (removeAllowed) {
        removeSucceeded = true;
        return Response.json({ deleted: true });
      }
      return Response.json({ error: "Cannot remove pack" }, { status: 403 });
    },
  });
  assert.match(el("convert-status").textContent, /Providers unavailable/);
  assert.equal(el("transfer-section").hidden, true);
  assert.equal(el("tracked-section").hidden, true);
  assert.equal(el("transfer-sign-in-note").hidden, false);
  assert.equal(anonymousReads, 0);
  assert.equal(el("tracked-status").textContent, "");
  assert.ok(el("sign-in-btn").onclick);
  assert.ok(el("cancel-sign-in-btn").onclick);
  const canceled = el("sign-in-btn").onclick!();
  await waitingForCanceledPoll.promise;
  await el("cancel-sign-in-btn").onclick!();
  assert.equal(canceledNonce, "cancel-first");
  assert.equal(el("sign-in-btn").disabled, false);
  await el("sign-in-btn").onclick!();
  canceledPoll.resolve(Response.json({ status: "approved", session_token: "stale", user: { name: "Old user" } }));
  await canceled;
  assert.equal(pollCount, 2);
  assert.deepEqual([...storage.values()], [token]);
  assert.match(el("auth-status").textContent, /Test User/);
  assert.equal(el("transfer-section").hidden, false);
  assert.equal(el("tracked-section").hidden, false);
  assert.equal(el("transfer-sign-in-note").hidden, true);
  const partsFor = (box: Element) => box.children.find(({ className }) => className === "download-list")
    ?.children.find(({ className }) => className === "download-parts");
  const statusFor = (box: Element) => box.children.find(({ id }) => id === "tracked-pack-status-1");
  const [initialBox] = el("tracked-list").children;
  assert.equal(initialBox.children[0].children[0].children[1].textContent,
    "Telegram → WhatsApp (.wastickers) · 31 stickers · Never checked");
  const initialParts = partsFor(initialBox);
  assert.ok(initialParts);
  initialParts.open = true;
  const trackedGallery = initialBox.children.find((child) => child.className === "sticker-previews");
  assert.ok(trackedGallery);
  assert.equal(trackedGallery.children[0].textContent, "View 31 sticker previews");
  const [, , , pages, thumbnails] = trackedGallery.children;
  const [, range, next] = pages.children;
  trackedGallery.open = true;
  trackedGallery.ontoggle!();
  await next.onclick!();
  await next.onclick!();
  assert.equal(range.textContent, "25–31 of 31");
  const sync = initialBox.children[0].children[1].children.find((button) => button.textContent === "Sync now");
  assert.ok(sync?.onclick);
  el("result-title").textContent = "Manual transfer";
  el("result-downloads").appendChild(new Element());
  el("result-previous").hidden = false;
  initialParts.children[1].children[1].focus();
  await sync.onclick();
  assert.equal(el("result-title").textContent, "Manual transfer");
  const [updatedBox] = el("tracked-list").children;
  assert.ok(!updatedBox.children.some((child) => child.textContent === "Last successful export"));
  const updatedParts = partsFor(updatedBox);
  assert.equal(updatedParts?.open, true);
  assert.equal(updatedParts?.children[1].children[1].href, "/replacement-file-2");
  assert.ok(activeElement === updatedParts.children[1].children[1], "Focus follows Part 2 to its new download");
  assert.equal(updatedBox.children.find(({ className }) => className === "sticker-previews"), trackedGallery);
  assert.equal(trackedGallery.open, true);
  assert.equal(range.textContent, "25–32 of 32");
  assert.match(thumbnails.children.at(-1)?.src ?? "", /replacement\/preview\/31\.png$/);
  const lastThumbnail = thumbnails.children.at(-1);
  const syncAgain = updatedBox.children[0].children[1].children.find((button) => button.textContent === "Sync now");
  assert.ok(syncAgain?.onclick);
  await syncAgain.onclick();
  assert.equal(thumbnails.children.at(-1), lastThumbnail);
  assert.match(statusFor(el("tracked-list").children[0])?.textContent ?? "", /Test pack is up to date/);
  assert.equal(el("tracked-status").textContent, "");
  assert.match(el("convert-status").textContent, /Providers unavailable/);
  const [beforeFailure] = el("tracked-list").children;
  const failingSync = beforeFailure.children[0].children[1].children.find((button) => button.textContent === "Sync now");
  assert.ok(failingSync?.onclick);
  await failingSync.onclick();
  const [box] = el("tracked-list").children;
  assert.match(statusFor(box)?.textContent ?? "", /Source is temporarily unavailable/);
  assert.equal(statusFor(box)?.className, "status error");
  assert.notEqual(box, beforeFailure);
  assert.ok(box.children.some((child) => child.textContent === item.last_error));
  assert.ok(box.children.some((child) => child.textContent === "Last successful export"));
  assert.equal(partsFor(box)?.open, true);
  assert.equal(partsFor(box)?.children[1].children[1].href, "/replacement-file-2");
  const [, buttons] = box.children[0].children;
  const remove = buttons.children.find((button) => button.textContent === "Remove");
  const slowSync = buttons.children.find((button) => button.textContent === "Sync now");
  assert.ok(remove?.onclick);
  await remove.onclick();
  assert.match(statusFor(box)?.textContent ?? "", /Cannot remove pack/);
  assert.equal(authorizedReads, 4);
  assert.deepEqual(el("tracked-list").children, [box]);
  assert.ok(slowSync?.onclick);
  const pendingSync = slowSync.onclick();
  await readingStaleBody.promise;
  assert.match(statusFor(box)?.textContent ?? "", /Checking Test pack/);
  assert.equal(slowSync.disabled, true);
  assert.equal(remove.disabled, true);
  assert.equal(pages.children[0].disabled, false);
  assert.equal(slowSync.textContent, "Syncing…");
  await remove.onclick();
  await el("sync-all-btn").onclick!();
  assert.equal(removeRequests, 1);
  assert.equal(syncAllRequests, 0);
  await el("sign-out-btn").onclick!();
  assert.equal(storage.size, 0);
  assert.equal(el("transfer-section").hidden, true);
  assert.equal(el("tracked-section").hidden, true);
  assert.equal(el("transfer-sign-in-note").hidden, false);
  assert.equal(el("tracked-list").children.length, 0);
  assert.equal(el("result-downloads").children.length, 0);
  assert.equal(el("result-previous").hidden, true);
  publishedLink = "https://t.me/addstickers/Original";
  await el("sign-in-btn").onclick!();
  const signedInGallery = el("tracked-list").children[0].children.find(({ className }) => className === "sticker-previews");
  assert.notEqual(signedInGallery, trackedGallery);
  assert.equal(signedInGallery?.open, false);
  assert.equal(partsFor(el("tracked-list").children[0])?.open, false);
  staleBody.resolve({ changed: true, export: staleExport });
  await pendingSync;
  assert.equal(el("tracked-list").children[0].children[0].children[1].children[0].disabled, false);
  assert.equal(el("result-title").textContent, "");
  assert.equal(el("result-downloads").children.length, 0);
  assert.equal(el("tracked-status").textContent, "");
  assert.equal(statusFor(el("tracked-list").children[0])?.textContent, item.last_error);
  assert.equal(anonymousReads, 0);

  const publishedAction = () => el("tracked-list").children[1].children.find(({ className }) => className === "actions");
  publishedAction()!.children[0].focus();
  await el("sync-all-btn").onclick!();
  assert.equal(syncAllRequests, 1);
  assert.equal(el("tracked-status").textContent,
    "Updated 1 pack. Restored downloads for 1 pack. 2 packs were up to date. " +
    "Could not sync 1 pack. 1 pack already syncing. Skipped 2 duplicate rules.");
  assert.equal(el("tracked-status").className, "status error");
  const updatedLink = publishedAction()!.children[0];
  assert.equal(updatedLink.href, "https://t.me/addstickers/Updated");
  assert.ok(activeElement === updatedLink, "Focus follows the updated tracked link");
  await el("sync-all-btn").onclick!();
  assert.equal(publishedAction(), undefined);
  assert.ok(activeElement === el("tracked-heading"), "Focus returns to the tracked heading when the link disappears");

  const signedInRemove = el("tracked-list").children[0].children[0].children[1].children[1];
  removeAllowed = true;
  trackedListUnavailable = true;
  await signedInRemove.onclick!();
  assert.equal(removeRequests, 2);
  assert.equal(el("tracked-status").textContent, "Stopped tracking Test pack.");
  assert.match(el("tracked-refresh-status").textContent, /Tracked list unavailable/);
  assert.equal(el("retry-tracked").hidden, false);
  assert.equal(signedInRemove.disabled, true);
  await signedInRemove.onclick!();
  assert.equal(removeRequests, 2);

  trackedListUnavailable = false;
  await el("retry-tracked").onclick!();
  assert.equal(removeRequests, 2);
  assert.equal(el("tracked-status").textContent, "Stopped tracking Test pack.");
  assert.equal(el("tracked-refresh-status").textContent, "");
  assert.equal(el("retry-tracked").hidden, true);
  assert.match(el("tracked-list").children[0].textContent, /select Track pack/);

  await el("sign-out-btn").onclick!();
  trackedListUnavailable = true;
  await el("sign-in-btn").onclick!();
  assert.equal(el("tracked-list").children.length, 0);
  assert.match(el("tracked-refresh-status").textContent, /Tracked list unavailable/);
  assert.equal(el("retry-tracked").hidden, false);
});

test("the web account page handles deletion independently of transfer services", async (t) => {
  const { request } = await startWeb(t, {}, { requireAuth: true });
  const workspace = await (await request("/")).text();
  assert.match(workspace, /href="\/account"[^>]*>Account<\/a>/);
  assert.doesNotMatch(workspace, /id="delete-account-btn"/);

  const account = await (await request("/account")).text();
  assert.match(account, /<h1>Account<\/h1>/);
  assert.match(account, /href="\/"[^>]*>Back to transfers<\/a>/);
  assert.match(account, /id="delete-account-btn"/);
  assert.doesNotMatch(account, /id="(?:convert-form|tracked-section)"/);
  const script = /<script>([\s\S]+)<\/script>/.exec(account)?.[1];
  assert.ok(script);

  class Element {
    classList = { add() {}, remove() {}, toggle() {} };
    textContent = "";
    onclick?: () => Promise<void>;
  }
  const elements = new Map<string, Element>();
  const el = (id: string) => {
    if (!elements.has(id)) elements.set(id, new Element());
    return elements.get(id)!;
  };
  const token = "b".repeat(32);
  let storedToken = token;
  let confirmed = false;
  const requests: string[] = [];
  await runInNewContext(script, {
    document: {
      getElementById: el,
    },
    window: { confirm: () => confirmed },
    sessionStorage: {
      getItem: () => storedToken,
      setItem: (_key: string, value: string) => { storedToken = value; },
      removeItem: () => { storedToken = ""; },
    },
    Headers,
    fetch: async (path: string, init: RequestInit) => {
      requests.push(path);
      assert.equal(new Headers(init.headers).get("authorization"), `Bearer ${token}`);
      if (path === "/api/auth/me") return Response.json({ user: { name: "Test User" } });
      assert.equal(path, "/api/auth/account");
      assert.equal(init.method, "DELETE");
      if (requests.length === 2) return Response.json({ error: "Transfer in progress" }, { status: 409 });
      return Response.json({ deleted: true });
    },
  });
  assert.deepEqual(requests, ["/api/auth/me"]);
  assert.match(el("auth-status").textContent, /Test User/);
  await el("delete-account-btn").onclick!();
  assert.equal(requests.length, 1);
  confirmed = true;
  await el("delete-account-btn").onclick!();
  assert.match(el("auth-status").textContent, /Transfer in progress/);
  assert.equal(storedToken, token);
  await el("delete-account-btn").onclick!();
  assert.deepEqual(requests, ["/api/auth/me", "/api/auth/account", "/api/auth/account"]);
  assert.equal(storedToken, "");
  assert.equal(el("auth-status").textContent, "Account deleted.");
});

test("download names preserve Unicode and fit filesystem filename limits", () => {
  assert.equal(buildDownloadName("Cafe\u0301/猫\\🐱", "pack-01.wastickers", "whatsapp"),
    "Café-猫-🐱-part-01.wastickers");
  assert.equal(buildDownloadName("...", "pack.stickerfiesta", "mobile"), "sticker-pack.stickerfiesta");
  assert.equal(buildDownloadName("CON.photo", "pack.stickerfiesta", "mobile"), "_CON.photo.stickerfiesta");
  const long = buildDownloadName("🐱".repeat(120), "pack-18.wastickers", "whatsapp");
  assert.match(long, /^🐱+-part-18\.wastickers$/u);
  assert.ok(Buffer.byteLength(long) <= 255);
});

test("web conversion provides split archives, a combined ZIP and PNG previews", async (t) => {
  const pack = await makePack("さくらと猫", 31);
  const { request, post, store } = await startWeb(t, {
    readPack: (source, reference, options) => source === "telegram" ? pack : readPack(source, reference, options),
  });
  const response = await post("/api/convert", {
    source: "telegram", reference: "https://t.me/addstickers/HolidaySet", receiver: "whatsapp",
  });
  assert.equal(response.status, 200);
  const result = await response.json() as {
    token: string; sticker_count: number; part_count: number;
    files: { url: string; download_name: string; part_number: number; sticker_count: number }[];
    bundle_url: string; previews: string[]; handoff: string; part_ranges: { first: number; last: number }[];
  };
  assert.equal(result.sticker_count, 31);
  assert.equal(result.part_count, 2);
  assert.equal(result.files.length, 2);
  assert.deepEqual(result.files.map((file) => [file.part_number, file.sticker_count]), [[1, 28], [2, 3]]);
  assert.deepEqual(result.part_ranges, [{ first: 1, last: 28 }, { first: 29, last: 31 }]);
  assert.equal(result.files[0].download_name, "さくらと猫-part-01.wastickers");
  assert.equal(result.previews.length, 31);
  assert.match(result.handoff, /^Open the ZIP in Sticker Fiesta to restore the whole collection\. For Sticker Maker.*unzip.*each pack.*WhatsApp/i);

  const parts: Uint8Array[] = [];
  for (const file of result.files) {
    const part = await request(file.url);
    assert.equal(part.status, 200);
    assert.match(part.headers.get("content-disposition") ?? "", /\.wastickers/);
    assert.ok(part.headers.get("content-disposition")?.includes("filename*=UTF-8''" + encodeURIComponent(file.download_name)));
    const bytes = new Uint8Array(await part.arrayBuffer());
    assert.equal(Number(part.headers.get("content-length")), bytes.length);
    const unpacked = unzipSync(bytes);
    assert.ok("title.txt" in unpacked);
    assert.equal(Object.keys(unpacked).filter((name) => /^\d+\.webp$/.test(name)).length, file.sticker_count);
    parts.push(bytes);
  }

  const bundle = await request(result.bundle_url);
  assert.equal(bundle.status, 200);
  assert.match(bundle.headers.get("content-disposition") ?? "", /-all\.zip/);
  assert.ok(bundle.headers.get("content-disposition")?.includes("filename*=UTF-8''" +
    encodeURIComponent("さくらと猫-whatsapp-all.zip")));
  const bundleHeaders = await request(result.bundle_url, { method: "HEAD" });
  assert.equal(bundleHeaders.status, 200);
  assert.equal(bundleHeaders.headers.get("content-type"), "application/zip");
  assert.equal(bundleHeaders.headers.get("content-disposition"), bundle.headers.get("content-disposition"));
  assert.equal(await bundleHeaders.text(), "");
  const bundleBytes = new Uint8Array(await bundle.arrayBuffer());
  assert.equal(bundle.headers.get("content-length"), String(bundleBytes.byteLength));
  assert.equal(bundleHeaders.headers.get("content-length"), String(bundleBytes.byteLength));
  const entries = unzipSync(bundleBytes);
  assert.deepEqual(Object.keys(entries), result.files.map((file) => file.download_name));
  for (const [index, file] of result.files.entries()) {
    assert.deepEqual(entries[file.download_name], parts[index]);
  }
  const restored = await request("/api/upload?filename=combined.zip&receiver=mobile", {
    method: "POST", body: bundleBytes, headers: { "Content-Type": "application/octet-stream" },
  });
  assert.equal(restored.status, 200);
  const { files: restoredFiles } = await restored.json() as { files: { url: string }[] };
  const mobile = await (await request(restoredFiles[0].url)).json() as {
    title: string; stickers: { data: string }[];
  };
  assert.equal(mobile.title, "さくらと猫");
  assert.equal(mobile.stickers.length, 31);
  const artwork = parts.flatMap((part) => Object.entries(unzipSync(part))
    .filter(([name]) => /^\d+\.webp$/.test(name))
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([, image]) => Buffer.from(image).toString("base64")));
  assert.deepEqual(mobile.stickers.map(({ data }) => data), artwork);

  const preview = await request(result.previews[0]);
  assert.equal(preview.status, 200);
  assert.equal(preview.headers.get("content-type"), "image/png");
  assert.deepEqual(Buffer.from(await preview.arrayBuffer()).subarray(0, 4), Buffer.from([137, 80, 78, 71]));

  const saved = store.getExport(result.token);
  assert.ok(saved);
  const damaged = Buffer.from(parts[0]);
  damaged[0] ^= 1;
  await writeFile(saved.files[0].path, damaged);
  for (const url of [result.files[0].url, result.bundle_url]) {
    const get = await request(url);
    await get.arrayBuffer();
    assert.equal(get.status, 404);
    const head = await request(url, { method: "HEAD" });
    assert.equal(head.status, 404);
    assert.equal(head.headers.get("content-disposition"), null);
  }
  const intact = await request(result.files[1].url);
  assert.equal(intact.status, 200);
  assert.deepEqual(new Uint8Array(await intact.arrayBuffer()), parts[1]);

  await writeFile(saved.files[0].path, Buffer.alloc(1));
  const missingFile = await request(result.files[0].url, { headers: { Accept: "application/json" } });
  assert.equal(missingFile.status, 404);
  assert.deepEqual(await missingFile.json(), { error: "Export file not found." });
  for (const url of [result.files[0].url, result.bundle_url, `/api/exports/${result.token}/file/%EA`]) {
    const navigation = await request(url, { headers: { Accept: "text/html,application/xhtml+xml,*/*;q=0.8" } });
    assert.equal(navigation.status, 404);
    assert.match(navigation.headers.get("content-type") ?? "", /^text\/html/);
    assert.equal(navigation.headers.get("vary"), "Accept");
    assert.equal(navigation.headers.get("cache-control"), "no-store");
    assert.equal(navigation.headers.get("referrer-policy"), "no-referrer");
    const page = await navigation.text();
    assert.match(page, /<h1>Download unavailable<\/h1>/);
    assert.match(page, /href="\/"[^>]*>Open Sticker Fiesta<\/a>/);
    assert.match(page, /Sync now.*export .* again/i);
    assert.ok(!page.includes(result.token));
  }
  const preferJson = await request(result.bundle_url, {
    headers: { Accept: "text/html;q=0.5,application/json" },
  });
  assert.deepEqual(await preferJson.json(), { error: "Export bundle not found." });
  assert.equal((await request(result.bundle_url)).status, 404);
  assert.deepEqual(store.getExport(result.token)?.files.map(({ name }) => name), [saved.files[1].name]);
  assert.equal(store.getExport(result.token)?.missing_file_count, 1);
  await rm(saved.files[0].path);
  assert.equal((await request(result.bundle_url)).status, 404);
  assert.equal((await request(result.files[1].url)).status, 200);

  await writeFile(saved.files[0].path, parts[0]);
  await rm(join(saved.directory!, "transfer.json"));
  assert.equal((await request(result.bundle_url)).status, 404);
  // Exports made before checksum manifests still use size checks.
  const legacyDb = new DatabaseSync(store.dbPath);
  try {
    legacyDb.prepare("UPDATE exports SET delivery_digest = NULL WHERE token = ?").run(result.token);
  } finally {
    legacyDb.close();
  }
  const legacyBundle = await request(result.bundle_url);
  assert.equal(legacyBundle.status, 200);
  assert.deepEqual(unzipSync(new Uint8Array(await legacyBundle.arrayBuffer())), entries);
});

test("the download recovery action returns to a transfer only when it is in browser history", async (t) => {
  const { request } = await startWeb(t);
  const missing = await request("/api/exports/missing_export_fixture/bundle.zip", {
    headers: { Accept: "text/html" },
  });
  assert.equal(missing.status, 404);
  const html = await missing.text();
  const script = /<script>([\s\S]+)<\/script>/.exec(html)?.[1];
  assert.ok(script, "Recovery page can return to the transfer that led to the download");
  assert.match(html, /href="\/"[^>]*>Open Sticker Fiesta<\/a>/);
  for (const [referrer, length, expected, otherTab] of [
    ["https://fiesta.example/", 2, true, false],
    ["https://fiesta.example/index.html#tracked-section", 3, true, false],
    ["", 2, false, false],
    ["https://elsewhere.example/", 2, false, false],
    ["https://fiesta.example/account", 2, false, false],
    ["https://fiesta.example/", 1, false, true],
  ] as const) {
    let wentBack = 0;
    let prevented = false;
    const anchor = { textContent: "Open Sticker Fiesta", onclick: undefined as ((event: object) => void) | undefined };
    const hint = { hidden: true };
    runInNewContext(script, {
      document: { referrer, getElementById: (id: string) => id === "return-to-original-tab" ? hint : anchor },
      location: { origin: "https://fiesta.example" },
      history: { length, back: () => wentBack++ },
      URL,
    });
    assert.equal(anchor.textContent, expected ? "Back to transfers" : "Open Sticker Fiesta");
    assert.equal(hint.hidden, !otherTab);
    const click = { button: 0, preventDefault: () => { prevented = true; } };
    anchor.onclick?.({ ...click, ctrlKey: true });
    assert.equal(wentBack, 0);
    assert.equal(prevented, false);
    anchor.onclick?.(click);
    assert.equal(wentBack, expected ? 1 : 0);
    assert.equal(prevented, expected);
  }
});

test("WhatsApp downloads distinguish the source sticker count from a padded archive", async (t) => {
  const { request } = await startWeb(t);
  const first = await makePng();
  const last = await makePng(1);
  for (const [sourceCount, filename, data] of [
    [1, "one.png", first],
    [2, "two.zip", zipSync({ "1.png": first, "2.png": last })],
    [3, "three.zip", zipSync({ "1.png": first, "2.png": last, "3.png": first })],
  ] as const) {
    const response = await request("/api/upload?" + new URLSearchParams({ filename, receiver: "whatsapp" }), {
      method: "POST", body: new Uint8Array(data),
    });
    assert.equal(response.status, 200);
    const result = await response.json() as { sticker_count: number; handoff: string; part_count: number;
      files: { url: string; part_number?: number; sticker_count: number }[] };
    assert.equal(result.sticker_count, sourceCount);
    assert.equal(result.part_count, 1);
    const [file] = result.files;
    assert.equal(file.part_number, undefined);
    assert.equal(file.sticker_count, 3);
    assert.equal(/repeats the last sticker/.test(result.handoff), sourceCount < 3);
    assert.doesNotMatch(result.handoff, /Open the ZIP in Sticker Fiesta/);
    const download = await request(file.url);
    assert.equal(download.status, 200);
    const files = unzipSync(new Uint8Array(await download.arrayBuffer()));
    assert.equal(Object.keys(files).filter((name) => name.endsWith(".webp")).length, file.sticker_count);
    if (sourceCount < 3) assert.deepEqual(files["003.webp"], files[`00${sourceCount}.webp`]);
  }
});

test("web uploads local artwork for both WhatsApp and Signal", async (t) => {
  const { request } = await startWeb(t);
  const png = await makePng();
  for (const [receiver, suffix] of [["whatsapp", /\.wastickers$/], ["signal", /-signal\.zip$/]] as const) {
    const response = await request(`/api/upload?filename=cat.png&receiver=${receiver}&title=My%20Cat`, {
      method: "POST", body: new Uint8Array(png), headers: { "Content-Type": "application/octet-stream" },
    });
    assert.equal(response.status, 200);
    const result = await response.json() as { title: string; files: { download_name: string }[] };
    assert.equal(result.title, "My Cat");
    assert.match(result.files[0].download_name, suffix);
  }
});

test("identical uploads produce the same mobile pack ID", async (t) => {
  const { request, store } = await startWeb(t);
  async function upload(data: Buffer) {
    const response = await request("/api/upload?filename=cat.png&receiver=mobile", {
      method: "POST", body: new Uint8Array(data),
    });
    assert.equal(response.status, 200);
    const result = await response.json() as { token: string; files: { url: string }[] };
    assert.equal(Object.hasOwn(result, "delivery_digest"), false);
    const saved = store.getExport(result.token)!;
    assert.match(saved.delivery_digest ?? "", /^[0-9a-f]{64}$/);
    assert.notEqual(saved.delivery_digest, saved.digest);
    const { files } = result;
    const archive = await request(files[0].url);
    assert.equal(archive.status, 200);
    assert.equal(archive.headers.get("content-type"), "application/vnd.stickerfiesta.pack+json");
    assert.match(archive.headers.get("content-disposition") ?? "", /\.stickerfiesta/);
    const metadata = await request(files[0].url, { method: "HEAD" });
    assert.equal(metadata.status, 200);
    for (const header of ["content-type", "content-length", "content-disposition"]) {
      assert.equal(metadata.headers.get(header), archive.headers.get(header));
    }
    assert.equal(await metadata.text(), "");
    return (await archive.json() as { id: string }).id;
  }
  const data = await makePng();
  const id = await upload(data);
  assert.match(id, /^[0-9a-f]{64}$/);
  assert.equal(await upload(data), id);
  assert.notEqual(await upload(await makePng(1)), id);
});

test("re-exporting a mobile backup keeps its collection ID through the web upload path", async (t) => {
  const { request } = await startWeb(t);
  async function upload(filename: string, receiver: string, data: Uint8Array<ArrayBuffer>, title?: string) {
    const query = new URLSearchParams({ filename, receiver });
    if (title) query.set("title", title);
    const response = await request("/api/upload?" + query, {
      method: "POST", body: data,
    });
    assert.equal(response.status, 200);
    const { files } = await response.json() as { files: { url: string }[] };
    const download = await request(files[0].url);
    assert.equal(download.status, 200);
    return new Uint8Array(await download.arrayBuffer());
  }
  const original = await upload("cat.png", "mobile", new Uint8Array(await makePng()));
  const saved = JSON.parse(new TextDecoder().decode(original));
  assert.match(saved.id, /^[0-9a-f]{64}$/);
  saved.cover = (await sharp(Buffer.from(saved.cover, "base64")).png({ compressionLevel: 0 }).toBuffer()).toString("base64");
  const file = new TextEncoder().encode(JSON.stringify(saved));
  const direct = JSON.parse(new TextDecoder().decode(await upload("renamed.stickerfiesta", "mobile", file, "Renamed pack")));
  assert.equal(direct.id, saved.id);
  assert.equal(direct.title, "Renamed pack");
  assert.equal(direct.cover === saved.cover, true, "Re-exports must preserve the original cover bytes.");
  assert.deepEqual(direct.stickers, saved.stickers);

  const portable = await upload("backup.stickerfiesta", "files", file);
  const restored = await upload("portable.zip", "mobile", portable);
  const restoredPack = JSON.parse(new TextDecoder().decode(restored));
  assert.equal(restoredPack.id, saved.id);
  assert.equal(restoredPack.cover === saved.cover, true, "Portable backups must preserve the original cover bytes.");
  assert.deepEqual(restoredPack.stickers, saved.stickers);
});

test("tracked downloads remain usable when preview storage is unavailable", async (t) => {
  const pack = await makePack("Offline Preview", 3);
  const { store, post, request } = await startWeb(t, { readPack: () => pack });
  await rmdir(store.previewsDir);
  await writeFile(store.previewsDir, "Preview storage blocked");

  const created = await post("/api/tracked", { source: "telegram", reference: "Fixture", receiver: "mobile" });
  assert.equal(created.status, 200);
  const result = await created.json() as { changed: boolean; error: string; tracked: { id: number };
    export: { token: string; files: { url: string }[]; previews: string[] } };
  assert.equal(result.error, "");
  assert.equal(result.changed, true);
  assert.deepEqual(result.export.previews, []);
  const archive = await request(result.export.files[0].url);
  assert.equal(archive.status, 200);
  assert.equal((await archive.json() as { stickers: unknown[] }).stickers.length, 3);

  await rm(store.previewsDir);
  const response = await post(`/api/tracked/${result.tracked.id}/sync`);
  assert.equal(response.status, 200);
  const recovered = await response.json() as typeof result;
  assert.equal(recovered.changed, false);
  assert.equal(recovered.export.token, result.export.token);
  assert.equal(recovered.export.previews.length, 3);
});

test("Discord guild links and IDs export the same mobile collection", async (t) => {
  const pack = await makePack("Guild stickers", 3);
  const { request, post } = await startWeb(t, { readPack: () => pack });
  async function exportedID(reference: string) {
    const response = await post("/api/convert", { source: "discord", reference, receiver: "mobile" });
    assert.equal(response.status, 200);
    const { files } = await response.json() as { files: { url: string }[] };
    const archive = await request(files[0].url);
    assert.equal(archive.status, 200);
    return (await archive.json() as { id: string }).id;
  }
  const id = await exportedID("42");
  assert.equal(await exportedID("https://discord.com/channels/42"), id);
  assert.equal(await exportedID("https://discord.com/channels/42/99"), id);
  assert.equal(await exportedID("Try this channel: <https://discord.com/channels/42/99>."), id);
  assert.equal(await exportedID("https://discord.com/channels/42/99/123"), id);
  assert.notEqual(await exportedID("42/11"), id);
});

test("Discord link aliases reuse tracked jobs and retain existing delivery state", async (t) => {
  const store = await makeStore(t);
  const chatId = "42";
  const source = store.addTracked("discord", "100", "whatsapp", { chatId });
  assert.equal(store.addTracked("discord", "https://discord.com/channels/100/15", "whatsapp", { chatId }).id, source.id);
  assert.equal(store.addTracked("discord", "https://discord.com/channels/100/15/27", "whatsapp", { chatId }).id, source.id);
  assert.notEqual(store.addTracked("discord", "100/11", "whatsapp", { chatId }).id, source.id);
  assert.notEqual(store.addTracked("discord", "https://discord.com/channels/100/15", "whatsapp", { chatId: "43" }).id, source.id);

  const recipient = store.addTracked("telegram", "Fixture", "discord", {
    chatId, target: "https://discord.com/channels/300/16",
  });
  assert.equal(recipient.target, "300");
  assert.equal(store.addTracked("telegram", "Fixture", "discord", { chatId, target: "300" }).id, recipient.id);

  const legacy = store.addTracked("discord", "200", "discord", { chatId, target: "400" });
  const db = new DatabaseSync(store.dbPath);
  try {
    db.prepare(`UPDATE tracked_packs SET reference = ?, target = ?, last_notified_digest = ? WHERE id = ?`)
      .run("https://discord.com/channels/200/17", "https://discord.com/channels/400/18", "sent", legacy.id);
  } finally {
    db.close();
  }
  const retargeted = store.addTracked("discord", "200", "discord", { target: "400", chatId });
  assert.equal(retargeted.id, legacy.id);
  assert.equal(retargeted.last_notified_digest, "sent");
  assert.equal(store.listTracked().length, 5);
});

test("Telegram and public WhatsApp aliases reuse tracking rules and their delivery history", async (t) => {
  const store = await makeStore(t);
  const chatId = "42";
  const telegram = store.addTracked("telegram", "https://t.me/addstickers/Fixture", "whatsapp", { chatId });
  assert.equal(telegram.reference, "Fixture");
  assert.equal(store.addTracked("telegram", "Fixture", "whatsapp", { chatId }).id, telegram.id);
  assert.equal(store.addTracked("telegram", "tg://addstickers?set=Fixture", "whatsapp", { chatId }).id, telegram.id);
  assert.notEqual(store.addTracked("telegram", "Fixture", "whatsapp", { chatId: "43" }).id, telegram.id);
  const whatsapp = store.addTracked("whatsapp", "https://wa.me/stickerpack/Fixture", "mobile", { chatId });
  assert.equal(store.addTracked("whatsapp", "WA.ME/stickerpack/Fixture", "mobile", { chatId }).id, whatsapp.id);
  assert.equal(store.addTracked("whatsapp", "https://api.whatsapp.com/stickerpack/Fixture/?source=share",
    "mobile", { chatId }).id, whatsapp.id);

  const invalid = store.addTracked("telegram", "OldInvalid", "whatsapp", { chatId });
  const legacy = store.addTracked("telegram", "LegacyPack", "whatsapp", { chatId });
  const db = new DatabaseSync(store.dbPath);
  try {
    const edit = db.prepare("UPDATE tracked_packs SET reference = ?, last_notified_digest = ? WHERE id = ?");
    edit.run("https://example.test/invalid", "", invalid.id);
    edit.run("https://telegram.me/addstickers/LegacyPack", "delivered", legacy.id);
    edit.run("https://www.whatsapp.com/stickerpack/Fixture/?source=share", "sent", whatsapp.id);
  } finally {
    db.close();
  }
  const reused = store.addTracked("telegram", "LegacyPack", "whatsapp", { chatId });
  assert.equal(reused.id, legacy.id);
  assert.equal(reused.last_notified_digest, "delivered");
  const reusedWhatsApp = store.addTracked("whatsapp", "https://wa.me/stickerpack/Fixture", "mobile", { chatId });
  assert.equal(reusedWhatsApp.id, whatsapp.id);
  assert.equal(reusedWhatsApp.last_notified_digest, "sent");
  assert.equal(store.listTracked().length, 5);
});

test("web exports and tracks shorthand WhatsApp links as the same public pack", async (t) => {
  const pack = await makePack("Public fixture", 3);
  const readPack = t.mock.fn(() => pack);
  const { post, store } = await startWeb(t, { readPack });
  const input = { source: "whatsapp", reference: "WA.ME/stickerpack/Fixture", receiver: "mobile" };
  const canonical = "https://wa.me/stickerpack/Fixture";
  assert.equal((await post("/api/convert", input)).status, 200);
  for (const reference of [input.reference, "https://api.whatsapp.com/stickerpack/Fixture/?source=share"]) {
    const result = await post("/api/tracked", { ...input, reference });
    assert.equal(result.status, 200);
    const { tracked, error } = await result.json() as { tracked: { reference: string }; error: string };
    assert.equal(error, "");
    assert.equal(tracked.reference, canonical);
  }
  assert.equal(store.listTracked().length, 1);
  assert.deepEqual(readPack.mock.calls.map(({ arguments: args }) => args.slice(0, 2)),
    Array.from({ length: 3 }, () => ["whatsapp", canonical]));
  assert.equal((await post("/api/convert", {
    ...input, reference: "http://wa.me/stickerpack/Fixture",
  })).status, 400);
  assert.equal(readPack.mock.callCount(), 3);
});

test("Matrix aliases reuse tracked rules and skip publication from legacy duplicates", async (t) => {
  const pack = await makePack("Matrix artwork", 1);
  const readPack = t.mock.fn(() => pack);
  const executeTransfer = t.mock.fn(() => [null, "$matrix-event"] as [null, string]);
  const store = await makeStore(t, { readPack, executeTransfer });
  const chatId = "42";
  const source = "matrix:!Source:example.test#cats%23dogs";
  const target = "!Destination:example.test";
  const active = store.addTracked("matrix", source, "matrix", { target, chatId });
  const sourcedAlias = "%21Source%3Aexample.test#cats#dogs";
  const targetAlias = "matrix:%21Destination%3Aexample.test#";
  assert.equal(store.addTracked("matrix", sourcedAlias, "matrix", { target: targetAlias, chatId }).id, active.id);
  const named = store.addTracked("matrix", source, "matrix", { target: target + "#Pack", chatId });
  assert.notEqual(named.id, active.id);
  assert.notEqual(store.addTracked("matrix", source, "matrix", { target: target + "#pack", chatId }).id, named.id);
  assert.notEqual(store.addTracked("matrix", source, "matrix", { target, chatId: "43" }).id, active.id);
  assert.notEqual(store.addTracked("matrix", source.replace("%23", "%2523"), "matrix", { target, chatId }).id, active.id);

  const previous = store.addTracked("matrix", "matrix:!Legacy:example.test", "matrix", { target, chatId });
  const db = new DatabaseSync(store.dbPath);
  let token: string;
  try {
    db.prepare("UPDATE tracked_packs SET target = ? WHERE id = ?").run(targetAlias, previous.id);
    const before = await store.syncTracked(previous.id);
    assert.ok(before.export);
    token = before.export.token;
    db.prepare("UPDATE tracked_packs SET reference = ?, last_notified_digest = ? WHERE id = ?")
      .run(sourcedAlias, "sent", previous.id);
  } finally {
    db.close();
  }
  const skipped = await store.syncTracked(previous.id);
  assert.equal(skipped.duplicateOf, active.id);
  assert.equal(readPack.mock.callCount(), 1);
  assert.equal(executeTransfer.mock.callCount(), 1);
  assert.equal(store.getTracked(previous.id)?.last_export_token, token);
  assert.equal(store.getTracked(previous.id)?.last_notified_digest, "sent");

  assert.equal((await store.syncTracked(active.id)).changed, true);
  assert.equal(executeTransfer.mock.callCount(), 2);
  assert.equal(store.removeTracked(active.id, { chatId }), "removed");
  assert.equal(store.addTracked("matrix", source, "matrix", { target, chatId }).id, previous.id);
  assert.equal((await store.syncTracked(previous.id)).error, "");
  assert.equal(executeTransfer.mock.callCount(), 2);
  assert.throws(() => store.addTracked("matrix", "#not-a-room:example.test", "whatsapp"), /Matrix room ID/);
  assert.throws(() => store.addTracked("matrix", source, "matrix", { target: target + "#.." }), /dot-only/);
});

test("legacy aliases skip duplicate publication and resume after the active rule is removed", async (t) => {
  const pack = await makePack("Guild stickers", 1);
  const readPack = t.mock.fn(() => pack);
  const executeTransfer = t.mock.fn(() => [null, "https://discord.com/channels/42"] as [null, string]);
  const { store, request, post } = await startWeb(t, { readPack, executeTransfer }, { requireAuth: true });
  const session = store.approveAuthChallenge(store.createAuthChallenge().nonce, { id: 42 });
  assert.ok(session);
  const headers = { Authorization: `Bearer ${session.session_token}` };
  const target = "42";
  const active = store.addTracked("telegram", "Fixture", "discord", { target, chatId: "42" });
  const previous = store.addTracked("telegram", "OldAlias", "discord", { target, chatId: "42" });
  const oldExport = (await store.syncTracked(previous.id)).export;
  assert.ok(oldExport);
  const database = new DatabaseSync(store.dbPath);
  try {
    database.prepare("UPDATE tracked_packs SET reference = ?, target = ?, last_notified_digest = ? WHERE id = ?")
      .run("https://t.me/addstickers/Fixture", "https://discord.com/channels/42/99", "delivered", previous.id);
  } finally {
    database.close();
  }
  const manual = await post(`/api/tracked/${previous.id}/sync`, undefined, headers);
  assert.equal(manual.status, 409);
  assert.match((await manual.json() as { error: string }).error, new RegExp(`Duplicate of tracked pack #${active.id}`));
  assert.equal(readPack.mock.callCount(), 1);

  const batch = await post("/api/tracked/sync-all", undefined, headers);
  assert.deepEqual(await batch.json(), { checked: 1, updated: 1, failed: 0, duplicates: 1 });
  const duplicate = store.getTracked(previous.id);
  assert.equal(duplicate?.last_export_token, oldExport.token);
  assert.equal(duplicate?.last_notified_digest, "delivered");
  assert.equal(executeTransfer.mock.callCount(), 2);

  const client = new FakeBotClient();
  await new StickerFiestaBot(store, client).handleUpdate(update({ chat: { id: 42 }, text: "/sync" }));
  assert.match(client.messages.at(-1)?.text ?? "", /Skipped 1 duplicate rule/);
  assert.equal(executeTransfer.mock.callCount(), 2);

  assert.equal((await request(`/api/tracked/${active.id}`, { method: "DELETE", headers })).status, 200);
  const resumed = await post(`/api/tracked/${previous.id}/sync`, undefined, headers);
  assert.equal(resumed.status, 200);
  assert.equal(store.getTracked(previous.id)?.last_error, "");
  assert.equal(readPack.mock.callCount(), 4);
});

test("malformed Discord tracking rules are rejected before saving or fetching a source", async (t) => {
  const readPack = t.mock.fn(() => { throw new Error("Unexpected source fetch"); });
  const { store, post } = await startWeb(t, { readPack });
  for (const [input, message] of [
    [{ source: "discord", reference: "https://discord.com/channels/@me/42", receiver: "whatsapp" },
      /use a Discord server link, server ID, or SERVER_ID\/STICKER_ID/i],
    [{ source: "telegram", reference: "Fixture", receiver: "discord", target: "42/99" },
      /use a Discord server link or server ID as the destination/i],
  ] as const) {
    const response = await post("/api/tracked", input);
    assert.equal(response.status, 400);
    assert.match((await response.json() as { error: string }).error, message);
  }
  const client = new FakeBotClient();
  await new StickerFiestaBot(store, client).handleUpdate(update({ text: "/track Fixture discord 42/99" }));
  assert.match(client.messages[0]?.text ?? "", /use a Discord server link or server ID as the destination/i);
  assert.deepEqual(store.listTracked(), []);
  assert.equal(readPack.mock.callCount(), 0);
});

test("one-time publishers stay available outside tracked sync", async (t) => {
  const pack = await makePack("Fixture", 1);
  const readPack = t.mock.fn(() => pack);
  const executeTransfer = t.mock.fn(() => [null, "Published fixture"] as [null, string]);
  const { store, post } = await startWeb(t, { readPack, executeTransfer });
  const input = { source: "telegram", reference: "Fixture", target: "42/fixture_by_bot" };
  for (const receiver of ["telegram", "slack-api", "teams-api", "giphy-api"]) {
    const response = await post("/api/tracked", { ...input, receiver });
    assert.equal(response.status, 400, receiver);
    assert.match((await response.json() as { error: string }).error, /one-time|Update Existing Set/i);
  }
  const client = new FakeBotClient();
  await new StickerFiestaBot(store, client).handleUpdate(update({ text: "/track Fixture telegram 42/fixture_by_bot" }));
  assert.match(client.messages[0]?.text ?? "", /Update Existing Set/i);
  assert.deepEqual(store.listTracked(), []);
  assert.equal(readPack.mock.callCount(), 0);

  await rmdir(store.previewsDir);
  await writeFile(store.previewsDir, "Preview storage blocked");
  const oneTime = await post("/api/convert", { ...input, receiver: "telegram" });
  assert.equal(oneTime.status, 200);
  assert.equal((await oneTime.json() as { publish_result: string }).publish_result, "Published fixture");
  const tracked = await post("/api/tracked", { ...input, receiver: "telegram-update" });
  assert.equal(tracked.status, 200);
  const [item] = store.listTracked();
  assert.equal(item.receiver, "telegram-update");
  assert.equal(executeTransfer.mock.callCount(), 2);
  assert.ok(item.last_export_token);
  assert.equal(item.last_publish_result, "Published fixture");

  await rm(store.previewsDir);
  const recovered = await post(`/api/tracked/${item.id}/sync`);
  assert.equal(recovered.status, 200);
  const checked = await recovered.json() as { changed: boolean; export: { token: string; previews: string[] } };
  assert.equal(checked.changed, false);
  assert.equal(checked.export.token, item.last_export_token);
  assert.equal(checked.export.previews.length, 1);
  assert.equal(executeTransfer.mock.callCount(), 2);

  const database = new DatabaseSync(store.dbPath);
  try {
    database.prepare("UPDATE tracked_packs SET receiver = ? WHERE id = ?").run("giphy-api", item.id);
  } finally {
    database.close();
  }
  const legacySync = await store.syncTracked(item.id);
  assert.match(legacySync.error, /one-time/i);
  assert.equal(legacySync.tracked.last_export_token, item.last_export_token);
  assert.equal(readPack.mock.callCount(), 3);
  assert.equal(executeTransfer.mock.callCount(), 2);
});

test("shared tracker connections skip an active sync without republishing", async (t) => {
  const pack = await makePack("Guild stickers", 1);
  const started = Promise.withResolvers<void>();
  const release = Promise.withResolvers<void>();
  let published = 0;
  const deps: FiestaStoreDeps = {
    readPack: () => pack,
    executeTransfer: async () => {
      if (++published === 1) {
        started.resolve();
        await release.promise;
      }
      return [null, "https://discord.com/channels/42"];
    },
  };
  const { store, request } = await startWeb(t, deps);
  const worker = new FiestaStore(store.root, deps);
  const item = store.addTracked("telegram", "Fixture", "discord", { target: "42" });
  const route = `/api/tracked/${item.id}/sync`;
  const pending = worker.syncTracked(item.id);
  try {
    await started.promise;
    const overlapping = await request(route, { method: "POST" });
    assert.equal(overlapping.status, 409);
    const active = await overlapping.json() as { error: string; busy: boolean };
    assert.match(active.error, /already syncing/i);
    assert.equal(active.busy, true);
    assert.equal(store.getTracked(item.id)?.last_error, "");
    assert.equal(published, 1);
    const other = store.addTracked("telegram", "OtherFixture", "discord", { target: "43" });
    assert.equal((await store.syncTracked(other.id)).changed, true);
    const batch = await request("/api/tracked/sync-all", { method: "POST" });
    assert.deepEqual(await batch.json(), { checked: 1, updated: 0, failed: 0, in_progress: 1 });
  } finally {
    release.resolve();
    await pending;
    worker.close();
  }
  assert.equal((await pending).changed, true);
  const finished = await request(route, { method: "POST" });
  assert.equal(finished.status, 200);
  assert.equal((await finished.json() as { changed: boolean }).changed, false);
  assert.equal(published, 2);

  const stopped = spawn(process.execPath, ["-e", ""], { stdio: "ignore" });
  const stoppedPid = stopped.pid;
  assert.ok(stoppedPid);
  assert.deepEqual(await once(stopped, "exit"), [0, null]);
  const database = new DatabaseSync(store.dbPath);
  try {
    database.prepare("INSERT INTO tracked_sync_work VALUES (?, ?, ?)").run(item.id, hostname(), stoppedPid);
    const recovered = await request(route, { method: "POST" });
    assert.equal(recovered.status, 200);
    assert.equal((await recovered.json() as { changed: boolean }).changed, false);
    assert.equal(published, 2);
    assert.equal(database.prepare("SELECT 1 FROM tracked_sync_work WHERE tracked_id = ?").get(item.id), undefined);
  } finally {
    database.close();
  }
});

test("a crashed worker with another hostname releases sync and account work", async (t) => {
  const pack = await makePack("Restart fixture", 3);
  const { store, request } = await startWeb(t, { readPack: () => pack }, { requireAuth: true });
  const accountId = 42;
  const session = store.approveAuthChallenge(store.createAuthChallenge().nonce, { id: accountId });
  assert.ok(session);
  const token = session.session_token;
  const headers = { Authorization: `Bearer ${token}` };
  const item = store.addTracked("telegram", "Fixture", "whatsapp", { chatId: `web:${accountId}` });
  const initial = await store.syncTracked(item.id);
  assert.ok(initial.export);
  const filename = initial.export.files[0].name;
  const download = `/api/exports/${initial.export.token}/file/${encodeURIComponent(filename)}`;
  const original = Buffer.from(await (await request(download, { headers })).arrayBuffer());
  const workerSource = `
    import os from "node:os";
    import { syncBuiltinESMExports } from "node:module";
    os.hostname = () => "previous-container";
    syncBuiltinESMExports();
    const { FiestaStore } = await import(${JSON.stringify(new URL("../src/tracker.ts", import.meta.url).href)});
    const { readArchive } = await import(${JSON.stringify(new URL("../src/archives.ts", import.meta.url).href)});
    const worker = new FiestaStore(process.argv[1], {
      readPack: () => readArchive(${JSON.stringify(fileURLToPath(new URL("../assets/release-demo/Fiesta-Tickets.stickerfiesta", import.meta.url)))}),
      async executeTransfer() {
        process.stdout.write("worker ready\\n");
        await new Promise(resolve => setTimeout(resolve, 60000));
        throw new Error("The test should stop the worker first.");
      },
    });
    await worker.syncTracked(Number(process.argv[2]));
  `;
  const worker = spawn(process.execPath, ["--input-type=module", "-e", workerSource, store.root, String(item.id)],
    { stdio: ["ignore", "pipe", "ignore"] });
  const exited = once(worker, "exit");
  const route = `/api/tracked/${item.id}/sync`;
  try {
    await Promise.race([
      once(worker.stdout, "data"),
      exited.then(() => { throw new Error("The test worker stopped before acquiring its lock."); }),
    ]);
    assert.equal((await request(route, { method: "POST", headers })).status, 409);
    assert.equal(store.deleteAccount(token), "active");
  } finally {
    worker.kill("SIGKILL");
    await exited;
  }
  const surviving = await request(download, { headers });
  assert.equal(surviving.status, 200);
  assert.deepEqual(Buffer.from(await surviving.arrayBuffer()), original);
  const recovered = await request(route, { method: "POST", headers });
  assert.equal(recovered.status, 200);
  assert.equal((await recovered.json() as { changed: boolean }).changed, false);
  assert.equal(store.deleteAccount(token), "deleted");
});

test("web and Telegram keep a tracked pack while another worker is publishing it", async (t) => {
  const pack = await makePack("Guild stickers", 1);
  const publishing = Promise.withResolvers<void>();
  const finish = Promise.withResolvers<void>();
  const deps: FiestaStoreDeps = {
    readPack: () => pack,
    executeTransfer: async () => {
      publishing.resolve();
      await finish.promise;
      return [null, "https://discord.com/channels/42"];
    },
  };
  const { store, request } = await startWeb(t, deps, { requireAuth: true });
  const login = (id: number) => {
    const session = store.approveAuthChallenge(store.createAuthChallenge().nonce, { id });
    assert.ok(session);
    return { Authorization: `Bearer ${session.session_token}` };
  };
  const owner = login(42);
  const other = login(43);
  const item = store.addTracked("telegram", "Fixture", "discord", { chatId: "42", target: "42" });
  const remove = (headers: Record<string, string>) =>
    request(`/api/tracked/${item.id}`, { method: "DELETE", headers });
  const client = new FakeBotClient();
  const bot = new StickerFiestaBot(store, client);
  const untrack = (id: number) => bot.handleUpdate(update({
    chat: { id }, from: { id }, text: `/untrack ${item.id}`,
  }));
  const worker = new FiestaStore(store.root, deps);
  const pending = worker.syncTracked(item.id);
  try {
    await publishing.promise;
    assert.equal((await remove(other)).status, 404);
    await untrack(43);
    assert.match(client.messages.at(-1)?.text ?? "", /was not found/);
    const busy = await remove(owner);
    assert.equal(busy.status, 409);
    assert.match((await busy.json() as { error: string }).error, /wait for this pack/i);
    await untrack(42);
    assert.match(client.messages.at(-1)?.text ?? "", /wait for this pack/i);
    assert.ok(store.getTracked(item.id));
  } finally {
    finish.resolve();
    await pending;
    worker.close();
  }
  assert.equal((await pending).changed, true);
  const removed = await remove(owner);
  assert.equal(removed.status, 200);
  assert.equal(store.getTracked(item.id), null);
});

test("web uploads offer a choice of creator packs and export only the selected pack", async (t) => {
  let uploadedPath = "";
  const { request, post, store } = await startWeb(t, {
    readPack(source, reference, options) {
      uploadedPath = reference;
      return readPack(source, reference, options);
    },
  });
  const authorization = (id: number) => {
    const session = store.approveAuthChallenge(store.createAuthChallenge().nonce, { id });
    assert.ok(session?.session_token);
    return { Authorization: `Bearer ${session.session_token}` };
  };
  const owner = authorization(42);
  const otherSession = authorization(42);
  const png = await makePng();
  const webp = await sharp(png).webp().toBuffer();
  const json = (value: object) => Buffer.from(JSON.stringify(value));
  const creator = zipSync({
    "nested/contents.json": json({ sticker_packs: [
      { identifier: "first", name: "Shared title", stickers: [{ image_file: "01.webp", emojis: ["🔴"] }] },
      { identifier: "second#pack", name: "Shared title", tray_image_file: "tray.png", stickers: [
        { image_file: "01.webp", emojis: ["🟢"] }, { image_file: "01.webp", emojis: ["🔥"] },
      ] },
    ] }),
    "nested/first/01.webp": await sharp(await makePng(2)).webp().toBuffer(),
    "nested/second#pack/01.webp": webp,
    "nested/second#pack/tray.png": png,
  });
  const xcode = zipSync(Object.fromEntries(["First", "Second"].flatMap((name) => {
    const folder = `Catalog.xcstickers/${name}.stickerpack`;
    return [
      [folder + "/Contents.json", json({ stickers: [{ filename: "Item.sticker" }] })],
      [folder + "/Item.sticker/Contents.json", json({ properties: { filename: "art.png" } })],
      [folder + "/Item.sticker/art.png", png],
    ];
  })));
  const creatorChoices = [{ id: "first", label: "Shared title (first)", sticker_count: 1 },
    { id: "second#pack", label: "Shared title (second#pack)", sticker_count: 2 }];
  for (const [source, data, choices, expectedTitle, filename] of [
    ["whatsapp", creator, creatorChoices, "Shared title", "multi#pack.zip"],
    ["whatsapp", creator, creatorChoices, "Shared title", "multi#pack.wastickers"],
    ["files", xcode, [{ id: "Catalog.xcstickers/First.stickerpack", label: "First", sticker_count: 1 },
      { id: "Catalog.xcstickers/Second.stickerpack", label: "Second", sticker_count: 1 }], "Second", "multi#pack.zip"],
  ] as const) {
    const upload = (selection = "") => request("/api/upload?" + new URLSearchParams({
      filename, source, receiver: "mobile", ...(selection && { selection }),
    }), { method: "POST", body: new Uint8Array(data) });
    const chosen = await upload(choices[1].id);
    assert.equal(chosen.status, 200);
    const selection = await upload();
    assert.equal(selection.status, 422);
    assert.deepEqual((await selection.json() as { pack_choices: unknown }).pack_choices, choices);

    const invalid = await upload("unavailable");
    assert.equal(invalid.status, 400);
    const result = await chosen.json() as { title: string; sticker_count: number; files: { url: string }[] };
    assert.equal(result.title, expectedTitle);
    assert.equal(result.sticker_count, choices[1].sticker_count);
    const download = await request(result.files[0].url);
    assert.equal(download.status, 200);
    if (source === "whatsapp") {
      const pack = await download.json() as { stickers: { emojis: string[] }[] };
      assert.deepEqual(pack.stickers.map(({ emojis }) => emojis), [["🟢"], ["🔥"]]);
    }

    const staged = await request("/api/upload?" + new URLSearchParams({
      filename, source, receiver: "mobile", hold_for_selection: "1",
    }), { method: "POST", headers: owner, body: new Uint8Array(data) });
    assert.equal(staged.status, 422);
    const { upload_token: token } = await staged.json() as { upload_token: string };
    assert.match(token, /^[\w-]{24}$/);
    const retainedPath = uploadedPath;
    await access(retainedPath);
    const select = (selection: string, headers = owner) => post("/api/upload/select", {
      upload_token: token, selection, receiver: "mobile",
    }, headers);
    assert.equal((await select(choices[1].id, otherSession)).status, 404);
    assert.equal((await select("unavailable")).status, 400);
    const attempts = await Promise.all([select(choices[1].id), select(choices[1].id)]);
    assert.deepEqual(attempts.map(({ status }) => status).sort(), [200, 409]);
    const resumed = attempts.find(({ ok }) => ok)!;
    assert.equal(resumed.status, 200);
    const resumedExport = await resumed.json() as { title: string; upload_token: string };
    assert.equal(resumedExport.title, expectedTitle);
    assert.equal(resumedExport.upload_token, token);
    assert.equal(uploadedPath, retainedPath);
    await access(retainedPath);
    assert.equal((await select(choices[1].id)).status, 409);

    const remaining = await select(choices[0].id);
    assert.equal(remaining.status, 200);
    const remainingExport = await remaining.json() as { sticker_count: number; upload_token?: string };
    assert.equal(remainingExport.sticker_count, choices[0].sticker_count);
    assert.equal(remainingExport.upload_token, undefined);
    assert.equal(uploadedPath, retainedPath);
    await assert.rejects(access(retainedPath), { code: "ENOENT" });
  }
  const abandoned = await request("/api/upload?filename=abandoned.zip&hold_for_selection=1", {
    method: "POST", headers: owner, body: new Uint8Array(creator),
  });
  assert.equal(abandoned.status, 422);
  assert.ok((await abandoned.json() as { upload_token?: string }).upload_token);
  const abandonedPath = uploadedPath;
  await access(abandonedPath);
  assert.equal((await post("/api/auth/logout", undefined, owner)).status, 200);
  await assert.rejects(access(abandonedPath), { code: "ENOENT" });
});

test("identically named archive packs with identical artwork keep distinct mobile collection IDs", async (t) => {
  const { request, post } = await startWeb(t);
  const png = await makePng();
  const webp = await sharp(png).webp().toBuffer();
  const json = (value: object) => Buffer.from(JSON.stringify(value));
  const creatorIDs = ["red-folder", "green-folder"];
  const creator = zipSync({
    "contents.json": json({ sticker_packs: creatorIDs.map((identifier) => ({
      identifier, name: "Shared title", stickers: [{ image_file: "tile.webp", emojis: ["🎉"] }],
    })) }),
    "tile.webp": webp,
  });
  const catalogIDs = ["First.xcstickers/Shared title.stickerpack", "Second.xcstickers/Shared title.stickerpack"];
  const catalog = zipSync(Object.fromEntries(catalogIDs.flatMap((id) => [
    [id + "/Contents.json", json({ stickers: [{ filename: "Tile.sticker" }] })],
    [id + "/Tile.sticker/Contents.json", json({ properties: { filename: "tile.png" } })],
    [id + "/Tile.sticker/tile.png", png],
  ])));
  for (const [source, archive, choices] of [
    ["whatsapp", creator, creatorIDs], ["files", catalog, catalogIDs],
  ] as const) {
    async function readExport(upload: Response) {
      assert.equal(upload.status, 200);
      const result = await upload.json() as { files: Array<{ url: string }> };
      const response = await request(result.files[0].url);
      assert.equal(response.status, 200);
      return await response.json() as { id: string; title: string; stickers: unknown[] };
    }

    async function exportPack(selection: string, filename = "creator.zip") {
      const upload = await request("/api/upload?" + new URLSearchParams({ source, filename, selection, receiver: "mobile" }),
        { method: "POST", body: new Uint8Array(archive) });
      return readExport(upload);
    }

    const first = await exportPack(choices[0]);
    const second = await exportPack(choices[1]);
    assert.equal(first.title, second.title);
    assert.deepEqual(first.stickers, second.stickers);
    assert.notEqual(first.id, second.id, source);
    assert.equal((await exportPack(choices[0], "renamed.zip")).id, first.id);

    const staged = await request("/api/upload?" + new URLSearchParams({
      source, filename: "renamed.zip", receiver: "mobile", hold_for_selection: "1",
    }), { method: "POST", body: new Uint8Array(archive) });
    assert.equal(staged.status, 422);
    const { upload_token } = await staged.json() as { upload_token: string };
    const resumed = await readExport(await post("/api/upload/select", {
      upload_token, selection: choices[0], receiver: "mobile",
    }));
    assert.equal(resumed.id, first.id);
  }
});

test("temporary upload choices expire five minutes after the first upload", async (t) => {
  const directory = await temporaryDirectory(t);
  const path = join(directory, "pack.zip");
  await writeFile(path, "upload");
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const uploads = new PendingArchiveUploads();
  const archive = { directory, path, bytes: 6, source: "files", ownerId: undefined,
    sessionToken: "", selections: new Set(["chosen", "another"]) };
  const token = uploads.hold(archive);
  assert.ok(token);
  t.mock.timers.tick(5 * 60 * 1000 - 1);
  await assert.rejects(uploads.use(token, "", "other", async () => assert.fail("Invalid selection")), /not in this archive/);
  assert.deepEqual(await uploads.use(token, "", "chosen", async () => "first export"),
    { status: "converted", result: "first export", hasRemaining: true });
  t.mock.timers.tick(1);
  assert.equal(await uploads.use(token, "", "another", async () => assert.fail("Expired upload")), undefined);
  await uploads.close();
  assert.equal(uploads.hold(archive), undefined);
});

test("signing out during an archive selection retires it without interrupting the active read", async (t) => {
  const directory = await temporaryDirectory(t);
  const path = join(directory, "pack.zip");
  await writeFile(path, "upload");
  const uploads = new PendingArchiveUploads();
  t.after(() => uploads.close());
  const token = uploads.hold({ directory, path, bytes: 6, source: "files", ownerId: 42,
    sessionToken: "fixture-session", selections: new Set(["chosen", "another"]) });
  assert.ok(token);
  const conversion = Promise.withResolvers<string>();
  const active = uploads.use(token, "fixture-session", "chosen", () => conversion.promise);
  await uploads.discardSession("fixture-session");
  await access(path);
  assert.equal(await uploads.use(token, "fixture-session", "another", async () => assert.fail("Revoked upload")), undefined);
  conversion.resolve("converted pack");
  assert.deepEqual(await active, { status: "converted", result: "converted pack", hasRemaining: false });
  await assert.rejects(access(path), { code: "ENOENT" });
});

test("uploads use the selected WhatsApp chat or LINE creator ZIP parser", async (t) => {
  const { request } = await startWeb(t);
  const photo = await makePng();
  const sticker = await sharp(await makePng(1)).webp().toBuffer();
  const whatsapp = zipSync({ "IMG-001.png": photo, "STK-20260101-WA0001.webp": sticker });
  const line = zipSync({ "main.png": photo, "tab.png": photo, "01.png": photo });
  const iosChat = zipSync({
    "export/_chat.txt": Buffer.from("Chat transcript"), "export/IMG-001.png": photo,
    "export/00000006-STICKER-2026-01-01.webp": sticker,
  });
  const androidChat = zipSync({
    "WhatsApp Chat with Fixture.txt": Buffer.from("Chat transcript"), "IMG-001.png": photo,
    "STK-20260101-WA0001.webp": sticker,
  });
  const localizedChat = zipSync({
    "export/Chat de WhatsApp con Fiesta.txt": Buffer.from("Conversación de prueba"),
    "export/IMG-20260101-WA0002.png": photo,
    "export/STK-20260101-WA0001.webp": sticker,
  });
  const artwork = zipSync({
    "WhatsApp sticker artwork notes.txt": Buffer.from("Artwork from my collection"),
    "Sticker-001.webp": sticker, "Artwork-002.png": photo,
  });
  for (const [source, data, count] of [
    ["files", whatsapp, 2], ["whatsapp", whatsapp, 1], ["line", line, 1],
    ["files", iosChat, 1], ["files", androidChat, 1], ["files", localizedChat, 1],
    ["files", artwork, 2],
  ] as const) {
    const response = await request(`/api/upload?filename=pack.zip&source=${source}`, { method: "POST", body: new Uint8Array(data) });
    assert.equal(response.status, 200);
    const exportData = await response.json() as { sticker_count: number };
    assert.equal(exportData.sticker_count, count);
  }
  const withoutStickers = await request("/api/upload?filename=pack.zip", {
    method: "POST", body: zipSync({ "_chat.txt": Buffer.from("Chat transcript"), "IMG-001.png": photo }),
  });
  assert.equal(withoutStickers.status, 400);
  assert.match((await withoutStickers.json() as { error: string }).error, /no recognizable WhatsApp sticker attachments/);
  const localizedWithoutStickers = await request("/api/upload?filename=pack.zip", {
    method: "POST", body: zipSync({
      "Chat de WhatsApp con Fiesta.txt": Buffer.from("Conversación de prueba"),
      "IMG-20260101-WA0002.png": photo,
    }),
  });
  assert.equal(localizedWithoutStickers.status, 400);
  assert.match((await localizedWithoutStickers.json() as { error: string }).error, /no recognizable WhatsApp sticker attachments/);
  const unsupported = await request("/api/upload?filename=pack.zip&source=telegram", {
    method: "POST", body: new Uint8Array(whatsapp),
  });
  assert.equal(unsupported.status, 400);
});

test("auth sessions expire at 30 days, including sessions from the old database schema", async (t) => {
  const now = Date.now();
  const ttl = 30 * 24 * 60 * 60;
  t.mock.timers.enable({ apis: ["Date"], now });
  const root = await temporaryDirectory(t);
  const legacyToken = "a".repeat(32);
  const database = new DatabaseSync(join(root, "fiesta.sqlite3"));
  database.exec(`
    CREATE TABLE auth_sessions (
      token TEXT PRIMARY KEY, telegram_user_id INTEGER NOT NULL, telegram_username TEXT NOT NULL DEFAULT '',
      telegram_name TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL, last_used_at INTEGER NOT NULL
    );
  `);
  const created = Math.floor(now / 1000);
  database.prepare("INSERT INTO auth_sessions VALUES (?, 42, '', '', ?, ?)").run(legacyToken, created, created);
  database.close();
  const store = new FiestaStore(root);
  try {
    const { nonce } = store.createAuthChallenge();
    const session = store.approveAuthChallenge(nonce, { id: 42 });
    assert.ok(session);
    t.mock.timers.tick(ttl * 1000 - 1_000);
    for (const token of [legacyToken, session.session_token]) assert.equal(store.getAuthSession(token)?.user.id, 42);
    t.mock.timers.tick(1_000);
    for (const token of [legacyToken, session.session_token]) assert.equal(store.getAuthSession(token), null);
  } finally {
    store.close();
  }
});

test("signed-in accounts have separate tracker entries and export storage", async (t) => {
  const pack = await makePack("Shared artwork", 1);
  const { store, request, post } = await startWeb(t, { readPack: () => pack }, { requireAuth: true });
  const primary = store.approveAuthChallenge(store.createAuthChallenge().nonce, { id: 42 });
  const secondary = store.approveAuthChallenge(store.createAuthChallenge().nonce, { id: 43 });
  assert.ok(primary && secondary);
  const first = { Authorization: `Bearer ${primary.session_token}` };
  const second = { Authorization: `Bearer ${secondary.session_token}` };
  const input = { source: "telegram", reference: "SamePack", receiver: "mobile" };
  const response = await post("/api/tracked", input, first);
  assert.equal(response.status, 200);
  const firstResult = await response.json() as { tracked: { id: number; from_telegram_bot: boolean }; export: { token: string } };
  assert.equal(firstResult.tracked.from_telegram_bot, false);
  const id = firstResult.tracked.id;
  assert.deepEqual(await (await request("/api/tracked", { headers: second })).json(), { items: [] });
  assert.equal((await post(`/api/tracked/${id}/sync`, undefined, second)).status, 404);
  assert.deepEqual(await (await post("/api/tracked/sync-all", undefined, second)).json(), { checked: 0, updated: 0, failed: 0 });
  assert.equal((await request(`/api/tracked/${id}`, { method: "DELETE", headers: second })).status, 404);
  const other = await (await post("/api/tracked", input, second)).json() as
    { tracked: { id: number }; export: { token: string } };
  assert.notEqual(other.tracked.id, id);
  const left = store.getExport(firstResult.export.token);
  const right = store.getExport(other.export.token);
  assert.ok(left?.directory && right?.directory);
  assert.notEqual(left.directory, right.directory);
  const exportPath = "/api/exports/" + firstResult.export.token;
  assert.equal((await request(exportPath)).status, 401);
  assert.equal((await request(exportPath, { headers: second })).status, 404);
  const detail = await request(exportPath, { headers: first });
  assert.equal(detail.status, 200);
  assert.equal(detail.headers.get("cache-control"), "no-store");
  assert.deepEqual(await detail.json(), firstResult.export);
});

test("account deletion revokes all sessions and removes only the account's tracked packs and exports", async (t) => {
  const pack = await makePack("Account pack", 1);
  const { store, request, post } = await startWeb(t, { readPack: () => pack }, { requireAuth: true });
  const login = (id: number) => {
    const challenge = store.createAuthChallenge();
    const session = store.approveAuthChallenge(challenge.nonce, { id });
    assert.ok(session);
    return { nonce: challenge.nonce, headers: { Authorization: `Bearer ${session.session_token}` } };
  };
  const first = login(42);
  const anotherSession = login(42);
  const second = login(43);
  const deletionPage = await request("/account");
  assert.equal(deletionPage.status, 200);
  assert.match(await deletionPage.text(), /<body\b[^>]* class="account-page"[^>]*>/);
  const botPack = store.addTracked("telegram", "FromBot", "mobile", { chatId: "42" });
  const botExport = (await store.syncTracked(botPack.id)).export;
  assert.ok(botExport);
  const input = { source: "telegram", reference: "SamePack", receiver: "mobile" };
  const tracked = await (await post("/api/tracked", input, first.headers)).json() as
    { export: { token: string } };
  const exportPack = async (headers: Record<string, string>) => (await post("/api/convert", input, headers)).json() as
    Promise<{ token: string; files: { url: string }[]; previews: string[] }>;
  const owned = await exportPack(first.headers);
  const retained = await exportPack(second.headers);
  const ownedFile = store.getExport(owned.token)?.files[0].path;
  const ownedPreview = store.getPreview(owned.token, 0);
  assert.ok(ownedFile && ownedPreview);
  assert.equal((await request("/api/auth/account", { method: "DELETE" })).status, 401);
  assert.equal((await request("/api/auth/account", {
    method: "DELETE", headers: { ...first.headers, Origin: "https://foreign.example" },
  })).status, 403);
  assert.deepEqual(await (await request("/api/auth/account", { method: "DELETE", headers: first.headers })).json(),
    { deleted: true });
  for (const { headers, nonce } of [first, anotherSession]) {
    assert.equal((await request("/api/auth/me", { headers })).status, 401);
    assert.deepEqual(store.pollAuthChallenge(nonce), { status: "expired" });
  }
  assert.equal((await request("/api/auth/me", { headers: second.headers })).status, 200);
  assert.equal(store.listTracked({ accountId: 42 }).length, 0);
  for (const token of [owned.token, botExport.token, tracked.export.token]) assert.equal(store.getExport(token), null);
  assert.equal((await request("/api/exports/" + owned.token, { headers: first.headers })).status, 401);
  assert.equal((await request("/api/exports/" + owned.token, { headers: second.headers })).status, 404);
  for (const url of [owned.files[0].url, owned.previews[0]]) {
    assert.equal((await request(url)).status, 404);
  }
  await assert.rejects(access(ownedFile), { code: "ENOENT" });
  await assert.rejects(access(ownedPreview), { code: "ENOENT" });
  for (const url of [retained.files[0].url, retained.previews[0]]) {
    assert.equal((await request(url)).status, 200);
  }
});

test("account deletion can be retried after work in another store connection finishes", async (t) => {
  const pack = await makePack("In progress", 1);
  const started = Promise.withResolvers<void>();
  const release = Promise.withResolvers<typeof pack>();
  const { store, request } = await startWeb(t, {}, { requireAuth: true });
  const worker = new FiestaStore(store.root, { readPack: () => {
    started.resolve();
    return release.promise;
  } });
  const account = store.approveAuthChallenge(store.createAuthChallenge().nonce, { id: 42 });
  assert.ok(account);
  const headers = { Authorization: `Bearer ${account.session_token}` };
  const convert = worker.convertAndStore("telegram", "Example", "mobile", { ownerId: 42 });
  const deleteAccount = () => request("/api/auth/account", { method: "DELETE", headers });
  await started.promise;
  try {
    assert.equal((await deleteAccount()).status, 409);
  } finally {
    release.resolve(pack);
    await convert;
    worker.close();
  }
  assert.equal((await deleteAccount()).status, 200);
});

test("web protects conversion, publishing, uploads and tracker routes when requireAuth is enabled", async (t) => {
  const pack = await makePack("Authorized Pack", 1);
  const publish = t.mock.fn(() => [null, "Published fixture"] as [null, string]);
  const { store, request, post } = await startWeb(t, { readPack: () => pack, executeTransfer: publish }, { requireAuth: true });
  const item = store.addTracked("telegram", "DemoPack", "discord", { target: "1234", chatId: "42" });
  const { nonce } = store.createAuthChallenge();
  const session = store.approveAuthChallenge(nonce, { id: 42 });
  assert.ok(session);
  const good = { Authorization: `Bearer ${session.session_token}` };
  const bad = { Authorization: `Bearer ${"b".repeat(32)}` };
  const conversion = { source: "telegram", reference: "DemoPack", receiver: "discord", target: "1234" };
  const png = await makePng();
  const calls = [
    (headers: Record<string, string>) => post("/api/convert", conversion, headers),
    (headers: Record<string, string>) => request("/api/upload?filename=cat.png", {
      method: "POST", body: new Uint8Array(png), headers,
    }),
    (headers: Record<string, string>) => request("/api/tracked", { headers }),
    (headers: Record<string, string>) => post("/api/tracked", conversion, headers),
    (headers: Record<string, string>) => post(`/api/tracked/${item.id}/sync`, undefined, headers),
    (headers: Record<string, string>) => post("/api/tracked/sync-all", undefined, headers),
    (headers: Record<string, string>) => request(`/api/tracked/${item.id}`, { method: "DELETE", headers }),
  ];
  for (const call of calls) {
    for (const headers of [{}, bad]) {
      const response = await call(headers);
      assert.equal(response.status, 401);
      assert.match((await response.json() as { error: string }).error, /sign in/i);
    }
  }
  assert.equal(publish.mock.callCount(), 0);
  for (const call of calls) assert.equal((await call(good)).status, 200);
  const db = new DatabaseSync(store.dbPath);
  try {
    db.prepare("UPDATE auth_sessions SET expires_at = 0 WHERE token = ?").run(session.session_token);
  } finally {
    db.close();
  }
  assert.equal((await request("/api/tracked", { headers: good })).status, 401);
});

test("web requires auth on non-loopback bindings and when forced by the environment", async (t) => {
  const { request: publicRequest } = await startWeb(t, {}, {}, "0.0.0.0");
  assert.equal((await publicRequest("/api/tracked")).status, 401);
  const previous = process.env.STICKER_FIESTA_REQUIRE_AUTH;
  process.env.STICKER_FIESTA_REQUIRE_AUTH = "1";
  t.after(() => {
    if (previous === undefined) delete process.env.STICKER_FIESTA_REQUIRE_AUTH;
    else process.env.STICKER_FIESTA_REQUIRE_AUTH = previous;
  });
  const { request: localRequest } = await startWeb(t, {}, { requireAuth: false });
  assert.equal((await localRequest("/api/tracked")).status, 401);
});

test("proxied requests to a loopback listener require sign-in", async (t) => {
  const { store, request, post, origin } = await startWeb(t);
  const publicHostStatus = await new Promise<number | undefined>((resolve, reject) => {
    httpGet(origin + "/api/tracked", { headers: { Host: "stickers.example.test" } }, (response) => {
      response.resume();
      resolve(response.statusCode);
    }).once("error", reject);
  });
  assert.equal(publicHostStatus, 401);
  const proxiedHeaders: Record<string, string>[] = [
    { Forwarded: "proto=https" },
    { "X-Forwarded-For": "192.0.2.20" },
    { "X-Forwarded-Host": "stickers.example.test" },
    { "X-Forwarded-Proto": "https" },
    { "X-Real-IP": "192.0.2.20" },
  ];
  for (const headers of proxiedHeaders) {
    assert.equal((await request("/api/tracked", { headers })).status, 401);
    assert.equal((await post("/api/convert", {}, headers)).status, 401);
    assert.equal((await request("/api/ready", { headers })).status, 503);
    assert.match(await (await request("/", { headers })).text(), /<body data-requires-sign-in="true">/);
  }
  assert.equal((await request("/api/tracked")).status, 200);
  assert.equal((await request("/api/ready")).status, 200);

  const headers = { "X-Forwarded-Proto": "https" };
  store.recordTelegramPoll();
  assert.equal((await request("/api/ready", { headers })).status, 200);
  const session = store.approveAuthChallenge(store.createAuthChallenge().nonce, { id: 42 });
  assert.ok(session);
  assert.equal((await post("/api/tracked/sync-all", undefined, {
    ...headers, Authorization: `Bearer ${session.session_token}`,
    Origin: origin.replace(/^http:/, "https:"), "Sec-Fetch-Site": "same-origin",
  })).status, 200);
});

test("loopback honors an optional Bearer session and scopes anonymous access to local tracks", async (t) => {
  const { store, request, post } = await startWeb(t, {}, { requireAuth: false });
  const local = store.addTracked("telegram", "LocalPack");
  const web = store.addTracked("telegram", "AccountPack", "whatsapp", { chatId: "web:42" });
  const bot = store.addTracked("telegram", "BotPack", "whatsapp", { chatId: "42" });
  const session = store.approveAuthChallenge(store.createAuthChallenge().nonce, { id: 42 });
  assert.ok(session);
  const db = new DatabaseSync(store.dbPath);
  try {
    db.prepare("UPDATE auth_sessions SET last_used_at = 0 WHERE token = ?").run(session.session_token);
    const anonymous = await (await request("/api/tracked")).json() as { items: { id: number }[] };
    assert.deepEqual(anonymous.items.map(({ id }) => id), [local.id]);
    assert.equal((await post(`/api/tracked/${bot.id}/sync`)).status, 404);
    assert.equal((await request(`/api/tracked/${web.id}`, { method: "DELETE" })).status, 404);
    const response = await request("/api/tracked", { headers: { Authorization: `Bearer ${session.session_token}` } });
    const owned = await response.json() as { items: { id: number }[] };
    assert.deepEqual(owned.items.map(({ id }) => id), [bot.id, web.id]);
    assert.ok(Number(db.prepare("SELECT last_used_at FROM auth_sessions WHERE token = ?").get(session.session_token)?.last_used_at) > 0);
  } finally {
    db.close();
  }
});

test("Telegram auth start requires a successful poll before looking up the bot username", async (t) => {
  const fetchBotUsername = t.mock.fn(async () => "InactiveBot");
  const { post } = await startWeb(t, {}, { fetchBotUsername });
  const response = await post("/api/auth/telegram/start");
  assert.equal(response.status, 503);
  assert.match((await response.json() as { error: string }).error, /sticker-fiesta serve/);
  assert.equal(fetchBotUsername.mock.callCount(), 0);
});

test("standalone web can sign in through a separately polling Telegram bot", async (t) => {
  const { store, request, post } = await startWeb(t, {}, { requireAuth: true });
  const botStore = new FiestaStore(store.root);
  t.after(() => botStore.close());
  botStore.setState("telegram_bot_username", "StickerFixtureBot");
  assert.equal((await request("/api/health")).status, 200);
  const unavailable = await request("/api/ready");
  assert.equal(unavailable.status, 503);
  assert.deepEqual(await unavailable.json(), { ok: false, telegram_poll_recent: false });
  assert.equal((await post("/api/auth/telegram/start")).status, 503);

  const client = new FakeBotClient();
  const bot = new StickerFiestaBot(botStore, client);
  await bot.pollOnce();
  const ready = await request("/api/ready");
  assert.equal(ready.status, 200);
  assert.deepEqual(await ready.json(), { ok: true, telegram_poll_recent: true });
  const start = await post("/api/auth/telegram/start");
  assert.equal(start.status, 200);
  const challenge = await start.json() as { nonce: string; bot_url: string };
  assert.equal(challenge.bot_url, `https://t.me/StickerFixtureBot?start=login_${challenge.nonce}`);
  client.updates.push(update({
    chat: { id: 42 }, from: { id: 42 }, text: `/start login_${challenge.nonce}`,
  }));
  await bot.pollOnce();
  const result = await (await request(`/api/auth/telegram/poll?nonce=${challenge.nonce}`)).json() as
    { status: string; session_token: string };
  assert.equal(result.status, "approved");
  assert.equal((await request("/api/tracked", {
    headers: { Authorization: `Bearer ${result.session_token}` },
  })).status, 200);

  botStore.setState("telegram_last_poll_at", String(Math.floor(Date.now() / 1000) - 300));
  assert.equal((await post("/api/auth/telegram/start")).status, 503);
  assert.equal((await request("/api/ready")).status, 503);
  assert.equal((await request("/api/health")).status, 200);
  assert.equal((await request("/api/tracked", {
    headers: { Authorization: `Bearer ${result.session_token}` },
  })).status, 200);
});

test("Telegram sign-in cancellation invalidates unused links and sessions", async (t) => {
  const { store, request, post } = await startWeb(t);
  const pending = store.createAuthChallenge();
  const cancel = (nonce: string) => post("/api/auth/telegram/cancel", { nonce });
  assert.equal((await cancel(pending.nonce)).status, 200);
  assert.equal(store.approveAuthChallenge(pending.nonce, { id: 42 }), null);

  const approved = store.createAuthChallenge();
  const unused = store.approveAuthChallenge(approved.nonce, { id: 42 });
  assert.ok(unused);
  assert.equal((await cancel(approved.nonce)).status, 200);
  assert.deepEqual(store.pollAuthChallenge(approved.nonce), { status: "expired" });
  assert.equal((await request("/api/auth/me", {
    headers: { Authorization: `Bearer ${unused.session_token}` },
  })).status, 401);

  const used = store.createAuthChallenge();
  const session = store.approveAuthChallenge(used.nonce, { id: 42 });
  assert.ok(session);
  assert.equal(store.pollAuthChallenge(used.nonce).status, "approved");
  assert.equal((await cancel(used.nonce)).status, 200);
  assert.ok(store.getAuthSession(session.session_token));
});

test("saved WhatsApp download URLs reject a different revision with the same file sizes", async (t) => {
  let pack = await makePack("Fixture A", 31);
  const { request, post, store } = await startWeb(t, { readPack: () => pack });
  const payload = { source: "telegram", reference: "Fixture", receiver: "whatsapp" };
  const first = await (await post("/api/tracked", payload)).json() as {
    tracked: { id: number }; export: { token: string; bundle_url: string; files: { url: string }[] };
  };
  const original = store.getExport(first.export.token)!;
  const originalBytes = await (await request(first.export.files[0].url)).arrayBuffer();
  const firstBundle = await request(first.export.bundle_url);
  assert.equal(firstBundle.status, 200);
  const originalZip = await firstBundle.arrayBuffer();

  pack = { ...pack, title: "Fixture B" };
  const sync = await post(`/api/tracked/${first.tracked.id}/sync`);
  assert.equal(sync.status, 200);
  const next = await sync.json() as { export: typeof first.export };
  const revised = store.getExport(next.export.token)!;
  assert.notEqual(revised.digest, original.digest);
  assert.deepEqual(revised.files.map(({ name, size }) => [name, size]),
    original.files.map(({ name, size }) => [name, size]));
  assert.deepEqual(await (await request(first.export.files[0].url)).arrayBuffer(), originalBytes);
  const previousBundle = await request(first.export.bundle_url);
  assert.equal(previousBundle.status, 200);
  assert.deepEqual(await previousBundle.arrayBuffer(), originalZip);

  // Simulate restoring the newer delivery in place of the old one.
  const database = new DatabaseSync(store.dbPath);
  try {
    database.prepare("UPDATE exports SET directory = ? WHERE token = ?").run(revised.directory, original.token);
  } finally {
    database.close();
  }
  const responses = await Promise.all([
    request(first.export.files[0].url),
    request(first.export.files[0].url, { method: "HEAD" }),
    request(first.export.bundle_url),
    request(next.export.bundle_url),
  ]);
  assert.deepEqual(responses.map(({ status }) => status), [404, 404, 404, 200]);
});

test("sync upgrades a cached WhatsApp export to emoji tags and preserves the old download", async (t) => {
  const pack = await makePack("Emoji upgrade", 3);
  let legacy = true;
  const { request, post } = await startWeb(t, {
    readPack: () => pack,
    executeTransfer: async (value, source, reference, receiver, options) => {
      if (!legacy) return executeTransfer(value, source, reference, receiver, options);
      return [await deliver(value, receiver, options.outputDir, async (input, directory) => {
        await writeWhatsapp(input, directory);
        const path = join(directory, "pack-01.wastickers");
        await writeFile(path, zipSync(unzipSync(await readFile(path))));
      }), null];
    },
  });
  const added = await post("/api/tracked", { source: "telegram", reference: "Fixture", receiver: "whatsapp" });
  assert.equal(added.status, 200);
  const old = await added.json() as { tracked: { id: number }; export: { token: string; files: { url: string }[] } };
  const oldURL = old.export.files[0].url;
  const oldBytes = await (await request(oldURL)).arrayBuffer();

  legacy = false;
  const sync = () => post(`/api/tracked/${old.tracked.id}/sync`);
  const updated = await (await sync()).json() as { changed: boolean; export: typeof old.export };
  assert.equal(updated.changed, true);
  assert.notEqual(updated.export.token, old.export.token);
  const newBytes = Buffer.from(await (await request(updated.export.files[0].url)).arrayBuffer());
  assert.ok(newBytes.includes(Buffer.from("Sticker Fiesta emojis v1\n")));
  assert.deepEqual(unzipSync(newBytes), unzipSync(new Uint8Array(oldBytes)));
  assert.deepEqual(await (await request(oldURL)).arrayBuffer(), oldBytes);
  assert.equal((await (await sync()).json() as { changed: boolean }).changed, false);
});

test("web galleries show all 92 stickers and backfill a tracked pack with legacy previews", async (t) => {
  const pack = await makePack("Gallery Fixture", 92);
  const { request, post, store } = await startWeb(t, { readPack: () => pack });
  const create = await post("/api/tracked", { source: "telegram", reference: "GalleryFixture", receiver: "mobile" });
  assert.equal(create.status, 200);
  const original = await create.json() as { tracked: { id: number }; export: { token: string; previews: string[] } };
  const { token } = original.export;
  const previews = Array.from({ length: 92 }, (_, index) => `/api/exports/${token}/preview/${index}.png`);
  assert.deepEqual(original.export.previews, previews);
  const thumbnail = async (index: number) => {
    const response = await request(previews[index]);
    assert.equal(response.status, 200);
    assert.equal(response.headers.get("content-type"), "image/png");
    return Buffer.from(await response.arrayBuffer());
  };
  const first = await thumbnail(0);
  const last = await thumbnail(91);
  assert.notDeepEqual(last, first);
  assert.deepEqual(await sharp(last).raw().toBuffer(), await sharp(pack.stickers[91].data).raw().toBuffer());

  const directory = join(store.previewsDir, token);
  // Keep the cached thumbnails and completion marker an older release would have produced.
  const extra = (await readdir(directory)).filter((name) => !/^0[0-3]\d\.png$/.test(name));
  await Promise.all(extra.map((name) => rm(join(directory, name))));
  await writeFile(join(directory, ".complete"), "");
  const database = new DatabaseSync(store.dbPath);
  try {
    database.prepare("UPDATE exports SET preview_count = 40 WHERE token = ?").run(token);
  } finally {
    database.close();
  }
  assert.equal((await request(previews[91])).status, 404);
  const sync = await post(`/api/tracked/${original.tracked.id}/sync`);
  assert.equal(sync.status, 200);
  const backfill = await sync.json() as { changed: boolean; export: typeof original.export };
  assert.equal(backfill.changed, false);
  assert.equal(backfill.export.token, token);
  assert.deepEqual(backfill.export.previews, previews);
  assert.deepEqual(await thumbnail(0), first);
  assert.deepEqual(await thumbnail(91), last);
});

test("web tracked packs can sync and be deleted, with CSRF checks on mutations", async (t) => {
  let pack = await makePack("Tracked Set", 3);
  const { request, post, origin, store } = await startWeb(t, { readPack: () => pack });
  const payload = { source: "telegram", reference: "TrackedSet", receiver: "whatsapp" };
  assert.equal((await post("/api/tracked", payload, { Origin: "https://evil.example" })).status, 403);
  assert.equal((await post("/api/tracked", payload, { Origin: origin.replace("http:", "https:") })).status, 403);
  const created = await post("/api/tracked", payload, { Origin: origin });
  assert.equal(created.status, 200);
  const { changed, tracked } = await created.json() as { changed: boolean; tracked: { id: number } };
  assert.equal(changed, true);

  const checked = await post(`/api/tracked/${tracked.id}/sync`);
  assert.equal(checked.status, 200);
  assert.equal((await checked.json() as { changed: boolean }).changed, false);
  const initialToken = store.getTracked(tracked.id)!.last_export_token!;
  const initialExport = store.getExport(initialToken)!;
  const first = initialExport.files[0];
  const savedUrl = `/api/exports/${initialToken}/file/${encodeURIComponent(first.name)}`;
  const original = unzipSync(new Uint8Array(await (await request(savedUrl)).arrayBuffer()));
  await rm(first.path);
  assert.equal((await request(savedUrl)).status, 404);
  const repaired = await post(`/api/tracked/${tracked.id}/sync`);
  assert.equal(repaired.status, 200);
  const repair = await repaired.json() as { changed: boolean; repaired: boolean; export: { token: string } };
  assert.equal(repair.changed, true);
  assert.equal(repair.repaired, true);
  assert.equal(repair.export.token, initialToken);
  assert.equal(store.getExport(initialToken)?.created_at, initialExport.created_at);
  assert.ok(initialExport.preview_count > 0);
  assert.equal(store.getExport(initialToken)?.preview_count, initialExport.preview_count);
  const restored = await request(savedUrl);
  assert.equal(restored.status, 200);
  assert.deepEqual(unzipSync(new Uint8Array(await restored.arrayBuffer())), original);
  pack = await makePack("Tracked Set", 4);
  const summary = await post("/api/tracked/sync-all");
  assert.equal(summary.status, 200);
  assert.deepEqual(await summary.json(), { checked: 1, updated: 1, failed: 0 });
  const latest = store.getExport(store.getTracked(tracked.id)!.last_export_token!)!;
  assert.notEqual(latest.token, initialToken);
  assert.deepEqual(unzipSync(new Uint8Array(await (await request(savedUrl)).arrayBuffer())), original);
  await writeFile(latest.files[0].path, Buffer.alloc(1));
  assert.deepEqual(await (await post("/api/tracked/sync-all")).json(),
    { checked: 1, updated: 1, failed: 0, repaired: 1 });

  const path = `/api/tracked/${tracked.id}`;
  assert.equal((await request(path, { method: "DELETE", headers: { Origin: "https://evil.example" } })).status, 403);
  assert.equal((await request(path, { method: "DELETE" })).status, 200);
  const list = await request("/api/tracked");
  assert.equal(list.status, 200);
  assert.deepEqual(await list.json(), { items: [] });
});

test("Telegram bot sign-in authenticates mobile clients and proxies sticker sets", async (t) => {
  const store = await makeStore(t);
  const stickerBytes = Buffer.from("webp-demo-bytes");
  let setFetches = 0;
  let fileFetches = 0;
  const server = createWebServer(store, {
    fetchBotUsername: async () => "StickerFiestaBot",
    fetchStickerSet: async (name) => {
      setFetches++;
      return { title: `Set ${name}`,
        stickers: [{ file_id: "fid_1", file_unique_id: "uid_1", emoji: "🎉", is_animated: false, is_video: false }] };
    },
    fetchStickerFile: async (fileId) => {
      fileFetches++;
      assert.equal(fileId, "fid_1");
      return stickerBytes;
    },
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => new Promise<void>((resolve) => server.close(() => resolve())));
  const address = server.address();
  assert.ok(address && typeof address !== "string");
  const origin = `http://127.0.0.1:${address.port}`;

  // Unauthenticated proxy access is rejected.
  assert.equal((await fetch(`${origin}/api/auth/me`)).status, 401);
  assert.equal((await fetch(`${origin}/api/telegram/sticker-set/DemoPack`)).status, 401);

  // Start login challenge.
  await new StickerFiestaBot(store, new FakeBotClient()).pollOnce();
  const started = await fetch(`${origin}/api/auth/telegram/start`, { method: "POST" });
  assert.equal(started.status, 200);
  const challenge = await started.json() as { nonce: string; bot_username: string; bot_url: string };
  assert.equal(challenge.bot_username, "StickerFiestaBot");
  assert.equal(challenge.bot_url, `https://t.me/StickerFiestaBot?start=login_${challenge.nonce}`);

  // Before bot confirmation, poll returns pending.
  const pending = await (await fetch(`${origin}/api/auth/telegram/poll?nonce=${challenge.nonce}`)).json() as { status: string };
  assert.equal(pending.status, "pending");

  // Unauthorized user cannot approve when allowlist is active.
  const botClient = new FakeBotClient();
  const bot = new StickerFiestaBot(store, botClient, { allowedUsers: new Set([42]) });
  await bot.handleUpdate(update({ from: { id: 99, username: "stranger" }, text: `/start login_${challenge.nonce}` }));
  assert.match(botClient.messages.at(-1)?.text ?? "", /restricted/);
  assert.equal((await (await fetch(`${origin}/api/auth/telegram/poll?nonce=${challenge.nonce}`)).json() as { status: string }).status, "pending");

  // Authorized user taps Start in the bot.
  await bot.handleUpdate(update({
    from: { id: 42, username: "israel", first_name: "Israel" },
    text: `/start login_${challenge.nonce}`,
  }));
  assert.match(botClient.messages.at(-1)?.text ?? "", /Signed in to Sticker Fiesta/);

  // Poll returns session token once, then consumes the challenge.
  const approved = await (await fetch(`${origin}/api/auth/telegram/poll?nonce=${challenge.nonce}`)).json() as {
    status: string; session_token: string; user: { id: number; username: string; name: string };
  };
  assert.equal(approved.status, "approved");
  assert.equal(approved.user.username, "israel");
  assert.ok(approved.session_token.length >= 32);
  assert.equal((await (await fetch(`${origin}/api/auth/telegram/poll?nonce=${challenge.nonce}`)).json() as { status: string }).status, "expired");

  // Authenticated session can verify /me and proxy sticker sets & files.
  const auth = { Authorization: `Bearer ${approved.session_token}` };
  const me = await fetch(`${origin}/api/auth/me`, { headers: auth });
  assert.equal(me.status, 200);
  assert.equal((await me.json() as { user: { username: string } }).user.username, "israel");

  const setRes = await fetch(`${origin}/api/telegram/sticker-set/DemoPack`, { headers: auth });
  assert.equal(setRes.status, 200);
  const setData = await setRes.json() as { title: string; stickers: { file_id: string }[] };
  assert.equal(setData.title, "Set DemoPack");
  assert.equal(setData.stickers[0].file_id, "fid_1");

  const fileRes = await fetch(`${origin}/api/telegram/file?file_id=fid_1`, { headers: auth });
  assert.equal(fileRes.status, 200);
  assert.deepEqual(Buffer.from(await fileRes.arrayBuffer()), stickerBytes);

  const repeatSet = await fetch(`${origin}/api/telegram/sticker-set/DemoPack`, { headers: auth });
  const repeatFile = await fetch(`${origin}/api/telegram/file?file_id=fid_1`, { headers: auth });
  assert.deepEqual(await repeatSet.json(), setData);
  assert.deepEqual(Buffer.from(await repeatFile.arrayBuffer()), stickerBytes);
  assert.equal(setFetches, 1);
  assert.equal(fileFetches, 1);
  assert.equal(fileRes.headers.get("cache-control"), "public, max-age=86400, immutable");
  assert.equal(fileRes.headers.get("vary"), "Authorization");
  assert.equal((await fetch(`${origin}/api/telegram/file?file_id=fid_1`)).status, 401);

  // Logout revokes the session token.
  assert.equal((await fetch(`${origin}/api/auth/logout`, { method: "POST", headers: auth })).status, 200);
  assert.equal((await fetch(`${origin}/api/auth/me`, { headers: auth })).status, 401);
});

test("CLI web subprocess serves health and shuts down on SIGINT", { timeout: 15_000 }, async (t) => {
  const directory = await temporaryDirectory(t);
  const socket = createServer();
  socket.listen(0, "127.0.0.1");
  await once(socket, "listening");
  const address = socket.address();
  assert.ok(address && typeof address !== "string");
  await new Promise<void>((resolve) => socket.close(() => resolve()));
  const origin = `http://127.0.0.1:${address.port}`;
  const child = spawn(process.execPath, [
    "src/cli.ts", "web", "--data", directory, "--port", String(address.port), "--sync-interval", "15",
  ], {
    stdio: ["ignore", "pipe", "pipe"],
  });
  const output = createInterface({ input: child.stdout });
  let stderr = "";
  child.stderr.setEncoding("utf8").on("data", (chunk: string) => { stderr += chunk; });
  const exited = once(child, "exit");
  try {
    const line = await Promise.race([
      once(output, "line", { signal: t.signal }).then(([value]) => value),
      exited.then(([code]) => { throw new Error(`CLI exited before startup (${code}): ${stderr}`); }),
    ]);
    assert.equal(line, `Sticker Fiesta web app listening on ${origin}`);
    const health = await fetch(origin + "/api/health");
    assert.equal(health.status, 200);
    assert.deepEqual(await health.json(), { ok: true });
    const ready = await fetch(origin + "/api/ready");
    assert.equal(ready.status, 200);
    assert.deepEqual(await ready.json(), { ok: true, telegram_poll_recent: false });
    const home = await fetch(origin + "/");
    assert.equal(home.status, 200);
    assert.match(await home.text(), /id="tracking-schedule"[^>]*>Packs tracked on the web are checked every 15 minutes\./);
    const login = await fetch(origin + "/api/auth/telegram/start", { method: "POST" });
    assert.equal(login.status, 503);
    child.kill("SIGINT");
    assert.deepEqual(await exited, [130, null]);
  } finally {
    output.close();
    if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL");
    await exited;
  }
});

test("CLI bot processes shut down during Telegram startup or long polling", { timeout: 20_000 }, async (t) => {
  const directory = await temporaryDirectory(t);
  const preload = join(directory, "telegram-transport.mjs");
  await writeFile(preload, `
    import { setFetchForTesting } from ${JSON.stringify(import.meta.resolve("../src/http.ts"))};
    setFetchForTesting(async (url, { signal }) => {
      const action = new URL(url).pathname.split("/").at(-1);
      if (action !== process.env.FIESTA_TEST_BLOCKED_ACTION) {
        return Response.json({ ok: true, result: { username: "FixtureBot" } });
      }
      process.send(action);
      return new Promise((_, reject) => {
        signal.addEventListener("abort", () => reject(signal.reason), { once: true });
      });
    });
  `);

  for (const command of ["serve", "telegram-bot"]) {
    for (const action of ["getMe", "getUpdates"]) {
      await t.test(`${command} during ${action}`, async () => {
        const args = ["--import", preload, "src/cli.ts", command, "--data", join(directory, command + "-" + action)];
        if (command === "serve") {
          const socket = createServer();
          socket.listen(0, "127.0.0.1");
          await once(socket, "listening");
          const address = socket.address();
          assert.ok(address && typeof address !== "string");
          await new Promise<void>((resolve) => socket.close(() => resolve()));
          args.push("--port", String(address.port));
        }
        const child = spawn(process.execPath, args, {
          env: { ...process.env, TELEGRAM_BOT_TOKEN: "123:abcdefghijklmnopqrstuv", FIESTA_TEST_BLOCKED_ACTION: action },
          stdio: ["ignore", "ignore", "pipe", "ipc"],
        });
        const exited = once(child, "exit");
        let stderr = "";
        try {
          assert.ok(child.stderr);
          child.stderr.setEncoding("utf8").on("data", (chunk: string) => { stderr += chunk; });
          const [started] = await Promise.race([
            once(child, "message", { signal: AbortSignal.timeout(3_000) }),
            exited.then(() => { throw new Error(`CLI exited before Telegram request: ${stderr}`); }),
          ]);
          assert.equal(started, action);
          const terminated = once(child, "exit", { signal: AbortSignal.timeout(2_000) });
          child.kill("SIGTERM");
          assert.deepEqual(await terminated, [0, null], stderr);
          assert.equal(stderr, "");
        } finally {
          if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL");
          await exited;
        }
      });
    }
  }
});
