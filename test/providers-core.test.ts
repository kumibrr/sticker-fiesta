import assert from "node:assert/strict";
import crypto from "node:crypto";
import { gzipSync } from "node:zlib";
import { afterEach, test } from "node:test";
import sharp from "sharp";
import { setFetchForTesting } from "../src/http.ts";
import type { FetchImpl } from "../src/http.ts";
import { encodeFrames } from "../src/media.ts";
import { createPack, createSticker } from "../src/model.ts";
import { readDiscord, writeDiscord } from "../src/providers/discord.ts";
import { readMatrix, writeMatrix } from "../src/providers/matrix.ts";
import { readSignal } from "../src/providers/signal.ts";
import { readTelegram, updateTelegram, writeTelegram } from "../src/providers/telegram.ts";

function mockFetch(handler: (url: URL, init: RequestInit) => Response | Promise<Response>) {
  const fetch: FetchImpl = (url, init) => Promise.resolve(handler(new URL(url), init));
  setFetchForTesting(fetch);
}

afterEach(() => setFetchForTesting(null));

const png = await sharp({
  create: { width: 8, height: 8, channels: 4, background: "#ff000080" },
}).png().toBuffer();
const image = () => new Response(new Uint8Array(png));
const artwork = createSticker({ name: "Happy cat", format: "png", data: png, emojis: ["😺"] });
const pack = createPack({ title: "Cats", stickers: [artwork], cover: png });
const telegram = (result: unknown) => Response.json({ ok: true, result });
const lottie = (size: number, end = 60) =>
  Buffer.from(JSON.stringify({ w: size, h: size, fr: 30, ip: 0, op: end, layers: [] }));
const tgs = (name: string, end: number) =>
  createSticker({ name, format: "tgs", data: gzipSync(lottie(512, end)), emojis: ["😺", "😺", "🐈"] });

function withEnv(t: import("node:test").TestContext, values: Record<string, string>) {
  for (const [name, value] of Object.entries(values)) {
    const previous = process.env[name];
    process.env[name] = value;
    t.after(() => {
      if (previous === undefined) delete process.env[name];
      else process.env[name] = previous;
    });
  }
}
const telegramEnv = { TELEGRAM_BOT_TOKEN: "123456:abcdefghijklmnopqrstuv" };
const discordEnv = { DISCORD_BOT_TOKEN: "fixture.token" };
const matrixEnv = { MATRIX_HOMESERVER: "https://matrix.example", MATRIX_ACCESS_TOKEN: "fixture" };

test("Telegram reads a custom emoji set and its thumbnail", async (t) => {
  withEnv(t, telegramEnv);
  mockFetch((url) => {
    if (url.pathname.endsWith("/getStickerSet")) {
      assert.equal(url.searchParams.get("name"), "Cats");
      return telegram({ title: "Cats", sticker_type: "custom_emoji", thumbnail: { file_id: "cover" },
        stickers: [{ file_id: "asset", emoji: "😺" }] });
    }
    if (url.pathname.endsWith("/getFile")) return telegram({ file_path: "stickers/cat.png" });
    assert.ok(url.pathname.endsWith("/stickers/cat.png"));
    return image();
  });
  const result = await readTelegram("https://t.me/addstickers/Cats");
  assert.equal(result.source, "https://t.me/addemoji/Cats");
  assert.deepEqual(result.stickers[0], createSticker({ ...artwork, name: "Sticker 1" }));
  assert.equal((await sharp(result.cover!).metadata()).format, "png");
});

test("Telegram downloads stickers concurrently and preserves pack order", async (t) => {
  withEnv(t, telegramEnv);
  let active = 0;
  let peak = 0;
  const entries = Array.from({ length: 10 }, (_, index) => ({ file_id: String(index), emoji: String(index) }));
  mockFetch(async (url) => {
    if (url.pathname.endsWith("/getStickerSet")) return telegram({ title: "Cats", stickers: entries });
    if (url.pathname.endsWith("/getFile")) return telegram({ file_path: `stickers/${url.searchParams.get("file_id")}.png` });
    peak = Math.max(peak, ++active);
    await new Promise((resolve) => setTimeout(resolve, url.pathname.endsWith("/0.png") ? 20 : 1));
    active--;
    return image();
  });
  const result = await readTelegram("Cats");
  assert.ok(peak > 1 && peak <= 6, `peak downloads: ${peak}`);
  assert.deepEqual(result.stickers.map((sticker) => sticker.emojis[0]), entries.map((entry) => entry.emoji));
});

