import assert from "node:assert/strict";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { gunzipSync } from "node:zlib";
import { unzipSync, zipSync } from "fflate";
import sharp from "sharp";
import { readArchive, readLineArchive, writePortableZip } from "../src/archives.ts";
import { encodeFrames, imageInfo, parseTelegramName, promoteStillWebp, renderFrames, splitPack, telegramVideo, whatsappWebp } from "../src/media.ts";
import { createPack, createSticker } from "../src/model.ts";
import type { StickerFormat } from "../src/model.ts";
import { preparedArtwork, writeAssets, writeImessage, writeLine, writeLineAnimated, writeMobile, writeSignal, writeWhatsapp } from "../src/receivers.ts";
import { deliver, digest } from "../src/transfer.ts";

async function fixture(name: string, format: StickerFormat) {
  const data = await readFile(new URL(`../app/src/androidTest/assets/${name}`, import.meta.url));
  return createSticker({ name, format, data, emojis: ["🟢"], description: "A circle" });
}

async function staticSticker() {
  const data = await sharp({
    create: { width: 40, height: 20, channels: 4, background: "#009900ff" },
  }).png().toBuffer();
  return createSticker({ name: "Green rectangle", format: "png", data });
}

async function directory(t: { after(hook: () => Promise<void>): void }) {
  const dir = await mkdtemp(join(tmpdir(), "sticker-fiesta-test-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  return dir;
}

test("renders moving and still TGS and alpha-bearing VP9 WebM fixtures", async () => {
  for (const [filename, format, animated] of [
    ["moving-circle.tgs", "tgs", true],
    ["still-circle.tgs", "tgs", false],
    ["moving-circle.webm", "webm", true],
  ] as const) {
    const sticker = await fixture(filename, format);
    const { frames, durations } = await renderFrames(sticker);
    assert.ok(frames.length > 1);
    assert.equal(frames.length, durations.length);
    assert.equal(frames[0].rgba[3], 0);
    assert.ok(frames[0].rgba.some((channel, index) => index % 4 === 3 && channel > 0 && channel < 255));
    assert.equal(frames.some((frame) => !frame.rgba.equals(frames[0].rgba)), animated);
    const webp = await whatsappWebp(sticker);
    assert.equal(webp.animated, animated);
    const info = await imageInfo(webp.data);
    assert.equal(info.animated, animated);
    assert.equal(info.width, 512);
    assert.equal(info.height, 512);
    assert.ok(webp.data.length <= (animated ? 500_000 : 100_000));
  }
});

test("encodes padded APNG, GIF, and WebP with loop and timing metadata", async () => {
  const { frames } = await renderFrames(await staticSticker());
  const blue = { ...frames[0], rgba: Buffer.from(frames[0].rgba.map((value, index) => index % 4 === 2 ? 255 : value)) };
  for (const [kind, format] of [["PNG", "apng"], ["GIF", "gif"], ["WEBP", "webp"]] as const) {
    const data = await encodeFrames([frames[0], blue], [50, 120], kind, [32, 32], { loop: 2 });
    assert.deepEqual(await imageInfo(data), { format, width: 32, height: 32, animated: true, pages: 2 });
    const rendered = await renderFrames(createSticker({ name: format, format, data }));
    assert.deepEqual(rendered.durations, [50, 120]);
    assert.equal(rendered.frames[0].rgba[3], 0);
    assert.equal(kind === "PNG" ? data.readUInt32BE(data.indexOf("acTL") + 8) : (await sharp(data).metadata()).loop, 2);
  }
});

test("promotes still WebP without changing its decoded pixels", async () => {
  const { data } = await whatsappWebp(await staticSticker());
  const promoted = await promoteStillWebp(data);
  assert.equal((await imageInfo(promoted)).pages, 2);
  const original = await renderFrames(createSticker({ name: "still", data, format: "webp" }));
  const wrapped = await renderFrames(createSticker({ name: "wrapped", data: promoted, format: "webp" }));
  assert.deepEqual(wrapped.durations, [100, 100]);
  assert.ok(wrapped.frames.every((frame) => frame.rgba.equals(original.frames[0].rgba)));
});

test("encodes Telegram VP9 video with alpha and rejects excess duration", async () => {
  const sticker = await fixture("moving-circle.webm", "webm");
  const { frames, durations } = await renderFrames(sticker);
  const data = await telegramVideo(sticker, frames, durations);
  assert.ok(data.length <= 256 * 1024);
  const decoded = await renderFrames(createSticker({ name: "VP9", data, format: "webm" }));
  assert.equal(decoded.frames[0].rgba[3], 0);
  await assert.rejects(telegramVideo(sticker, [frames[0]], [3001]), /3-second/);
});

test("splits packs and validates Telegram set names", () => {
  const stickers = Array.from({ length: 31 }, (_, index) => index);
  const parts = splitPack(stickers);
  assert.deepEqual(parts.map((part) => part.length), [28, 3]);
  assert.deepEqual(parts.flat(), stickers);
  assert.deepEqual(splitPack([1, 2]), [[1, 2, 2]]);
  assert.deepEqual(splitPack([]), []);
  assert.equal(parseTelegramName(" t.me/addemoji/Circles_2/ "), "Circles_2");
  assert.equal(parseTelegramName("tg://addstickers?set=Circles_2"), "Circles_2");
  for (const invalid of ["CON", "1start", "https://example.com/addstickers/Circles", "https://t.me/addstickers/.."]) {
    assert.throws(() => parseTelegramName(invalid), /short name/);
  }
});

test("roundtrips portable, WhatsApp and mobile packs", async (t) => {
  const dir = await directory(t);
  const still = await staticSticker();
  const moving = await fixture("moving-circle.tgs", "tgs");
  const pack = createPack({ title: "Circles", publisher: "Artist", source: "test", stickers: [still, moving], cover: still.data });
  await writePortableZip(pack, dir);
  assert.deepEqual(await readArchive(join(dir, "pack.zip")), pack);
  await writeWhatsapp(pack, dir);
  const whatsapp = await readArchive(join(dir, "pack-01.wastickers"));
  assert.equal(whatsapp.title, pack.title);
  assert.equal(whatsapp.publisher, pack.publisher);
  assert.equal(whatsapp.stickers.length, 3);
  for (const sticker of whatsapp.stickers) assert.equal((await imageInfo(sticker.data)).animated, true);
  assert.equal((await imageInfo(whatsapp.cover!)).width, 96);
  const identity = digest(pack, "mobile");
  await writeMobile(pack, dir, { identity });
  const mobile = await readArchive(join(dir, "pack.stickerfiesta"));
  assert.equal(mobile.source, `mobile:${identity}`);
  assert.deepEqual(mobile.stickers[1].emojis, moving.emojis);
});

test("validates mobile cover and sticker formats, sizes, animation flags and byte limits", async (t) => {
  const path = join(await directory(t), "pack.stickerfiesta");
  const create = (width: number, height: number) => sharp({ create: { width, height, channels: 4, background: "red" } });
  const cover = await create(96, 96).png().toBuffer();
  const still = await create(512, 512).webp().toBuffer();
  const moving = await promoteStillWebp(still);
  async function read({ image = still, tray = cover, animated = false }: { image?: Buffer; tray?: Buffer; animated?: boolean } = {}) {
    await writeFile(path, JSON.stringify({ schema: 1, id: "a".repeat(64), title: "Mobile", animated,
      cover: tray.toString("base64"), stickers: [{ data: image.toString("base64"), emojis: ["😺"] }],
    }));
    return readArchive(path);
  }
  assert.deepEqual((await read()).cover, cover);
  assert.deepEqual((await read({ image: moving, animated: true })).stickers[0].data, moving);
  await assert.rejects(read({ tray: await create(96, 96).webp().toBuffer() }), /cover.*96.*PNG/i);
  await assert.rejects(read({ tray: await create(96, 95).png().toBuffer() }), /cover.*96.*PNG/i);
  await assert.rejects(read({ image: await create(512, 511).webp().toBuffer() }), /stickers.*512.*WebP/i);
  await assert.rejects(read({ image: await create(512, 512).png().toBuffer() }), /stickers.*512.*WebP/i);
  await assert.rejects(read({ image: moving }), /animation/i);
  await assert.rejects(read({ animated: true }), /animation/i);
  assert.deepEqual((await read({ image: Buffer.concat([still], 100_000) })).stickers[0].data.length, 100_000);
  await assert.rejects(read({ image: Buffer.concat([still], 100_001) }), /too large/i);
  assert.deepEqual((await read({ image: Buffer.concat([moving], 500_000), animated: true })).stickers[0].data.length, 500_000);
  await assert.rejects(read({ image: Buffer.concat([moving], 500_001), animated: true }), /too large/i);
});

test("writes Signal, static and animated LINE, and iMessage receivers", async (t) => {
  const dir = await directory(t);
  const still = await staticSticker();
  const moving = await fixture("moving-circle.tgs", "tgs");
  const pack = createPack({ title: "Circles", stickers: [moving] });
  await writeSignal(pack, dir);
  const signal = await readArchive(join(dir, "signal-creator.zip"));
  assert.equal(signal.stickers[0].format, "apng");
  assert.equal((await imageInfo(signal.stickers[0].data)).width, 512);
  await writeImessage(pack, dir);
  const message = unzipSync(await readFile(join(dir, "imessage-assets.zip")));
  const root = "Stickers.xcstickers/Sticker Pack.stickerpack/001.sticker";
  assert.equal((await imageInfo(Buffer.from(message[`${root}/sticker.png`]))).width, 408);
  assert.equal(JSON.parse(Buffer.from(message[`${root}/Contents.json`]).toString()).properties["accessibility-label"], "A circle");
  await assert.rejects(writeLine(pack, dir), /exactly 8/);
  await writeLine(createPack({ title: "LINE", stickers: Array(8).fill(still) }), dir);
  const line = await readLineArchive(join(dir, "line-static.zip"));
  assert.equal(line.stickers.length, 8);
  assert.equal((await imageInfo(line.cover!)).width, 240);
  const { frames, durations } = await renderFrames(moving);
  const apng = await encodeFrames(frames.slice(0, 8), durations.slice(0, 8), "PNG", [96, 96]);
  const short = createSticker({ name: "Short", format: "apng", data: apng });
  await writeLineAnimated(createPack({ title: "LINE", stickers: Array(8).fill(short) }), dir);
  const animated = await readLineArchive(join(dir, "line-animated.zip"));
  assert.equal(animated.stickers.length, 8);
  assert.equal((await imageInfo(animated.cover!)).pages, 8);
});

test("rejects ZIP path traversal before extracting any entries", async (t) => {
  const dir = await directory(t);
  const sticker = await staticSticker();
  for (const name of ["../sticker.png", "/sticker.png", "a/../sticker.png", "a//sticker.png", "C:/sticker.png", "a\\sticker.png"]) {
    const path = join(dir, "bad.zip");
    await writeFile(path, zipSync({ "valid.png": sticker.data, [name]: sticker.data }));
    await assert.rejects(readArchive(path), /filename/);
  }
});

test("publishes complete revisions and replaces a damaged revision", async (t) => {
  const dir = await directory(t);
  const pack = createPack({ title: "Revisions", stickers: [await staticSticker()] });
  const first = await deliver(pack, "portable", dir, writePortableZip);
  assert.equal(first.changed, true);
  assert.deepEqual(await deliver(pack, "portable", dir, writePortableZip), { directory: first.directory, changed: false });
  await writeFile(join(first.directory, "pack.zip"), "damaged");
  const repaired = await deliver(pack, "portable", dir, writePortableZip);
  assert.equal(repaired.changed, true);
  assert.notEqual(repaired.directory, first.directory);
  assert.deepEqual(await readArchive(join(repaired.directory, "pack.zip")), pack);
});

test("renders raw and WAS-wrapped Lottie with the same frames as TGS", async () => {
  const tgs = await fixture("moving-circle.tgs", "tgs");
  const drawing = gunzipSync(tgs.data);
  const { frames, durations } = await renderFrames(tgs);
  for (const [format, data] of [
    ["lottie", drawing],
    ["was", Buffer.from(zipSync({ "animation/animation.json": drawing }))],
  ] as const) {
    const rendered = await renderFrames(createSticker({ format, data, name: format }));
    assert.deepEqual(rendered.durations, durations);
    assert.ok(rendered.frames.every((frame, index) => frame.rgba.equals(frames[index].rgba)));
  }
  const long = Buffer.from(JSON.stringify({ ...JSON.parse(drawing.toString()), op: 601 }));
  await assert.rejects(renderFrames(createSticker({ format: "lottie", data: long, name: "Long" })), /10-second/);
});

test("rejects duplicate and oversized ZIP entries", async (t) => {
  const dir = await directory(t);
  const file = join(dir, "bad.zip");
  const { data } = await staticSticker();
  const duplicate = Buffer.from(zipSync({ "one.png": data, "two.png": data }));
  let offset = -1;
  while ((offset = duplicate.indexOf("two.png", offset + 1)) !== -1) duplicate.write("one.png", offset);
  await writeFile(file, duplicate);
  await assert.rejects(readArchive(file), /duplicate entries/);
  await writeFile(file, zipSync({ "large.png": new Uint8Array(16 * 1024 * 1024 + 1) }));
  await assert.rejects(readArchive(file), /16 MiB/);
});

test("prepares artwork with receiver-specific format, dimensions, and names", async (t) => {
  const dir = await directory(t);
  const still = await staticSticker();
  const moving = await fixture("moving-circle.tgs", "tgs");
  const pack = createPack({ title: "Artwork", stickers: [still, moving] });
  const [png, gif] = await preparedArtwork(pack, "slack");
  assert.equal(png.sticker, still);
  assert.equal(png.name, "stickers-01/001.png");
  assert.equal(gif.name, "stickers-01/002.gif");
  assert.equal(gif.format, "gif");
  assert.equal((await imageInfo(gif.data)).width, 128);
  await assert.rejects(preparedArtwork(pack, "viber"), /requires static art/);
  await writeAssets(pack, dir, "slack");
  const result = await readArchive(join(dir, "slack-artwork.zip"));
  assert.deepEqual(result.stickers.map((sticker) => sticker.format), ["png", "gif"]);
  assert.deepEqual(result.stickers[1].emojis, moving.emojis);
});
