import assert from "node:assert/strict";
import { test } from "node:test";

import { spawn } from "node:child_process";
import { once } from "node:events";
import { mkdtemp, rm } from "node:fs/promises";
import { createServer } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";
import type { TestContext } from "node:test";
import { unzipSync } from "fflate";
import sharp from "sharp";
import { encodeFrames } from "../src/media.ts";
import { createPack, createSticker } from "../src/model.ts";
import { detectSource, envStatus, RECEIVER_CATALOG } from "../src/registry.ts";
import { parseAllowedUsers, StickerFiestaBot } from "../src/telegram-bot.ts";
import type { BotClient, TelegramUpdate } from "../src/telegram-bot.ts";
import { FiestaStore } from "../src/tracker.ts";
import type { FiestaStoreDeps } from "../src/tracker.ts";
import { createWebServer } from "../src/webapp.ts";

test("provider registry detects shared pack links and reports credential availability", () => {
  assert.deepEqual(detectSource(" https://t.me/addstickers/Cats "), ["telegram", "https://t.me/addstickers/Cats"]);
  assert.deepEqual(detectSource("https://wa.me/stickerpack/Cats"), ["whatsapp", "https://wa.me/stickerpack/Cats"]);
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

  getUpdates(offset = 0) {
    this.offsets.push(offset);
    return this.updates.splice(0);
  }

  sendMessage(chatId: number | string, text: string, replyTo?: number) {
    this.messages.push({ chatId, text, replyTo });
  }

  sendDocument(chatId: number | string, filename: string, data: Buffer, caption?: string, replyTo?: number) {
    this.documents.push({ chatId, filename, data, caption, replyTo });
  }
}

function update(message: NonNullable<TelegramUpdate["message"]>, updateId = 1): TelegramUpdate {
  return { update_id: updateId, message: { message_id: 10, chat: { id: 555 }, from: { id: 999 }, ...message } };
}

test("a forwarded Telegram sticker returns an importable .wastickers file", async (t) => {
  const pack = await makePack("Cats Pack", 4);
  const readPack = t.mock.fn(() => pack);
  const store = await makeStore(t, { readPack });
  const client = new FakeBotClient();
  await new StickerFiestaBot(store, client).handleUpdate(update({ sticker: { set_name: "CatsPack" } }));
  assert.deepEqual(readPack.mock.calls.map((call) => call.arguments), [["telegram", "CatsPack", { title: "" }]]);
  assert.equal(client.documents.length, 1);
  const [document] = client.documents;
  assert.equal(document.chatId, 555);
  assert.equal(document.replyTo, 10);
  assert.match(document.filename, /\.wastickers$/);
  assert.match(document.caption ?? "", /Sticker Maker/);
  const entries = Object.keys(unzipSync(document.data));
  assert.ok(entries.includes("title.txt"));
  assert.ok(entries.includes("cover.png"));
  assert.equal(entries.filter((name) => name.endsWith(".webp")).length, 4);
});

test("a Telegram link with 31 stickers sends two numbered .wastickers files", async (t) => {
  const pack = await makePack("Big Set", 31);
  const store = await makeStore(t, { readPack: () => pack });
  const client = new FakeBotClient();
  await new StickerFiestaBot(store, client).handleUpdate(update({ text: "https://t.me/addstickers/BigSet" }));
  assert.equal(client.documents.length, 2);
  for (const [index, part] of client.documents.entries()) {
    assert.match(part.filename, new RegExp(`-part-0${index + 1}\\.wastickers$`));
    assert.match(part.caption ?? "", new RegExp(`Part ${index + 1}/2`));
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
  assert.match(client.messages.at(-1)?.text ?? "", /1 tracked pack\(s\): 0 updated/);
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

async function startWeb(t: TestContext, deps: FiestaStoreDeps = {}) {
  const dir = await mkdtemp(join(tmpdir(), "sticker-fiesta-web-test-"));
  const store = new FiestaStore(dir, deps);
  const server = createWebServer(store);
  t.after(async () => {
    await new Promise<void>((resolve) => server.close(() => resolve()));
    store.close();
    await rm(dir, { recursive: true, force: true });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const address = server.address();
  assert.ok(address && typeof address !== "string");
  const origin = `http://127.0.0.1:${address.port}`;
  const request = (path: string, options?: RequestInit) => fetch(origin + path, options);
  const post = (path: string, body?: object, headers: Record<string, string> = {}) => request(path, {
    method: "POST", headers: { "Content-Type": "application/json", ...headers },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  return { request, post, origin };
}

test("web app renders the index and catalog without exposing token values", async (t) => {
  const { request } = await startWeb(t);
  const result = await request("/");
  assert.equal(result.status, 200);
  assert.match(result.headers.get("content-type") ?? "", /text\/html/);
  const html = await result.text();
  for (const text of ["Sticker Fiesta", ".wastickers", "Sync all", "prefers-color-scheme", 'id="upload-file"']) {
    assert.ok(html.includes(text), text);
  }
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
  } finally {
    if (oldToken === undefined) delete process.env.TELEGRAM_BOT_TOKEN;
    else process.env.TELEGRAM_BOT_TOKEN = oldToken;
  }
});

test("web conversion provides split archives, a combined ZIP and PNG previews", async (t) => {
  const pack = await makePack("Holiday Set", 31);
  const { request, post } = await startWeb(t, { readPack: () => pack });
  const response = await post("/api/convert", {
    source: "telegram", reference: "https://t.me/addstickers/HolidaySet", receiver: "whatsapp",
  });
  assert.equal(response.status, 200);
  const result = await response.json() as {
    sticker_count: number; part_count: number; files: { url: string; download_name: string }[];
    bundle_url: string; previews: string[];
  };
  assert.equal(result.sticker_count, 31);
  assert.equal(result.part_count, 2);
  assert.equal(result.files.length, 2);
  assert.match(result.files[0].download_name, /-part-01\.wastickers$/);
  assert.equal(result.previews.length, 31);

  const part = await request(result.files[0].url);
  assert.equal(part.status, 200);
  assert.match(part.headers.get("content-disposition") ?? "", /\.wastickers/);
  assert.ok("title.txt" in unzipSync(new Uint8Array(await part.arrayBuffer())));

  const bundle = await request(result.bundle_url);
  assert.equal(bundle.status, 200);
  assert.equal(Object.keys(unzipSync(new Uint8Array(await bundle.arrayBuffer()))).length, 2);

  const preview = await request(result.previews[0]);
  assert.equal(preview.status, 200);
  assert.equal(preview.headers.get("content-type"), "image/png");
  assert.deepEqual(Buffer.from(await preview.arrayBuffer()).subarray(0, 4), Buffer.from([137, 80, 78, 71]));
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

test("web tracked packs can sync and be deleted, with CSRF checks on mutations", async (t) => {
  let pack = await makePack("Tracked Set", 3);
  const { request, post, origin } = await startWeb(t, { readPack: () => pack });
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
  pack = await makePack("Tracked Set", 4);
  const summary = await post("/api/tracked/sync-all");
  assert.equal(summary.status, 200);
  assert.deepEqual(await summary.json(), { checked: 1, updated: 1, failed: 0 });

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
  const server = createWebServer(store, {
    fetchBotUsername: async () => "StickerFiestaBot",
    fetchStickerSet: async (name) => ({
      title: `Set ${name}`,
      stickers: [{ file_id: "fid_1", file_unique_id: "uid_1", emoji: "🎉", is_animated: false, is_video: false }],
    }),
    fetchStickerFile: async (fileId) => {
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
  const child = spawn(process.execPath, ["src/cli.ts", "web", "--data", directory, "--port", String(address.port)], {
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
    child.kill("SIGINT");
    assert.deepEqual(await exited, [130, null]);
  } finally {
    output.close();
    if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL");
    await exited;
  }
});