test("Telegram stages all assets before creating a set and adds overflow sequentially", async (t) => {
  withEnv(t, telegramEnv);
  const actions: string[] = [];
  let uploads = 0;
  let published = 51;
  let verificationUnavailable = false;
  mockFetch((url, init) => {
    const action = url.pathname.split("/").at(-1)!;
    actions.push(action);
    if (action === "getMe") return telegram({ username: "TestBot" });
    if (action === "uploadStickerFile") {
      assert.match(Buffer.from(init.body as Uint8Array).toString(), /animated/);
      return telegram({ file_id: `file-${++uploads}` });
    }
    if (action === "getStickerSet") {
      assert.equal(url.searchParams.get("name"), "Cats_by_testbot");
      if (verificationUnavailable) return Response.json({ ok: false, description: "Not available" }, { status: 400 });
      return telegram({ sticker_type: "regular", stickers: Array.from({ length: published }, () => ({})) });
    }
    const payload = JSON.parse(init.body as string);
    if (action === "createNewStickerSet") {
      assert.equal(payload.stickers.length, 50);
      assert.deepEqual(payload.stickers[0].emoji_list, ["😺", "🐈"]);
    } else {
      assert.equal(action, "addStickerToSet");
      assert.equal(payload.sticker.sticker, "file-51");
    }
    return telegram(true);
  });
  const collection = createPack({ title: "Cats", stickers: Array(51).fill(tgs("Cat", 60)) });
  assert.equal(await writeTelegram(collection, "7/Cats_by_testbot"), "https://t.me/addstickers/Cats_by_testbot");
  const expected = ["getMe", ...Array(51).fill("uploadStickerFile"), "createNewStickerSet", "addStickerToSet", "getStickerSet"];
  assert.deepEqual(actions, expected);
  await assert.rejects(writeTelegram(createPack({ title: "Cats", stickers: [tgs("Long", 91)] }),
    "7/Cats_by_testbot"), /valid 512×512 TGS/);
  assert.deepEqual(actions, expected);
  published = 50;
  uploads = 0;
  actions.length = 0;
  await assert.rejects(writeTelegram(collection, "7/Cats_by_testbot"),
    /sticker count of 50.*https:\/\/t\.me\/addstickers\/Cats_by_testbot\. Expected 51\..*before retrying/i);
  assert.deepEqual(actions, expected);
  verificationUnavailable = true;
  uploads = 0;
  actions.length = 0;
  await assert.rejects(writeTelegram(collection, "7/Cats_by_testbot"),
    /could not verify.*https:\/\/t\.me\/addstickers\/Cats_by_testbot.*before retrying/i);
  assert.deepEqual(actions, expected);
});

test("Telegram publishes APNG artwork labeled as PNG as a video sticker", async (t) => {
  withEnv(t, telegramEnv);
  const red = { width: 1, height: 1, rgba: Buffer.from([255, 0, 0, 255]) };
  const blue = { ...red, rgba: Buffer.from([0, 0, 255, 255]) };
  const data = await encodeFrames([red, blue], [100, 100], "PNG", [32, 32]);
  mockFetch((url, init) => {
    if (url.pathname.endsWith("/getMe")) return telegram({ username: "TestBot" });
    if (url.pathname.endsWith("/getStickerSet")) return telegram({ sticker_type: "regular", stickers: [{}] });
    if (url.pathname.endsWith("/uploadStickerFile")) {
      const body = Buffer.from(init.body as Uint8Array);
      assert.match(body.toString(), /filename="sticker\.webm"\r\nContent-Type: video\/webm/);
      assert.ok(body.includes(Buffer.from([0x1a, 0x45, 0xdf, 0xa3])));
      return telegram({ file_id: "video-file" });
    }
    assert.ok(url.pathname.endsWith("/createNewStickerSet"));
    assert.equal(JSON.parse(init.body as string).stickers[0].format, "video");
    return telegram(true);
  });
  const animated = createPack({ ...pack, stickers: [createSticker({ ...artwork, data, format: "png" })] });
  assert.equal(await writeTelegram(animated, "7/Cats_by_testbot"), "https://t.me/addstickers/Cats_by_testbot");
});

