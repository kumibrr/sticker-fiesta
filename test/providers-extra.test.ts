import assert from "node:assert/strict";
import { execFile, spawn } from "node:child_process";
import { createCipheriv, createHash, createHmac, hkdfSync } from "node:crypto";
import { once } from "node:events";
import { mkdtemp, readdir, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { DatabaseSync } from "node:sqlite";
import { test } from "node:test";
import { setTimeout } from "node:timers/promises";
import { promisify } from "node:util";
import { unzipSync, zipSync } from "fflate";
import sharp from "sharp";
import { setFetchForTesting } from "../src/http.ts";
import type { FetchImpl } from "../src/http.ts";
import { createPack, createSticker } from "../src/model.ts";
import { catalog, identifyPublicPack, metadataFromWas, metadataFromWebp, packFromCatalog, parseWhatsappLink, readWhatsapp } from "../src/providers/whatsapp.ts";
import { downloadBusinessMedia, readWhatsappBusiness } from "../src/providers/whatsapp-business.ts";
import { serveWhatsappBot } from "../src/providers/whatsapp-bot.ts";
import { readWhatsappDesktop } from "../src/providers/whatsapp-desktop.ts";
import { createWebhookServer, saveEvents } from "../src/providers/whatsapp-webhook.ts";
import { readSlack, writeSlack } from "../src/providers/slack.ts";
import { readTeams, writeTeams } from "../src/providers/teams.ts";
import { writeGiphy } from "../src/providers/giphy.ts";

const packId = "test-Pack_01";
const link = `https://wa.me/stickerpack/${packId}`;
const rgba = Buffer.from([255, 0, 0, 255, 0, 255, 0, 255]);
const raw = { width: 1, height: 1, channels: 4 as const };
const png = await sharp(rgba.subarray(0, 4), { raw }).png().toBuffer();
const webp = await sharp(rgba.subarray(0, 4), { raw }).webp().toBuffer();
const gif = await sharp(rgba, { raw: { ...raw, height: 2, pageHeight: 1 } }).gif({ delay: [100, 100] }).toBuffer();
const pack = createPack({ title: "Test Pack", stickers: [createSticker({ name: "Red", format: "png", data: png })] });
const digest = (data: Buffer) => createHash("sha256").update(data).digest();

function exifWebp(little: boolean): Buffer {
  const json = Buffer.from(JSON.stringify({ "sticker-pack-id": packId }) + "\0");
  const tiff = Buffer.alloc(26 + json.length);
  tiff.write(little ? "II" : "MM");
  const word = (offset: number, value: number) => little ? tiff.writeUInt16LE(value, offset) : tiff.writeUInt16BE(value, offset);
  const long = (offset: number, value: number) => little ? tiff.writeUInt32LE(value, offset) : tiff.writeUInt32BE(value, offset);
  word(2, 42);
  long(4, 8);
  word(8, 1);
  word(10, 0x5741);
  word(12, 7);
  long(14, json.length);
  long(18, 26);
  json.copy(tiff, 26);
  const exif = Buffer.concat([Buffer.from("Exif\0\0"), tiff]);
  const chunk = Buffer.alloc(8 + exif.length + exif.length % 2);
  chunk.write("EXIF");
  chunk.writeUInt32LE(exif.length, 4);
  exif.copy(chunk, 8);
  const result = Buffer.concat([webp, chunk]);
  result.writeUInt32LE(result.length - 8, 4);
  return result;
}

const bytes = (b: Buffer) => new Response(new Uint8Array(b));

async function withFetch(mock: FetchImpl, work: () => Promise<void>) {
  setFetchForTesting(mock);
  try {
    await work();
  } finally {
    setFetchForTesting(null);
  }
}

test("parses public WhatsApp links and rejects unsupported URLs", () => {
  assert.equal(parseWhatsappLink(link), packId);
  assert.equal(parseWhatsappLink(`https://api.whatsapp.com/stickerpack/${packId}/?lg=en`), packId);
  assert.equal(parseWhatsappLink(`WA.ME/stickerpack/${packId}/?lg=en`), packId);
  for (const invalid of [link + "#x", link + "/extra", link.replace("https:", "http:"), link.replace("wa.me", "wa.me.evil.test"), "https://wa.me/stickerpack/%41"]) {
    assert.throws(() => parseWhatsappLink(invalid), /WhatsApp/);
  }
});

test("reads TIFF tag 0x5741 in both byte orders and ignores malformed EXIF", () => {
  for (const little of [true, false]) assert.deepEqual(metadataFromWebp(exifWebp(little)), { "sticker-pack-id": packId });
  assert.deepEqual(metadataFromWebp(webp), {});
  assert.deepEqual(metadataFromWebp(exifWebp(true).subarray(0, -12)), {});
});

test("reads WAS custom properties and gives overrides precedence", () => {
  const animation = Buffer.from(JSON.stringify({ metadata: { customProps: { original: true } } }));
  assert.deepEqual(metadataFromWas(Buffer.from(zipSync({ "animation/animation.json": animation }))), { original: true });
  assert.deepEqual(metadataFromWas(Buffer.from(zipSync({
    "animation/animation.json": animation,
    "animation/animation.json.overridden_metadata": Buffer.from('{"override":true}'),
  }))), { override: true });
});

function encryptedCatalogSticker(original: Buffer) {
  const mediaKey = Buffer.alloc(32, 42);
  const keys = Buffer.from(hkdfSync("sha256", mediaKey, Buffer.alloc(0), "WhatsApp Image Keys", 80));
  const iv = keys.subarray(0, 16);
  const cipher = createCipheriv("aes-256-cbc", keys.subarray(16, 48), iv);
  const ciphertext = Buffer.concat([cipher.update(original), cipher.final()]);
  const tag = createHmac("sha256", keys.subarray(48)).update(iv).update(ciphertext).digest().subarray(0, 10);
  const wire = Buffer.concat([ciphertext, tag]);
  const item = {
    "direct-path": "/v/fixture?key=1", mimetype: "image/webp", "media-key": mediaKey.toString("base64"),
    "file-hash": digest(original).toString("base64"), "enc-file-hash": digest(wire).toString("base64"),
    emojis: ["🌱"], "accessibility-text": "A sprout",
  };
  return { item, ciphertext, wire };
}

test("decrypts and authenticates WhatsApp catalog stickers before identifying a public pack", async () => {
  const original = exifWebp(true);
  const { item, ciphertext, wire } = encryptedCatalogSticker(original);
  let downloaded = wire;
  const metadata = { "sticker-pack-id": packId, name: "Fixture", publisher: "Author", stickers: [item] };
  await withFetch(async (url) => {
    const parsed = new URL(url);
    if (parsed.host === "static.whatsapp.net") {
      assert.equal(parsed.searchParams.get("id"), packId);
      assert.equal(parsed.searchParams.get("cat"), "sticker_pack_data");
      return Response.json([metadata]);
    }
    assert.equal(url, "https://mmg.whatsapp.net/v/fixture?key=1");
    return bytes(downloaded);
  }, async () => {
    const result = await readWhatsapp(`WA.ME/stickerpack/${packId}`);
    assert.equal(result.source, link);
    assert.deepEqual(result.stickers[0].data, original);
    assert.equal(result.stickers[0].description, "A sprout");
    assert.equal((await identifyPublicPack(original, "webp"))?.source, link);
    assert.equal(await identifyPublicPack(exifWebp(false), "webp"), null);
    downloaded = Buffer.concat([ciphertext, Buffer.alloc(10)]);
    await assert.rejects(packFromCatalog(metadata), /ciphertext/);
    item["enc-file-hash"] = digest(downloaded).toString("base64");
    await assert.rejects(packFromCatalog(metadata), /authentication/);
  });
});

test("downloads Business media with the phone query and verifies its SHA-256", async () => {
  let hash = digest(webp).toString("hex");
  await withFetch(async (url, init) => {
    assert.equal(new Headers(init.headers).get("authorization"), "Bearer fixture");
    if (url.startsWith("https://graph.facebook.com/")) {
      assert.equal(url, "https://graph.facebook.com/v27.0/123?phone_number_id=456");
      return Response.json({ url: "https://lookaside.fbsbx.com/media", mime_type: "image/webp", sha256: hash });
    }
    assert.equal(url, "https://lookaside.fbsbx.com/media");
    return bytes(webp);
  }, async () => {
    const options = { token: "fixture", version: "v27.0", phoneNumberId: "456" };
    assert.deepEqual(await downloadBusinessMedia({ id: "123" }, options), { data: webp, format: "webp" });
    hash = "0".repeat(64);
    await assert.rejects(downloadBusinessMedia({ id: "123" }, options), /media hash/);
  });
});

test("captured WhatsApp Business stickers keep their receiving phone ID for Graph media lookup", async (t) => {
  const directory = await mkdtemp(join(tmpdir(), "sticker-webhook-media-"));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const previous = process.env.WHATSAPP_ACCESS_TOKEN;
  process.env.WHATSAPP_ACCESS_TOKEN = "fixture";
  t.after(() => restoreEnv("WHATSAPP_ACCESS_TOKEN", previous));
  const payload = JSON.stringify({ object: "whatsapp_business_account", entry: [{ changes: [{ field: "messages", value: {
    metadata: { phone_number_id: "456", display_phone_number: "private" },
    messages: [{ type: "sticker", id: "message-123", from: "789", sticker: { id: "123" } }],
  } }] }] });
  saveEvents(payload, directory);
  const [filename] = await readdir(directory);
  const captured = join(directory, filename);
  const raw = await readFile(captured, "utf8");
  assert.deepEqual(JSON.parse(raw).entry[0].changes[0].value.metadata, { phone_number_id: "456" });
  assert.ok(!raw.includes('"from"'));
  await withFetch(async (url) => {
    if (new URL(url).hostname === "graph.facebook.com") {
      assert.equal(new URL(url).searchParams.get("phone_number_id"), "456");
      return Response.json({ url: "https://lookaside.fbsbx.com/media", mime_type: "image/webp" });
    }
    assert.equal(url, "https://lookaside.fbsbx.com/media");
    return bytes(webp);
  }, async () => {
    for (const path of [captured, join(directory, "original.json")]) {
      if (path !== captured) await writeFile(path, payload);
      assert.deepEqual((await readWhatsappBusiness(path)).stickers[0].data, webp);
    }
  });
});

test("verifies webhook subscriptions and writes only signed, deduplicated events", async (t) => {
  const directory = await mkdtemp(join(tmpdir(), "sticker-webhook-"));
  const server = createWebhookServer(directory, "verify", "secret");
  t.after(async () => {
    server.closeAllConnections();
    await new Promise<void>((resolve) => server.close(() => resolve()));
    await rm(directory, { recursive: true, force: true });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const address = server.address();
  assert(address && typeof address === "object");
  const url = `http://127.0.0.1:${address.port}/webhook`;
  const query = "?hub.mode=subscribe&hub.challenge=123&hub.verify_token=";
  assert.equal(await (await fetch(url + query + "verify")).text(), "123");
  assert.equal((await fetch(url + query + "wrong")).status, 403);
  const body = JSON.stringify({ object: "whatsapp_business_account", entry: [{ changes: [{ field: "messages", value: {
    messages: [{ type: "text", id: "abc", from: "123", text: { body: link } }],
  } }] }] });
  const post = (signature: string) => fetch(url, { method: "POST", body, headers: { "x-hub-signature-256": signature } });
  assert.equal((await post("sha256=" + "0".repeat(64))).status, 403);
  assert.deepEqual(await readdir(directory), []);
  const signature = "sha256=" + createHmac("sha256", "secret").update(body).digest("hex");
  assert.equal((await post(signature)).status, 200);
  assert.equal((await post(signature)).status, 200);
  const files = await readdir(directory);
  assert.equal(files.length, 1);
  const saved = await readFile(join(directory, files[0]), "utf8");
  assert(saved.includes(link));
  assert(!saved.includes('"from"'));
});

test("the WhatsApp bot binds to its configured interface and shuts down on SIGTERM", { timeout: 10_000 }, async (t) => {
  const inbox = await mkdtemp(join(tmpdir(), "sticker-bot-listener-"));
  t.after(() => rm(inbox, { recursive: true, force: true }));
  const bot = new URL("../src/providers/whatsapp-bot.ts", import.meta.url).href;
  const source = `
    import { serveWhatsappBot } from ${JSON.stringify(bot)};
    process.exitCode = await serveWhatsappBot(process.argv[1], 0, "https://download.example", "0.0.0.0");`;
  const child = spawn(process.execPath, ["--input-type=module", "-e", source, inbox], {
    env: { ...process.env, WHATSAPP_WEBHOOK_VERIFY_TOKEN: "verify", WHATSAPP_APP_SECRET: "secret",
      WHATSAPP_ACCESS_TOKEN: "fixture", WHATSAPP_PHONE_NUMBER_ID: "456" },
    stdio: ["ignore", "pipe", "inherit"],
  });
  const exited = once(child, "exit");
  try {
    const [ready] = await Promise.race([
      once(child.stdout, "data"),
      exited.then(() => { throw new Error("WhatsApp bot exited before listening"); }),
    ]);
    const address = /Listening on http:\/\/0\.0\.0\.0:(\d+)\/webhook/.exec(String(ready));
    assert.ok(address, String(ready));
    const challenge = await fetch(`http://127.0.0.1:${address[1]}/webhook?hub.mode=subscribe&hub.challenge=123&hub.verify_token=verify`);
    assert.equal(await challenge.text(), "123");
    child.kill("SIGTERM");
    assert.deepEqual(await exited, [0, null]);
  } finally {
    if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL");
    await exited;
  }
});

test("the WhatsApp bot restores collections and delivers shared pack archives", { timeout: 22_000 }, async (t) => {
  const directory = await mkdtemp(join(tmpdir(), "sticker-bot-"));
  t.after(() => rm(directory, { recursive: true, force: true }));
  for (const [key, value] of Object.entries({
    WHATSAPP_WEBHOOK_VERIFY_TOKEN: "verify", WHATSAPP_APP_SECRET: "secret",
    WHATSAPP_ACCESS_TOKEN: "fixture", WHATSAPP_PHONE_NUMBER_ID: "456", WHATSAPP_GRAPH_API_VERSION: "v27.0",
  })) {
    const previous = process.env[key];
    process.env[key] = value;
    t.after(() => restoreEnv(key, previous));
  }

  async function runBot(work: (post: (...messages: object[]) => Promise<Response>, local: string) => Promise<void>) {
    const listening = Promise.withResolvers<string>();
    const existing = process.rawListeners("SIGINT");
    const log = t.mock.method(console, "log", (message: string) => {
      const local = /^Listening on (http:\/\/127\.0\.0\.1:\d+)\/webhook$/.exec(message);
      if (local) listening.resolve(local[1]);
    });
    const running = serveWhatsappBot(directory, 0, "https://download.example");
    try {
      const local = await Promise.race([
        listening.promise,
        running.then(() => { throw new Error("Bot shut down before listening"); }),
      ]);
      const post = (...messages: object[]) => {
        const body = JSON.stringify({ object: "whatsapp_business_account", entry: [{ changes: [{ field: "messages", value: {
          metadata: { phone_number_id: "456" },
          messages: messages.map((message) => ({ from: "123", timestamp: String(Math.floor(Date.now() / 1000)), ...message })),
        } }] }] });
        const signature = "sha256=" + createHmac("sha256", "secret").update(body).digest("hex");
        return fetch(local + "/webhook", { method: "POST", body, headers: { "x-hub-signature-256": signature } });
      };
      await work(post, local);
    } finally {
      log.mock.restore();
      process.rawListeners("SIGINT").find((listener) => !existing.includes(listener))?.call(process);
      assert.equal(await running, 130);
    }
  }

  const replies: string[] = [];
  const collect = { id: "collect", type: "text", text: { body: "collect Vacation" } };
  const sticker = { id: "sticker", type: "sticker", sticker: { id: "789" } };
  const finish = { id: "finish", type: "text", text: { body: "finish" } };
  const shared = { id: "shared", type: "text", text: { body: `Try this sticker pack!\n“${link}”.` } };
  const mixed = { id: "mixed", type: "text", text: { body: `${link} or https://t.me/addstickers/Fixture` } };
  const nested = { id: "nested", type: "text", text: { body: `https://example.test/?ref=${link}` } };
  const text = (id: string, body: string) => ({ id, type: "text", text: { body } });
  const { item, wire } = encryptedCatalogSticker(webp);
  const stickerOrder = ["🌱", "🌿", "🍀"];
  const publicPack = { "sticker-pack-id": packId, name: "Public fixture", publisher: "Author",
    stickers: stickerOrder.map((emoji) => ({ ...item, emojis: [emoji] })) };
  let publicReads = 0;
  let publicReplies = 0;
  let mediaReads = 0;
  let rejectNextDownload = false;
  const status = () => {
    const database = new DatabaseSync(join(directory, ".whatsapp-bot", "bot.sqlite3"), { readOnly: true });
    try {
      return database.prepare("SELECT COUNT(*) AS count FROM jobs WHERE stage != 'done'").get()?.count;
    } finally {
      database.close();
    }
  };
  async function drain(attempts = 100) {
    for (let attempt = 0; attempt < attempts; attempt += 1) {
      if (status() === 0) return;
      await setTimeout(30);
    }
    assert.fail("The bot did not drain its queue");
  }

  await withFetch(async (url, init) => {
    if (url.endsWith("/456/messages")) {
      const payload = JSON.parse(String(init.body));
      assert.equal(payload.to, "123");
      replies.push(payload.text.body);
      if (rejectNextDownload && payload.text.body.includes("/download/")) {
        rejectNextDownload = false;
        return Response.json({ error: "Could not deliver." }, { status: 400 });
      }
      if (publicReads && payload.text.body.includes("/download/") && publicReplies++ === 0) {
        return Response.json({ error: "Try again." }, { status: 429, headers: { "Retry-After": "1" } });
      }
      return Response.json({ messages: [{ id: "outgoing" }] });
    }
    if (new URL(url).hostname === "static.whatsapp.net") {
      assert.equal(new URL(url).searchParams.get("id"), packId);
      publicReads++;
      return Response.json([publicPack]);
    }
    if (url === "https://mmg.whatsapp.net/v/fixture?key=1") return bytes(wire);
    if (url === "https://graph.facebook.com/v27.0/789?phone_number_id=456") {
      mediaReads++;
      return Response.json({ url: "https://lookaside.fbsbx.com/sticker", mime_type: "image/webp" });
    }
    assert.equal(url, "https://lookaside.fbsbx.com/sticker");
    return bytes(webp);
  }, async () => {
    await runBot(async (post) => {
      assert.equal((await post(collect, sticker)).status, 200);
      await drain();
      assert.equal(replies.length, 1);
      assert.match(replies[0], /up to 120/);
    });
    await runBot(async (post, local) => {
      assert.equal((await post(collect, sticker, finish, finish)).status, 200);
      await drain();
      assert.equal(replies.length, 2);
      const links = [...replies[1].matchAll(/https:\/\/download\.example(\/download\/\S+)/g)].map((match) => match[1]);
      assert.equal(links.length, 2);
      const mobile = await fetch(local + links[0]);
      assert.equal(mobile.status, 200);
      assert.equal(mobile.headers.get("cache-control"), "no-store");
      const mobilePack = await mobile.json() as { title: string; cover: string; stickers: { data: string }[] };
      assert.equal(mobilePack.title, "Vacation");
      assert.equal(mobilePack.stickers.length, 1);
      assert.equal((await fetch(local + links[1], { method: "HEAD" })).headers.get("content-type"), "application/zip");
      const legacy = await fetch(local + links[1]);
      const files = unzipSync(new Uint8Array(await legacy.arrayBuffer()));
      assert.equal((await fetch(local + links[1].replace(/pack-01\.wastickers$/, "pack-all.zip"))).status, 404);
      assert.equal(Buffer.from(files["cover.png"]).toString("base64"), mobilePack.cover);
      for (const index of ["001", "002", "003"]) {
        assert.equal(Buffer.from(files[`${index}.webp`]).toString("base64"), mobilePack.stickers[0].data);
      }
      assert.equal((await fetch(local + "/download/" + "a".repeat(43))).status, 404);
    });
    await runBot(async (post, local) => {
      assert.equal((await post(nested, text("unrelated", "Hello there"), mixed)).status, 200);
      await drain();
      assert.equal(replies.length, 3);
      assert.match(replies[2], /one public WhatsApp pack link at a time/i);
      assert.equal(publicReads, 0);

      assert.equal((await post(shared, shared)).status, 200);
      await drain(300);
      assert.equal(publicReads, 1);
      assert.equal(publicReplies, 2);
      assert.equal(replies[3], replies[4]);
      const download = /https:\/\/download\.example(\/download\/\S+\/pack\.stickerfiesta)/.exec(replies[4])?.[1];
      assert.ok(download);
      const mobile = await fetch(local + download);
      assert.equal(mobile.status, 200);
      const exported = await mobile.json() as { title: string; stickers: { emojis: string[] }[] };
      assert.equal(exported.title, "Public fixture");
      assert.deepEqual(exported.stickers.map(({ emojis }) => emojis), stickerOrder.map((emoji) => [emoji]));

      publicPack.stickers = Array.from({ length: 31 }, (_, index) => ({
        ...item, emojis: [stickerOrder[index % stickerOrder.length]],
      }));
      assert.equal((await post({ ...shared, id: "shared-large" })).status, 200);
      await drain(300);
      const links = [...(replies.at(-1) ?? "").matchAll(/https:\/\/download\.example(\/download\/\S+)/g)]
        .map((match) => match[1]);
      assert.equal(links.length, 2);
      assert.match(links[0], /\/pack\.stickerfiesta$/);
      assert.match(links[1], /\/pack-all\.zip$/);
      const head = await fetch(local + links[1], { method: "HEAD" });
      assert.equal(head.status, 200);
      assert.equal(head.headers.get("content-disposition"), 'attachment; filename="pack-all.zip"');
      assert.equal(head.headers.get("cache-control"), "no-store");
      assert.equal(await head.text(), "");
      const response = await fetch(local + links[1]);
      assert.equal(response.status, 200);
      const bytes = new Uint8Array(await response.arrayBuffer());
      assert.equal(response.headers.get("content-length"), String(bytes.byteLength));
      assert.equal(head.headers.get("content-length"), String(bytes.byteLength));
      const parts = unzipSync(bytes);
      assert.deepEqual(Object.keys(parts), ["pack-01.wastickers", "pack-02.wastickers"]);
      assert.deepEqual(Object.values(parts).map((part) =>
        Object.keys(unzipSync(part)).filter((name) => name.endsWith(".webp")).length), [28, 3]);
      const collection = await (await fetch(local + links[0])).json() as { stickers: unknown[] };
      assert.equal(collection.stickers.length, 31);

      const token = links[1].split("/")[2];
      await rm(join(directory, ".whatsapp-bot", "downloads", token, "pack-01.wastickers"));
      assert.equal((await fetch(local + links[1], { method: "HEAD" })).status, 404);
      assert.equal((await fetch(local + links[0], { method: "HEAD" })).status, 200);
      const database = new DatabaseSync(join(directory, ".whatsapp-bot", "bot.sqlite3"));
      try {
        assert.equal(database.prepare("UPDATE downloads SET expires = 0 WHERE token = ?").run(token).changes, 1);
      } finally {
        database.close();
      }
      assert.equal((await fetch(local + links[0], { method: "HEAD" })).status, 404);
      assert.equal((await fetch(local + links[1], { method: "HEAD" })).status, 404);
    });

    await runBot(async (post) => {
      rejectNextDownload = true;
      assert.equal((await post(text("retry-collect", "collect Keep this pack"),
        { ...sticker, id: "retry-sticker" }, text("retry-first-finish", "finish"))).status, 200);
      await drain();
      assert.match(replies.at(-1) ?? "", /\/download\//);
    });
    const firstReply = replies.at(-1);
    const firstReads = mediaReads;
    await runBot(async (post, local) => {
      const progress = text("retry-progress", "/STATUS");
      const replyCount = replies.length;
      assert.equal((await post(progress, progress)).status, 200);
      await drain();
      assert.equal(replies.length, replyCount + 1);
      assert.match(replies.at(-1) ?? "", /Keep this pack.*1 sticker received/s);
      assert.equal(mediaReads, firstReads, "Checking collection progress should not download sticker media.");
      assert.equal((await post(text("retry-second-finish", "finish"))).status, 200);
      await drain();
      assert.equal(mediaReads, firstReads, "The bot should resend the prepared archive without re-fetching media.");
      assert.equal(replies.at(-1), firstReply);
      const path = /https:\/\/download\.example(\/download\/\S+\/pack\.stickerfiesta)/.exec(firstReply ?? "")?.[1];
      assert.ok(path);
      assert.equal((await fetch(local + path)).status, 200);
      assert.equal((await post(text("retry-complete-progress", "status"))).status, 200);
      await drain();
      assert.match(replies.at(-1) ?? "", /No collection is open/);
    });

    await runBot(async (post, local) => {
      rejectNextDownload = true;
      assert.equal((await post(text("changed-collect", "collect Add one"),
        { ...sticker, id: "changed-first-sticker" }, text("changed-first-finish", "finish"))).status, 200);
      await drain();
      const old = replies.at(-1);
      const readsBeforeChange = mediaReads;
      assert.equal((await post({ ...sticker, id: "changed-second-sticker" }, text("changed-second-finish", "finish"))).status, 200);
      await drain();
      assert.equal(mediaReads, readsBeforeChange + 2);
      assert.notEqual(replies.at(-1), old);
      const updatedPath = /https:\/\/download\.example(\/download\/\S+\/pack\.stickerfiesta)/.exec(replies.at(-1) ?? "")?.[1];
      assert.ok(updatedPath);
      const updated = await (await fetch(local + updatedPath)).json() as { stickers: unknown[] };
      assert.equal(updated.stickers.length, 2);

      rejectNextDownload = true;
      assert.equal((await post(text("expired-collect", "collect Expires"),
        { ...sticker, id: "expired-sticker" }, text("expired-first-finish", "finish"))).status, 200);
      await drain();
      const expiredReply = replies.at(-1);
      const expiredToken = /\/download\/([A-Za-z0-9_-]+)\/pack\.stickerfiesta/.exec(expiredReply ?? "")?.[1];
      assert.ok(expiredToken);
      const database = new DatabaseSync(join(directory, ".whatsapp-bot", "bot.sqlite3"));
      try {
        assert.equal(database.prepare("UPDATE downloads SET expires = 0 WHERE token = ?").run(expiredToken).changes, 1);
      } finally {
        database.close();
      }
      const readsBeforeExpiry = mediaReads;
      assert.equal((await post(text("expired-second-finish", "finish"))).status, 200);
      await drain();
      assert.equal(mediaReads, readsBeforeExpiry + 1);
      assert.notEqual(replies.at(-1), expiredReply);
    });
  });
});

test("reads ordered Desktop rows and rejects journals, unsafe paths, ambiguous positions and invalid schema", async (t) => {
  const dir = await mkdtemp(join(tmpdir(), "sticker-desktop-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const database = join(dir, "Sticker.sqlite");
  const reference = join(dir, "pack.json");
  const db = new DatabaseSync(database);
  db.exec(`
    PRAGMA journal_mode = WAL;
    CREATE TABLE ZWACDABSTRACTSTICKERPACK (Z_PK INTEGER, ZSTICKERPACKID TEXT, ZNAME TEXT, ZPUBLISHER TEXT,
      ZSTICKERCOUNT INTEGER, ZTRAYIMAGEFILEPATH TEXT, ZTRAYFILELENGTH INTEGER);
    CREATE TABLE ZWACDSTICKER (ZSTICKERPACK INTEGER, ZSORT INTEGER, ZRELATIVEIMAGEPATH TEXT,
      ZACCESSIBILITYTEXT TEXT, ZFILELENGTH INTEGER);
    INSERT INTO ZWACDABSTRACTSTICKERPACK VALUES (1, 'fixture', 'Desktop', 'Author', 2, 'cover.png', ${png.length});
    INSERT INTO ZWACDSTICKER VALUES (1, 40, 'last.webp', 'Last', ${webp.length}), (1, 10, 'first.webp', 'First', ${webp.length});
  `);
  db.close();
  await Promise.all([
    writeFile(reference, JSON.stringify({ database: "Sticker.sqlite", assets: ".", pack_id: "fixture" })),
    writeFile(join(dir, "first.webp"), webp), writeFile(join(dir, "last.webp"), webp), writeFile(join(dir, "cover.png"), png),
  ]);
  const result = await readWhatsappDesktop(reference);
  assert.deepEqual(result.stickers.map(({ name, description }) => [name, description]), [["first", "First"], ["last", "Last"]]);
  assert.deepEqual(result.cover, png);
  assert(!(await readdir(dir)).some((file) => file.startsWith("Sticker.sqlite-")));
  await writeFile(database + "-wal", "");
  await assert.rejects(readWhatsappDesktop(reference), /checkpointed/);
  await rm(database + "-wal");
  const update = (sql: string) => {
    const writable = new DatabaseSync(database);
    try { writable.exec(sql); } finally { writable.close(); }
  };
  update("UPDATE ZWACDSTICKER SET ZRELATIVEIMAGEPATH = '../outside.webp' WHERE ZSORT = 10");
  await assert.rejects(readWhatsappDesktop(reference), /unsafe/);
  update("UPDATE ZWACDSTICKER SET ZSORT = 10");
  await assert.rejects(readWhatsappDesktop(reference), /ambiguous/);
  update("DROP TABLE ZWACDSTICKER");
  await assert.rejects(readWhatsappDesktop(reference), /schema/);
});

test("the desktop snapshot CLI discovers and exports a whole local pack", async (t) => {
  const dir = await mkdtemp(join(tmpdir(), "fiesta-snapshot-cli-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const database = join(dir, "Sticker.sqlite");
  const green = await sharp(rgba.subarray(4), { raw }).webp().toBuffer();
  const db = new DatabaseSync(database);
  try {
    db.exec(`
      CREATE TABLE ZWACDABSTRACTSTICKERPACK (Z_PK INTEGER, ZSTICKERPACKID TEXT, ZNAME TEXT, ZPUBLISHER TEXT,
        ZSTICKERCOUNT INTEGER, ZTRAYIMAGEFILEPATH TEXT, ZTRAYFILELENGTH INTEGER);
      CREATE TABLE ZWACDSTICKER (ZSTICKERPACK INTEGER, ZSORT INTEGER, ZRELATIVEIMAGEPATH TEXT,
        ZACCESSIBILITYTEXT TEXT, ZFILELENGTH INTEGER);
      INSERT INTO ZWACDABSTRACTSTICKERPACK VALUES (1, 'tickets', 'Tickets', 'Fiesta', 31, 'cover.png', ${png.length});
      INSERT INTO ZWACDABSTRACTSTICKERPACK VALUES (2, 'missing', 'Other Pack', NULL, 3, NULL, NULL);
    `);
    const insert = db.prepare("INSERT INTO ZWACDSTICKER VALUES (1, ?, ?, '', ?)");
    for (let index = 30; index >= 0; index--) {
      insert.run(index, index === 30 ? "green.webp" : "red.webp", index === 30 ? green.length : webp.length);
    }
  } finally {
    db.close();
  }
  const before = await readFile(database);
  const run = (...args: string[]) => promisify(execFile)(process.execPath, ["src/cli.ts", ...args]);
  const { stdout } = await run("whatsapp-desktop-packs", "--database", database);
  assert.deepEqual(JSON.parse(stdout), [
    { pack_id: "missing", title: "Other Pack", publisher: "", sticker_count: 3, sticker_rows: 0 },
    { pack_id: "tickets", title: "Tickets", publisher: "Fiesta", sticker_count: 31, sticker_rows: 31 },
  ]);
  await Promise.all([
    writeFile(join(dir, "red.webp"), webp), writeFile(join(dir, "green.webp"), green),
    writeFile(join(dir, "cover.png"), png),
  ]);
  const output = join(dir, "output");
  const args = ["transfer", "--from", "whatsapp-desktop", "--to", "mobile", "--target", output];
  const selection = ["--database", database, "--assets", dir, "--pack-id", "tickets"];
  await assert.rejects(run(...args, ...selection, "--ref", "other.json"), /Use either/);
  const { stdout: result } = await run(...args, ...selection, "--title", "Private Tickets");
  assert.match(result, /Exported 31 stickers/);
  const [revision] = await readdir(output);
  const mobile = JSON.parse(await readFile(join(output, revision, "pack.stickerfiesta"), "utf8"));
  assert.equal(mobile.title, "Private Tickets");
  assert.equal(mobile.stickers.length, 31);
  const colorAt = async (index: number) => {
    const data = Buffer.from(mobile.stickers[index].data, "base64");
    const pixel = await sharp(data).extract({ left: 256, top: 256, width: 1, height: 1 }).raw().toBuffer();
    return pixel[0] > pixel[1] ? "red" : "green";
  };
  assert.equal(await colorAt(0), "red");
  assert.equal(await colorAt(29), "red");
  assert.equal(await colorAt(30), "green");
  assert.match((await run(...args, ...selection, "--title", "Private Tickets")).stdout, /Unchanged 31 stickers/);
  assert.deepEqual(await readFile(database), before);
  await writeFile(database + "-wal", "");
  await assert.rejects(run("whatsapp-desktop-packs", "--database", database), /checkpointed/);
});

test("reads Slack artwork and resolves aliases in selection order", async (t) => {
  const previous = process.env.SLACK_BOT_TOKEN;
  process.env.SLACK_BOT_TOKEN = "fixture";
  t.after(() => restoreEnv("SLACK_BOT_TOKEN", previous));
  await withFetch(async (url, init) => {
    if (url === "https://slack.com/api/emoji.list") {
      assert.equal(new Headers(init.headers).get("authorization"), "Bearer fixture");
      return Response.json({ ok: true, emoji: { alias: "alias:source", source: "https://emoji.slack-edge.com/source.png", loop: "alias:loop" } });
    }
    assert.equal(url, "https://emoji.slack-edge.com/source.png");
    return bytes(png);
  }, async () => {
    assert.deepEqual((await readSlack(" alias , source, alias ")).stickers.map((s) => s.name), ["alias", "source"]);
    await assert.rejects(readSlack("loop"), /circular/);
  });
});

function restoreEnv(key: string, value: string | undefined) {
  if (value === undefined) delete process.env[key];
  else process.env[key] = value;
}

test("validates hosted Slack artwork and retries GET admin.emoji.add on 429", async (t) => {
  const previous = process.env.SLACK_ADMIN_TOKEN;
  process.env.SLACK_ADMIN_TOKEN = "fixture";
  t.after(() => restoreEnv("SLACK_ADMIN_TOKEN", previous));
  const { preparedArtwork } = await import("../src/receivers.ts");
  const [entry] = await preparedArtwork(pack, "slack");
  const { name, data: artwork } = entry;
  let uploadAttempts = 0;
  let hosted = Buffer.from("different");
  await withFetch(async (url, init) => {
    const parsed = new URL(url);
    if (parsed.host === "files.example") {
      assert.equal(parsed.pathname, "/emoji/" + name);
      return bytes(hosted);
    }
    assert.equal(parsed.pathname, "/api/admin.emoji.add");
    assert.equal(init.method, "GET");
    assert.equal(init.body, undefined);
    assert.equal(parsed.searchParams.get("name"), "test_pack_001");
    assert.equal(parsed.searchParams.get("url"), "https://files.example/emoji/" + name);
    uploadAttempts += 1;
    if (uploadAttempts === 1) return new Response("", { status: 429, headers: { "Retry-After": "0" } });
    return Response.json({ ok: true });
  }, async () => {
    await assert.rejects(writeSlack(pack, "https://127.0.0.1/emoji"), /public HTTPS/i);
    await assert.rejects(writeSlack(pack, "https://files.example/emoji"), /does not match/);
    assert.equal(uploadAttempts, 0);
    hosted = Buffer.from(artwork);
    assert.match(await writeSlack(pack, "https://files.example/emoji"), /Published 1/);
    assert.equal(uploadAttempts, 2);
  });
});

test("reads Teams PNG names and uploads prepared Graph payloads", async (t) => {
  const previous = process.env.TEAMS_GRAPH_ACCESS_TOKEN;
  process.env.TEAMS_GRAPH_ACCESS_TOKEN = "fixture";
  t.after(() => restoreEnv("TEAMS_GRAPH_ACCESS_TOKEN", previous));
  await withFetch(async (url, init) => {
    assert.equal(new Headers(init.headers).get("authorization"), "Bearer fixture");
    if (init.method === "GET") {
      assert.match(url, /\/customEmojis\/one\/\$value$/);
      return bytes(png);
    }
    assert.equal(init.method, "POST");
    const payload = JSON.parse(String(init.body));
    assert.equal(payload.displayName, "fixture_001");
    assert.equal(payload.contentType, "image/png");
    const image = await sharp(Buffer.from(payload.contentBytes, "base64")).metadata();
    assert.equal(image.width, 128);
    assert.equal(image.height, 128);
    return Response.json({ displayName: "fixture_001" });
  }, async () => {
    assert.equal((await readTeams("one, one")).stickers.length, 1);
    assert.match(await writeTeams(pack, "fixture"), /Uploaded 1/);
    await assert.rejects(writeTeams(pack, "bad prefix"), /prefix/);
  });
});

test("uploads animated GIFs to GIPHY with the multipart channel and tags", async (t) => {
  for (const [key, value] of Object.entries({ GIPHY_API_KEY: "fixture", GIPHY_CHANNEL: "test-channel" })) {
    const previous = process.env[key];
    process.env[key] = value;
    t.after(() => restoreEnv(key, previous));
  }
  const animated = createPack({ title: "Animated", stickers: [createSticker({ name: "Blink", format: "gif", data: gif })] });
  let uploads = 0;
  await withFetch(async (url, init) => {
    assert.equal(url, "https://upload.giphy.com/v1/gifs");
    assert.equal(init.method, "POST");
    const form = await new Response(init.body as Uint8Array<ArrayBuffer>, { headers: init.headers }).formData();
    assert.equal(form.get("api_key"), "fixture");
    assert.equal(form.get("username"), "test-channel");
    assert.equal(form.get("tags"), "one,two");
    const file = form.get("file");
    assert(file instanceof File);
    assert.equal(file.name, "sticker-001.gif");
    assert.equal((await sharp(Buffer.from(await file.arrayBuffer())).metadata()).pages, 2);
    uploads += 1;
    return Response.json({ data: { id: "fixture-1" } });
  }, async () => {
    await assert.rejects(writeGiphy(pack, "-"), /static/);
    assert.equal(await writeGiphy(animated, " one, ,two "), "GIPHY upload IDs: fixture-1");
    assert.equal(uploads, 1);
  });
});

test("reports the stopped item after partial publishing without sending the remaining stickers", async (t) => {
  const still = createPack({ title: "Partial", stickers: Array.from({ length: 3 }, (_, i) =>
    createSticker({ name: `Still ${i + 1}`, format: "png", data: png }),
  ) });
  const animated = createPack({ title: "Partial", stickers: Array.from({ length: 3 }, (_, i) =>
    createSticker({ name: `Blink ${i + 1}`, format: "gif", data: gif }),
  ) });
  const credentials = ["SLACK_ADMIN_TOKEN", "TEAMS_GRAPH_ACCESS_TOKEN", "GIPHY_API_KEY"];
  for (const key of credentials) {
    const previous = process.env[key];
    process.env[key] = "private-fixture-token";
    t.after(() => restoreEnv(key, previous));
  }
  const { preparedArtwork } = await import("../src/receivers.ts");
  const hosted = new Map((await preparedArtwork(still, "slack")).map(({ name, data }) => [name, data]));

  for (const [provider, stopped, destination, publish] of [
    ["Slack", "partial_002", "Slack organization", () => writeSlack(still, "https://files.example/emoji")],
    ["Teams", "fixture_002", "Teams tenant", () => writeTeams(still, "fixture")],
    ["GIPHY", "sticker-002.gif", "GIPHY account", () => writeGiphy(animated, "-")],
  ] as const) {
    await t.test(provider, async () => {
      let attempts = 0;
      await withFetch(async (url, init) => {
        const parsed = new URL(url);
        if (parsed.host === "files.example") {
          const artwork = hosted.get(parsed.pathname.slice("/emoji/".length));
          assert.ok(artwork);
          return bytes(artwork);
        }
        attempts += 1;
        if (provider === "Slack") {
          assert.equal(parsed.searchParams.get("name"), `partial_00${attempts}`);
          if (attempts === 2) throw new TypeError("private-fixture-token");
          return Response.json({ ok: true });
        }
        if (provider === "Teams") {
          const payload = JSON.parse(String(init.body));
          assert.equal(payload.displayName, `fixture_00${attempts}`);
          return attempts === 2 ? new Response("Busy", { status: 503 }) : Response.json(payload);
        }
        return attempts === 2 ? new Response("Unexpected reply") : Response.json({ data: { id: "confirmed-1" } });
      }, async () => {
        await assert.rejects(publish(), (error: Error) => {
          assert.match(error.message, new RegExp(`${provider} confirmed 1 of 3 uploads`));
          assert.ok(error.message.includes(stopped));
          assert.ok(error.message.includes(`Check your ${destination} before retrying.`));
          assert.doesNotMatch(error.message, /check your connection and retry|private-fixture-token/i);
          if (provider === "GIPHY") assert.match(error.message, /confirmed-1/);
          return true;
        });
        assert.equal(attempts, 2);
      });
    });
  }
});