test("Discord reads guild stickers in selection order and normalizes emoji tags", async (t) => {
  withEnv(t, discordEnv);
  mockFetch((url, init) => {
    if (url.host === "cdn.discordapp.com") {
      assert.equal(new Headers(init.headers).get("authorization"), null);
      return image();
    }
    assert.match(url.pathname, /\/guilds\/42(?:\/stickers)?$/);
    return Response.json(url.pathname.endsWith("/stickers") ? [
      { id: "11", name: "First", format_type: 1, tags: "😺, 😺, GRINNING FACE" },
      { id: "12", name: "Second", format_type: 2, description: "Cat" },
    ] : { name: "Cats" });
  });
  const result = await readDiscord("42/12,11,12");
  assert.deepEqual(result.stickers.map((sticker) => [sticker.name, sticker.format, sticker.emojis]),
    [["Second", "apng", []], ["First", "png", ["😺", "😀"]]]);
  const fromChannel = await readDiscord("https://discord.com/channels/42/99");
  assert.deepEqual(fromChannel.stickers.map((sticker) => sticker.name), ["First", "Second"]);
  assert.equal(fromChannel.source, "https://discord.com/channels/42");
  const shared = await readDiscord("Try this channel: <https://discord.com/channels/42/99>.");
  assert.equal(shared.source, fromChannel.source);
  const message = await readDiscord("Copied message: <https://ptb.discord.com/channels/42/99/123>.");
  assert.deepEqual(message, fromChannel);
  await assert.rejects(readDiscord("https://discord.com/channels/@me/99/123"), /Discord server link/);
  await assert.rejects(readDiscord("https://discord.com/channels/@me/99"), /Discord server link/);
  await assert.rejects(readDiscord("https://example.test/discord.com/channels/42/99"), /Discord server link/);
  await assert.rejects(readDiscord("https://example.test/?ref=https://discord.com/channels/42/99"), /Discord server link/);
  await assert.rejects(readDiscord("Try https://discord.com/channels/42/99.invalid"), /Discord server link/);
});

test("Discord rejects multiple server links before importing or publishing", async (t) => {
  withEnv(t, discordEnv);
  let requests = 0;
  mockFetch((url) => {
    requests++;
    return Response.json(url.pathname.endsWith("/stickers") ? [] : { name: "Cats" });
  });
  const ambiguous = "Use <https://discord.com/channels/42/99> or https://ptb.discord.com/channels/43/98/123.";
  await assert.rejects(readDiscord(ambiguous), /one Discord server link at a time/i);
  await assert.rejects(writeDiscord(pack, ambiguous), /one Discord server link at a time/i);
  assert.equal(requests, 0);
});

test("Discord checks name conflicts, guild capacity and Lottie eligibility before uploading", async (t) => {
  withEnv(t, discordEnv);
  let features: string[] = [];
  let entries = [{ id: "11", name: "happy CAT" }];
  let uploads = 0;
  let forbidden = false;
  mockFetch((url, init) => {
    if (init.method === "POST") {
      uploads += 1;
      assert.match(Buffer.from(init.body as Uint8Array).toString(), /filename="sticker.png"/);
      if (forbidden) return new Response(null, { status: 403 });
      return Response.json({ id: "999" });
    }
    return Response.json(url.pathname.endsWith("/stickers") ? entries : { name: "Cats", features });
  });
  await assert.rejects(writeDiscord(pack, "42"), /matching sticker names/);
  entries = Array.from({ length: 5 }, (_, i) => ({ id: String(i + 11), name: `Other ${i}` }));
  await assert.rejects(writeDiscord(pack, "42"), /0 sticker slots free/);
  const animated = createPack({ title: "Cats", stickers: [
    createSticker({ name: "Animated", data: lottie(320), format: "lottie" }),
  ] });
  await assert.rejects(writeDiscord(animated, "42"), /Verified or Partnered/);
  assert.equal(uploads, 0);
  features = ["MORE_STICKERS"];
  forbidden = true;
  await assert.rejects(writeDiscord(pack, "42"), /HTTP 403/);
  forbidden = false;
  assert.equal(await writeDiscord(pack, "42"), "https://discord.com/channels/42");
  assert.equal(uploads, 2);
});

test("Discord resumes a partial upload without duplicating stickers, including a committed request that returned an error", async (t) => {
  withEnv(t, discordEnv);
  const trio = createPack({ title: "Cats", stickers: [
    artwork, createSticker({ ...artwork, name: "Second cat" }), createSticker({ ...artwork, name: "Third cat" }),
  ] });
  const entries: { id: string; name: string; description: string | null; tags: string; format_type: number }[] = [
    { id: "70", name: "Existing One", description: null, tags: "", format_type: 1 },
    { id: "71", name: "Existing Two", description: null, tags: "", format_type: 1 },
  ];
  const assets = new Map<string, Buffer>();
  const posted: string[] = [];
  let delayedId = "";
  mockFetch(async (url, init) => {
    if (url.host === "cdn.discordapp.com") {
      assert.equal(new Headers(init.headers).get("authorization"), null);
      const id = url.pathname.split("/").at(-1)?.replace(/\.png$/, "") ?? "";
      const asset = assets.get(id);
      assert.ok(asset);
      return new Response(new Uint8Array(asset));
    }
    if (init.method === "POST") {
      const body = await new Response(new Uint8Array(init.body as Uint8Array), { headers: init.headers }).formData();
      const name = String(body.get("name"));
      const id = String(90 + posted.length);
      const file = body.get("file");
      assert.ok(file && typeof file !== "string");
      const original = Buffer.from(await file.arrayBuffer());
      const data = posted.length === 0 ? await sharp(original).png({ compressionLevel: 0 }).toBuffer() : original;
      assets.set(id, data);
      entries.push({
        id, name, description: String(body.get("description") ?? "") || null,
        tags: String(body.get("tags")), format_type: 1,
      });
      posted.push(name);
      if (posted.length === 2) {
        delayedId = id;
        return Response.json({ message: "Transient failure" }, { status: 500 });
      }
      return Response.json({ id });
    }
    return Response.json(url.pathname.endsWith("/stickers") ? entries.filter(({ id }) => id !== delayedId) : { name: "Cats" });
  });
  await assert.rejects(writeDiscord(trio, "44"), /confirmed 1\/3/);
  assert.deepEqual(posted, ["Happy cat", "Second cat"]);
  await assert.rejects(writeDiscord(trio, "44"), /previous upload for 'Second cat' is still unconfirmed/);
  assert.deepEqual(posted, ["Happy cat", "Second cat"]);
  delayedId = "";
  assert.equal(await writeDiscord(trio, "44"), "https://discord.com/channels/44");
  assert.deepEqual(posted, ["Happy cat", "Second cat", "Third cat"]);
  assert.equal(await writeDiscord(trio, "44"), "https://discord.com/channels/44");
  assert.equal(posted.length, 3);

  const second = entries.find(({ name }) => name === "Second cat");
  assert.ok(second);
  assets.set(second.id, await sharp({
    create: { width: 320, height: 320, channels: 4, background: "#15996d" },
  }).png().toBuffer());
  entries.pop();
  await assert.rejects(writeDiscord(trio, "44"), /matching sticker names.*Second cat/);
  assert.equal(posted.length, 3);
});

test("Discord waits for a short rate limit and retries only the rejected sticker", async (t) => {
  withEnv(t, discordEnv);
  const trio = createPack({ title: "Cats", stickers: [
    artwork, createSticker({ ...artwork, name: "Second cat" }), createSticker({ ...artwork, name: "Third cat" }),
  ] });
  const uploads: { name: string; time: number }[] = [];
  mockFetch(async (url, init) => {
    if (init.method !== "POST") return Response.json(url.pathname.endsWith("/stickers") ? [] : { name: "Cats" });
    const body = await new Response(new Uint8Array(init.body as Uint8Array), { headers: init.headers }).formData();
    uploads.push({ name: String(body.get("name")), time: performance.now() });
    if (uploads.length === 2) {
      return Response.json({ retry_after: 0.04 }, { status: 429, headers: { "Retry-After": "0.02" } });
    }
    return Response.json({ id: String(90 + uploads.length) });
  });
  assert.equal(await writeDiscord(trio, "106"), "https://discord.com/channels/106");
  assert.deepEqual(uploads.map(({ name }) => name), ["Happy cat", "Second cat", "Second cat", "Third cat"]);
  assert.ok(uploads[2].time - uploads[1].time >= 30);
});

test("Discord reports long and repeated rate limits without unconfirmed upload state", async (t) => {
  withEnv(t, discordEnv);
  let uploads = 0;
  let wait: string | null = "65";
  mockFetch((url, init) => {
    if (init.method !== "POST") return Response.json(url.pathname.endsWith("/stickers") ? [] : { name: "Cats" });
    uploads++;
    return wait === null ? Response.json({ id: "91" })
      : new Response(null, { status: 429, headers: { "Retry-After": wait } });
  });
  await assert.rejects(writeDiscord(pack, "107"), /confirmed 0\/1.*rate-limited.*try again in 65 seconds/i);
  assert.equal(uploads, 1);
  wait = "0.01";
  await assert.rejects(writeDiscord(pack, "107"), /rate-limited.*try again in 1 second/i);
  assert.equal(uploads, 3);
  wait = null;
  assert.equal(await writeDiscord(pack, "107"), "https://discord.com/channels/107");
  assert.equal(uploads, 4);
});

test("Discord prevents simultaneous uploads to the same server without blocking another server", async (t) => {
  withEnv(t, discordEnv);
  const started = Promise.withResolvers<void>();
  const release = Promise.withResolvers<void>();
  const posted: string[] = [];
  mockFetch(async (url, init) => {
    if (init.method === "POST") {
      posted.push(url.pathname);
      if (url.pathname === "/api/v10/guilds/45/stickers") {
        started.resolve();
        await release.promise;
      }
      return Response.json({ id: "999" });
    }
    return Response.json(url.pathname.endsWith("/stickers") ? [] : { name: "Cats" });
  });
  const first = writeDiscord(pack, "45");
  await Promise.race([started.promise, first]);
  try {
    await assert.rejects(writeDiscord(pack, " https://discord.com/channels/45/66 "), /Another sticker upload is running/);
    assert.equal(await writeDiscord(pack, "https://discord.com/channels/46"), "https://discord.com/channels/46");
    assert.deepEqual(posted, ["/api/v10/guilds/45/stickers", "/api/v10/guilds/46/stickers"]);
  } finally {
    release.resolve();
    assert.equal(await first, "https://discord.com/channels/45");
  }
});

const signalId = "ab".repeat(16);
const signalKey = Buffer.alloc(32, 0x34);
const signalLink = `https://signal.art/addstickers/#pack_id=${signalId.toUpperCase()}&pack_key=${signalKey.toString("hex")}`;
const signalKeys = Buffer.from(crypto.hkdfSync("sha256", signalKey, Buffer.alloc(32), Buffer.from("Sticker Pack"), 64));

function encryptSignal(value: Buffer) {
  const iv = Buffer.alloc(16, 0x12);
  const cipher = crypto.createCipheriv("aes-256-cbc", signalKeys.subarray(0, 32), iv);
  const body = Buffer.concat([iv, cipher.update(value), cipher.final()]);
  return Buffer.concat([body, crypto.createHmac("sha256", signalKeys.subarray(32)).update(body).digest()]);
}

function protoBytes(field: number, value: string | Buffer) {
  const bytes = Buffer.from(value);
  return Buffer.concat([Buffer.from([field * 8 + 2, bytes.length]), bytes]);
}

test("Signal authenticates and decrypts the protobuf manifest and shares cached cover data", async () => {
  const item = Buffer.concat([Buffer.from([8, 172, 2]), protoBytes(2, "😺")]);
  const manifest = Buffer.concat([
    protoBytes(1, "Cats"), protoBytes(2, "Artist"), protoBytes(4, item),
    Buffer.from([0x2d, 1, 2, 3, 4]), // Unknown fixed32 field.
  ]);
  const paths: string[] = [];
  mockFetch((url) => {
    paths.push(url.pathname);
    return new Response(new Uint8Array(encryptSignal(url.pathname.endsWith(".proto") ? manifest : png)));
  });
  const result = await readSignal(signalLink);
  assert.equal(result.title, "Cats");
  assert.equal(result.publisher, "Artist");
  assert.deepEqual(result.stickers[0], createSticker({ ...artwork, name: "sticker-300" }));
  assert.deepEqual(result.cover, png);
  assert.deepEqual(paths, [`/stickers/${signalId}/manifest.proto`, `/stickers/${signalId}/full/300`]);
});

test("Signal rejects ambiguous links, tampered MACs and invalid protobuf fields", async () => {
  mockFetch(() => { assert.fail("Invalid links must fail before any request"); });
  await assert.rejects(readSignal(signalLink + "&pack_id=" + signalId), /full fragment/);
  const payload = encryptSignal(Buffer.from([0]));
  payload[payload.length - 1] ^= 1;
  mockFetch(() => new Response(new Uint8Array(payload)));
  await assert.rejects(readSignal(signalLink), /authenticate/);
  mockFetch(() => new Response(new Uint8Array(encryptSignal(Buffer.from([0])))));
  await assert.rejects(readSignal(signalLink), /invalid sticker manifest/);
});

test("Matrix reads image packs with room name and avatar fallbacks", async (t) => {
  withEnv(t, matrixEnv);
  let downloads = 0;
  mockFetch((url, init) => {
    assert.equal(new Headers(init.headers).get("authorization"), "Bearer fixture");
    if (url.pathname.endsWith("/m.room.image_pack/cats")) {
      return Response.json({ images: { cat: { url: "mxc://media.example:8448/a", body: "Happy" } } });
    }
    if (url.pathname.endsWith("/m.room.name")) return Response.json({ name: "Cats" });
    if (url.pathname.endsWith("/m.room.avatar")) return Response.json({ url: "mxc://media.example:8448/a" });
    assert.equal(url.pathname, "/_matrix/client/v1/media/download/media.example%3A8448/a");
    downloads += 1;
    return image();
  });
  const result = await readMatrix("matrix:%21room%3Amatrix.example#cats");
  assert.equal(result.title, "Cats");
  assert.equal(result.source, "matrix:!room:matrix.example#cats");
  assert.equal(result.stickers[0].description, "Happy");
  assert.deepEqual(result.cover, png);
  assert.equal(downloads, 1);
});

test("Matrix restores the published order after the homeserver sorts image keys", async (t) => {
  withEnv(t, matrixEnv);
  const images = {
    cat: { url: "mxc://matrix.example/cat" },
    dog: { url: "mxc://matrix.example/dog" },
  };
  let order: unknown = ["dog", "cat"];
  mockFetch((url) => url.pathname.includes("/m.room.image_pack/")
    ? Response.json({ images, pack: { display_name: "Pets" }, "dev.stickerfiesta.stickers.image_order": order })
    : url.pathname.endsWith("/m.room.avatar") ? Response.json({}) : image());

  const names = async () => (await readMatrix("!room:matrix.example#pets")).stickers.map(({ name }) => name);
  assert.deepEqual(await names(), ["dog", "cat"]);
  for (const invalid of [undefined, ["dog", "dog"], ["dog", "unknown"], ["dog"], ["dog", 1]]) {
    order = invalid;
    assert.deepEqual(await names(), ["cat", "dog"]);
  }
});

test("Matrix deduplicates uploads across images and the pack avatar", async (t) => {
  withEnv(t, matrixEnv);
  let uploads = 0;
  mockFetch((url, init) => {
    if (url.pathname.endsWith("/media/config")) return Response.json({ "m.upload.size": png.length });
    if (url.pathname.endsWith("/upload")) {
      uploads += 1;
      assert.equal(url.searchParams.get("filename"), "Happy-cat.png");
      return Response.json({ content_uri: "mxc://matrix.example/cat" });
    }
    assert.equal(init.method, "PUT");
    assert.ok(url.pathname.endsWith("/m.room.image_pack/"));
    const content = JSON.parse(init.body as string);
    assert.deepEqual(content.pack, { display_name: "Cats", usage: ["sticker"], avatar_url: "mxc://matrix.example/cat" });
    assert.deepEqual(Object.keys(content.images), ["Happy-cat", "Happy-cat-2"]);
    assert.deepEqual(content["dev.stickerfiesta.stickers.image_order"], ["Happy-cat", "Happy-cat-2"]);
    assert.deepEqual(content.images["Happy-cat"],
      { url: "mxc://matrix.example/cat", info: { mimetype: "image/png", size: png.length, w: 8, h: 8, is_animated: false },
        body: "Happy cat" });
    return Response.json({ event_id: "$created" });
  });
  assert.equal(await writeMatrix(createPack({ ...pack, stickers: [artwork, artwork] }), "!room:matrix.example"), "$created");
  assert.equal(uploads, 1);
});

test("Telegram reconciles memberships, order, retained emoji lists and title", async (t) => {
  withEnv(t, telegramEnv);
  const artworkA = tgs("A", 30);
  const artworkB = tgs("B", 60);
  const artworkC = tgs("C", 90);
  const desired = createPack({ title: "New title", stickers: [artworkC, artworkA, artworkB] });
  const item = (id: string) => ({ file_unique_id: id, file_id: `file-${id}` });
  const entries = [item("A"), item("B"), item("old")];
  let title = "Old title";
  const staged = ["C", "A", "B"];
  const mutations: string[] = [];
  mockFetch((url, init) => {
    const action = url.pathname.split("/").at(-1)!;
    switch (action) {
      case "getMe": return telegram({ username: "TestBot" });
      case "getStickerSet": return telegram({ title, sticker_type: "regular", stickers: entries });
      case "uploadStickerFile": {
        const id = staged.shift()!;
        return telegram({ file_id: `staged-${id}`, file_unique_id: id });
      }
      case "getFile": return telegram({ file_path: "stickers/old.tgs" });
      case "old.tgs": return image();
    }
    mutations.push(action);
    const body = JSON.parse(init.body as string);
    const index = entries.findIndex((entry) => entry.file_id === body.sticker);
    switch (action) {
      case "addStickerToSet": entries.push(item(body.sticker.sticker.replace("staged-", ""))); break;
      case "deleteStickerFromSet": assert.ok(index >= 0); entries.splice(index, 1); break;
      case "setStickerPositionInSet":
        assert.ok(index >= 0);
        entries.splice(body.position, 0, entries.splice(index, 1)[0]);
        break;
      case "setStickerEmojiList": assert.deepEqual(body.emoji_list, ["😺", "🐈"]); break;
      case "setStickerSetTitle": title = body.title; break;
      default: assert.fail(action);
    }
    return telegram(true);
  });
  assert.equal(await updateTelegram(desired, "7/Cats_by_TestBot"), "https://t.me/addstickers/Cats_by_TestBot");
  assert.deepEqual(entries.map((entry) => entry.file_unique_id), ["C", "A", "B"]);
  assert.deepEqual(mutations, ["addStickerToSet", "deleteStickerFromSet", "setStickerPositionInSet",
    "setStickerEmojiList", "setStickerEmojiList", "setStickerSetTitle"]);
});

test("Matrix rejects malformed MXC URLs without fetching media", async (t) => {
  withEnv(t, matrixEnv);
  for (const url of ["mxc://example.org:0/a", "mxc://[abc]/a", "https://matrix.example/cat"]) {
    let requests = 0;
    mockFetch(() => {
      requests += 1;
      return Response.json({ images: { cat: { url } } });
    });
    await assert.rejects(readMatrix("!room:matrix.example"), /valid mxc:\/\//);
    assert.equal(requests, 1);
  }
});

test("Matrix rejects oversized state content before uploading", async (t) => {
  withEnv(t, matrixEnv);
  mockFetch(() => { assert.fail("Event size must be checked before contacting Matrix"); });
  const sticker = createSticker({ ...artwork, description: "🐈".repeat(512) });
  await assert.rejects(writeMatrix(createPack({ title: "Cats", stickers: Array(32).fill(sticker) }),
    "!room:matrix.example"), /too large for a Matrix room state event/);
});

test("Telegram uses replacement when the existing set is full", async (t) => {
  withEnv(t, telegramEnv);
  const desired = createPack({ title: "Cats", stickers: [tgs("New", 60)] });
  const entries = Array.from({ length: 120 }, (_, index) => ({ file_id: `old-${index}`, file_unique_id: `id-${index}` }));
  let replacement = 0;
  mockFetch((url, init) => {
    const action = url.pathname.split("/").at(-1);
    if (action === "getMe") return telegram({ username: "TestBot" });
    if (action === "getStickerSet") return telegram({ title: "Cats", sticker_type: "regular", stickers: entries });
    if (action === "getFile") return telegram({ file_path: "stickers/old.tgs" });
    if (action === "old.tgs") return image();
    if (action === "uploadStickerFile") return telegram({ file_id: "staged-new", file_unique_id: "new" });
    const body = JSON.parse(init.body as string);
    if (action === "replaceStickerInSet") {
      assert.equal(body.old_sticker, "old-0");
      assert.equal(body.sticker.sticker, "staged-new");
      entries[0] = { file_id: "new-file", file_unique_id: "new" };
      replacement += 1;
    } else {
      assert.equal(action, "deleteStickerFromSet");
      const index = entries.findIndex((entry) => entry.file_id === body.sticker);
      assert.ok(index > 0);
      entries.splice(index, 1);
    }
    return telegram(true);
  });
  await updateTelegram(desired, "7/Cats_by_TestBot");
  assert.equal(replacement, 1);
  assert.deepEqual(entries.map((entry) => entry.file_unique_id), ["new"]);
});

test("Discord rejects oversized, long or incorrectly sized Lottie assets before contacting the guild", async (t) => {
  withEnv(t, discordEnv);
  mockFetch(() => { assert.fail("Invalid artwork must fail before contacting Discord"); });
  for (const [data, error] of [
    [lottie(319), /320×320/],
    [lottie(320, 151), /5 seconds/],
    [Buffer.alloc(512 * 1024 + 1), /512 KiB/],
  ] as const) {
    const sticker = createSticker({ name: "Animated", data, format: "lottie" });
    await assert.rejects(writeDiscord(createPack({ title: "Cats", stickers: [sticker] }), "42"), error);
  }
});

test("Matrix checks the event size again after replacing upload placeholders", async (t) => {
  withEnv(t, matrixEnv);
  let uploads = 0;
  mockFetch((url) => {
    if (url.pathname.endsWith("/media/config")) return Response.json({});
    if (url.pathname.endsWith("/upload")) {
      uploads += 1;
      return Response.json({ content_uri: "mxc://matrix.example/" + "x".repeat(1024) });
    }
    assert.fail("The oversized event must never be written");
  });
  const sticker = createSticker({ ...artwork, description: "🐈".repeat(470) });
  await assert.rejects(writeMatrix(createPack({ title: "Cats", stickers: Array(30).fill(sticker) }),
    "!room:matrix.example"), /too large for a Matrix room state event/);
  assert.equal(uploads, 1);
});

test("Telegram retains matching downloaded artwork when staging assigns a different identity", async (t) => {
  withEnv(t, telegramEnv);
  const retained = tgs("Retained", 45);
  const desired = createPack({ title: "Cats", stickers: [retained] });
  const edits: string[] = [];
  mockFetch((url, init) => {
    const action = url.pathname.split("/").at(-1)!;
    switch (action) {
      case "getMe": return telegram({ username: "TestBot" });
      case "getStickerSet":
        return telegram({ title: "Cats", sticker_type: "regular",
          stickers: [{ file_id: "original-file", file_unique_id: "original-id" }] });
      case "uploadStickerFile": return telegram({ file_id: "staged-file", file_unique_id: "staged-id" });
      case "getFile": return telegram({ file_path: "stickers/original.tgs" });
      case "original.tgs": return new Response(new Uint8Array(retained.data));
    }
    edits.push(action);
    assert.equal(action, "setStickerEmojiList");
    assert.deepEqual(JSON.parse(init.body as string), { sticker: "original-file", emoji_list: ["😺", "🐈"] });
    return telegram(true);
  });
  await updateTelegram(desired, "7/Cats_by_TestBot");
  assert.deepEqual(edits, ["setStickerEmojiList"]);
});

test("Signal rejects a manifest string with invalid UTF-8", async () => {
  const manifest = protoBytes(1, Buffer.from([0xc0, 0xaf]));
  mockFetch(() => new Response(new Uint8Array(encryptSignal(manifest))));
  await assert.rejects(readSignal(signalLink), /invalid text/);
});
