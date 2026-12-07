import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { mkdtemp, open, readdir, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { basename, dirname, join } from "node:path";
import { test } from "node:test";
import { gunzipSync } from "node:zlib";
import { unzipSync, zipSync } from "fflate";
import sharp from "sharp";
import { createZip, readArchive, readLineArchive, streamZipFiles, writePortableZip } from "../src/archives.ts";
import { encodeFrames, imageInfo, packCover, parseTelegramName, promoteStillWebp, renderFrames, splitPack, telegramVideo, whatsappWebp } from "../src/media.ts";
import { createPack, createSticker } from "../src/model.ts";
import type { StickerFormat } from "../src/model.ts";
import { preparedArtwork, writeAssets, writeImessage, writeLine, writeLineAnimated, writeMobile, writeSignal, writeWhatsapp, writeWhatsappDownloads } from "../src/receivers.ts";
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
    const preview = await renderFrames(sticker, { firstFrameOnly: true });
    assert.equal(preview.frames.length, 1, format);
    assert.ok(preview.frames[0].rgba.equals(frames[0].rgba), format);
    assert.deepEqual(preview.durations, [durations[0]], format);
    const webp = await whatsappWebp(sticker);
    assert.equal(webp.animated, animated);
    const info = await imageInfo(webp.data);
    assert.equal(info.animated, animated);
    assert.equal(info.width, 512);
    assert.equal(info.height, 512);
    assert.ok(webp.data.length <= (animated ? 500_000 : 100_000));
  }
});

test("WhatsApp WAS conversion preserves animation duration and transparency within the size limit", async () => {
  const drawing = await fixture("moving-circle.tgs", "tgs");
  const was = createSticker({
    name: "Moving circle", format: "was",
    data: zipSync({ "animation/animation.json": gunzipSync(drawing.data) }),
  });
  const { frames, durations } = await renderFrames(was);
  const preview = await renderFrames(was, { firstFrameOnly: true });
  assert.equal(preview.frames.length, 1);
  assert.deepEqual(preview.frames[0].rgba, frames[0].rgba);
  const media = await whatsappWebp(was);
  assert.equal(media.animated, true);
  assert.ok(media.data.length <= 500_000);
  const output = sharp(media.data, { animated: true });
  const { width, pageHeight, hasAlpha, delay } = await output.metadata();
  assert.equal(width, 512);
  assert.equal(pageHeight, 512);
  assert.equal(hasAlpha, true);
  assert.equal(delay?.reduce((sum, duration) => sum + duration, 0), durations.reduce((sum, duration) => sum + duration, 0));
});

test("encodes padded APNG, GIF, and WebP with loop and timing metadata", async () => {
  const { frames } = await renderFrames(await staticSticker());
  const blue = { ...frames[0], rgba: Buffer.from(frames[0].rgba.map((value, index) => index % 4 === 2 ? 255 : value)) };
  for (const [kind, format] of [["PNG", "apng"], ["GIF", "gif"], ["WEBP", "webp"]] as const) {
    const data = await encodeFrames([frames[0], blue], [50, 120], kind, [32, 32], { loop: 2 });
    assert.deepEqual(await imageInfo(data), { format, width: 32, height: 32, animated: true, pages: 2 });
    const sticker = createSticker({ name: format, format, data });
    const rendered = await renderFrames(sticker);
    assert.deepEqual(rendered.durations, [50, 120]);
    const preview = await renderFrames(sticker, { firstFrameOnly: true });
    assert.equal(preview.frames.length, 1, format);
    assert.ok(preview.frames[0].rgba.equals(rendered.frames[0].rgba), format);
    assert.deepEqual(preview.durations, [50], format);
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

test("keeps compatible static WebP bytes and re-encodes files carrying metadata", async () => {
  const file = new URL("../assets/release-demo/Fiesta-Tickets.stickerfiesta", import.meta.url);
  const fixture = JSON.parse(await readFile(file, "utf8")) as { stickers: { data: string }[] };
  const original = Buffer.from(fixture.stickers[0].data, "base64");
  const plain = createSticker({ name: "Original sticker", format: "webp", data: original });
  const output = await whatsappWebp(plain);
  assert.equal(output.animated, false);
  assert.ok(output.data.equals(original));

  const tagged = await sharp(original)
    .withXmp('<x:xmpmeta xmlns:x="adobe:ns:meta/"><data>Author metadata</data></x:xmpmeta>')
    .webp().toBuffer();
  assert.ok((await sharp(tagged).metadata()).xmp);
  const cleaned = await whatsappWebp(createSticker({ ...plain, data: tagged }));
  assert.equal(cleaned.animated, false);
  assert.equal((await sharp(cleaned.data).metadata()).xmp, undefined);
  assert.ok(cleaned.data.length <= 100_000);
});

test("WhatsApp cover skips a fully transparent opening frame", async () => {
  const { frames: [visible] } = await renderFrames(await staticSticker());
  const empty = { ...visible, rgba: Buffer.alloc(visible.rgba.length) };
  const sticker = await encodeFrames([empty, visible], [100, 100], "WEBP", [40, 20]);
  const { frames } = await renderFrames(createSticker({ name: "Delayed artwork", format: "webp", data: sticker }));
  assert.equal(frames.length, 2);
  assert.ok(frames[0].rgba.every((channel, index) => index % 4 !== 3 || channel === 0));
  const cover = await packCover(sticker);
  const pixels = await sharp(cover).ensureAlpha().raw().toBuffer();
  assert.ok(pixels.some((channel, index) => index % 4 === 3 && channel > 0));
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

test("restores a combined WhatsApp ZIP in part order and rejects incomplete or mixed collections", async (t) => {
  const dir = await directory(t);
  const demo = await readArchive("assets/release-demo/Fiesta-Tickets.stickerfiesta");
  const original = createPack({
    ...demo, stickers: demo.stickers.map((sticker, index) => ({
      ...sticker, emojis: [["🎟️"], ["🎂", "🥳"], []][index % 3],
    })),
  });
  await writeWhatsapp(original, dir);
  const first = await readFile(join(dir, "pack-01.wastickers"));
  const second = await readFile(join(dir, "pack-02.wastickers"));
  const bundle = join(dir, "combined.zip");
  const restore = async (entries: Record<string, Uint8Array>, options = {}) => {
    await writeFile(bundle, zipSync(entries));
    return readArchive(bundle, options);
  };
  const restored = await restore({ "folder/first-filename.wastickers": second, "second-filename.wastickers": first },
    { chatExport: true });
  assert.equal(restored.title, original.title);
  assert.equal(restored.publisher, original.publisher);
  assert.equal(restored.stickers.length, 31);
  assert.deepEqual(restored.stickers.map(({ data }) => data), original.stickers.map(({ data }) => data));
  assert.deepEqual(restored.stickers.map(({ emojis }) => emojis), original.stickers.map(({ emojis }) => emojis));
  assert.equal(new Set(restored.stickers.map(({ name }) => name)).size, 31);

  const renamed = join(dir, "combined.wastickers");
  await writeFile(renamed, await readFile(bundle));
  assert.deepEqual(await readArchive(renamed), restored);

  const legacy = await restore({ "a.wastickers": zipSync(unzipSync(first)), "b.wastickers": zipSync(unzipSync(second)) });
  assert.equal(legacy.stickers.length, 31);
  assert.ok(legacy.stickers.every(({ emojis }) => !emojis.length));
  const malformed = createZip(unzipSync(second), 'Sticker Fiesta emojis v1\n{"001.webp":92}');
  const recovered = await restore({ "a.wastickers": first, "b.wastickers": malformed });
  assert.deepEqual(recovered.stickers.slice(0, 28).map(({ emojis }) => emojis), original.stickers.slice(0, 28).map(({ emojis }) => emojis));
  assert.ok(recovered.stickers.slice(28).every(({ emojis }) => !emojis.length));

  await assert.rejects(restore({ "only-part.wastickers": first }), /complete set of numbered WhatsApp parts/i);
  await assert.rejects(restore({ "a.wastickers": first, "b.wastickers": first }), /complete set of numbered WhatsApp parts/i);
  const unrelated = unzipSync(second);
  unrelated["author.txt"] = Buffer.from("Different author");
  await assert.rejects(restore({ "a.wastickers": first, "b.wastickers": zipSync(unrelated) }), /same WhatsApp collection/i);
});

test("restores a long WhatsApp collection title when later part numbers shortened it", async (t) => {
  const dir = await directory(t);
  const artwork = await staticSticker();
  await writeWhatsapp(createPack({ title: "x".repeat(150), stickers: Array(271).fill(artwork) }), dir);
  const entries = Object.fromEntries(await Promise.all(
    (await readdir(dir)).map(async name => [name, await readFile(join(dir, name))] as const),
  ));
  assert.equal(Object.keys(entries).length, 10);
  const bundle = join(dir, "combined.zip");
  await writeFile(bundle, zipSync(entries));
  const restored = await readArchive(bundle);
  assert.equal(restored.title, "x".repeat(121));
  assert.equal(restored.stickers.length, 271);
});

test("prepares artwork once for the mobile and Sticker Maker WhatsApp downloads", async (t) => {
  const dir = await directory(t);
  const standalone = await directory(t);
  let artworkReads = 0;
  const observed = new Proxy(await fixture("moving-circle.tgs", "tgs"), {
    get(target, key, receiver) {
      if (key === "data") artworkReads++;
      return Reflect.get(target, key, receiver);
    },
  });
  const pack = createPack({ title: "Mixed stickers", stickers: [observed, await staticSticker()] });
  const identity = digest(pack, "mobile");
  artworkReads = 0;
  await writeMobile(pack, standalone, { identity });
  const singleExportReads = artworkReads;
  assert.ok(singleExportReads > 0);
  artworkReads = 0;
  await writeWhatsappDownloads(pack, dir, identity);
  assert.equal(artworkReads, singleExportReads);

  const mobile = await readArchive(join(dir, "pack.stickerfiesta"));
  const whatsapp = await readArchive(join(dir, "pack-01.wastickers"));
  assert.equal(mobile.source, `mobile:${identity}`);
  assert.ok(mobile.cover?.equals(whatsapp.cover!));
  assert.deepEqual(whatsapp.stickers.map(({ data }) => data), [
    mobile.stickers[0].data, mobile.stickers[1].data, mobile.stickers[1].data,
  ]);
  assert.deepEqual(await readFile(join(dir, "pack.stickerfiesta")),
    await readFile(join(standalone, "pack.stickerfiesta")));
});

test("validates mobile cover and sticker formats, sizes, animation flags and byte limits", async (t) => {
  const path = join(await directory(t), "pack.stickerfiesta");
  const create = (width: number, height: number) => sharp({ create: { width, height, channels: 4, background: "red" } });
  const cover = await create(96, 96).png().toBuffer();
  const still = await create(512, 512).webp().toBuffer();
  const moving = await promoteStillWebp(still);
  function withFrameDuration(duration: number) {
    const data = Buffer.from(moving);
    data.writeUIntLE(duration, data.indexOf("ANMF") + 20, 3);
    return data;
  }
  function withMetadata(image: Buffer, size: number) {
    const data = Buffer.concat([image], size);
    data.writeUInt32LE(size - 8, 4);
    data.write("XMP ", image.length, "ascii");
    data.writeUInt32LE(size - image.length - 8, image.length + 4);
    return data;
  }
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
  await assert.rejects(read({ image: Buffer.concat([still, Buffer.alloc(20)]) }), /invalid WebP container/i);
  await assert.rejects(read({ image: Buffer.concat([moving, Buffer.alloc(20)]), animated: true }), /invalid WebP container/i);
  await assert.rejects(read({ image: withFrameDuration(7), animated: true }), /invalid WebP animation timing/i);
  assert.deepEqual((await read({ image: withFrameDuration(8), animated: true })).stickers[0].data, withFrameDuration(8));
  await assert.rejects(read({ image: withFrameDuration(9901), animated: true }), /invalid WebP animation timing/i);
  assert.deepEqual((await read({ image: withFrameDuration(9900), animated: true })).stickers[0].data, withFrameDuration(9900));
  assert.equal((await read({ image: withMetadata(still, 100_000) })).stickers[0].data.length, 100_000);
  await assert.rejects(read({ image: Buffer.concat([still], 100_001) }), /too large/i);
  assert.equal((await read({ image: withMetadata(moving, 500_000), animated: true })).stickers[0].data.length, 500_000);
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

test("imports an Xcode sticker pack in manifest order without importing app icons or separate animation frames", async (t) => {
  const dir = await directory(t);
  const green = (await staticSticker()).data;
  const red = await sharp({ create: { width: 40, height: 20, channels: 4, background: "red" } }).png().toBuffer();
  const json = (value: unknown) => Buffer.from(JSON.stringify(value));
  const root = "Stickers.xcstickers/Fiesta.stickerpack";
  const files = {
    "Stickers.xcstickers/iMessage App Icon.stickersiconset/icon.png": red,
    [`${root}/Contents.json`]: json({ stickers: [{ filename: "Zebra.sticker" }, { filename: "Bounce.stickersequence" }] }),
    [`${root}/Zebra.sticker/Contents.json`]: json({ properties: { filename: "art.png", "accessibility-label": "Green zebra" } }),
    [`${root}/Zebra.sticker/art.png`]: green,
    [`${root}/Bounce.stickersequence/Contents.json`]: json({
      properties: { "duration-type": "fixed", duration: 0.4, repetitions: 1, "accessibility-label": "Red to green" },
      frames: [{ filename: "z.png" }, { filename: "a.png" }],
    }),
    [`${root}/Bounce.stickersequence/z.png`]: red,
    [`${root}/Bounce.stickersequence/a.png`]: green,
  };
  const path = join(dir, "catalog.zip");
  await writeFile(path, zipSync(files));
  const pack = await readArchive(path);
  assert.equal(pack.title, "Fiesta");
  assert.deepEqual(pack.stickers.map(({ name, description, format }) => [name, description, format]), [
    ["Zebra", "Green zebra", "png"], ["Bounce", "Red to green", "apng"],
  ]);
  const { frames, durations } = await renderFrames(pack.stickers[1]);
  assert.deepEqual(durations, [200, 200]);
  assert.deepEqual([...frames[0].rgba.subarray(0, 4)], [255, 0, 0, 255]);
  assert.deepEqual([...frames[1].rgba.subarray(0, 4)], [0, 153, 0, 255]);

  await writeFile(path, zipSync({ ...files, "Other.stickerpack/Contents.json": json({ stickers: [] }) }));
  await assert.rejects(readArchive(path), /more than one Xcode sticker pack/);
  assert.equal((await readArchive(path + "#Fiesta")).stickers.length, 2);

  await writeFile(path, zipSync({
    ...files, [`${root}/Zebra.sticker/Contents.json`]: json({ properties: { filename: "../art.png" } }),
  }));
  await assert.rejects(readArchive(path), /unsafe filename/);
});

test("chooses one creator pack in an archive with more than 500 artwork files", async (t) => {
  const dir = await directory(t);
  const path = join(dir, "creator.zip");
  const { data } = await staticSticker();
  const files: Record<string, Uint8Array> = { "small/sticker.png": data };
  const large = ["first", "second"].map((identifier) => {
    const stickers = Array.from({ length: 260 }, (_, index) => {
      const image_file = "art-" + index + ".png";
      files[identifier + "/" + image_file] = data;
      return { image_file };
    });
    return { identifier, name: identifier, stickers };
  });
  files["contents.json"] = Buffer.from(JSON.stringify({ sticker_packs: [
    { identifier: "small", name: "Small pack", stickers: [{ image_file: "sticker.png" }] },
    ...large,
  ] }));
  await writeFile(path, zipSync(files));
  await assert.rejects(readArchive(path), /Select one creator pack/);
  const pack = await readArchive(path, { selection: "small" });
  assert.equal(pack.stickers.length, 1);
  assert.deepEqual(pack.stickers[0].data, data);

  files["sticker.png"] = data;
  await writeFile(path, zipSync(files));
  await assert.rejects(readArchive(path, { selection: "small" }), /More than one ZIP entry matches/);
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

test("downloads and rebuilt WhatsApp archives match across different server times", async (t) => {
  const firstDir = await directory(t);
  const secondDir = await directory(t);
  const pack = createPack({ title: "Fiesta", stickers: [await staticSticker()] });
  const name = "Fiesta-part-01.wastickers";
  const filename = "pack-01.wastickers";
  async function bytes(stream: AsyncIterable<Uint8Array>) {
    const chunks: Uint8Array[] = [];
    for await (const chunk of stream) chunks.push(chunk);
    return Buffer.concat(chunks);
  }

  t.mock.timers.enable({ apis: ["Date"], now: new Date("2026-03-01T10:00:00Z") });
  await writeWhatsapp(pack, firstDir);
  const firstPath = join(firstDir, filename);
  const original = await readFile(firstPath);
  const archive = await bytes(streamZipFiles(new Map([[name, firstPath]])));
  assert.deepEqual(Buffer.from(unzipSync(archive)[name]), original);

  t.mock.timers.tick(86_400_000);
  const handle = await open(firstPath);
  try {
    const repeat = await bytes(streamZipFiles(new Map([[name, handle]])));
    assert.ok(archive.equals(repeat), "A second download should have identical ZIP bytes");
  } finally {
    await handle.close();
  }
  await writeWhatsapp(pack, secondDir);
  assert.ok(original.equals(await readFile(join(secondDir, filename))),
    "Rebuilding a WhatsApp part should produce identical archive bytes");
});

test("publishes one complete repair when concurrent transfers find a damaged revision", { timeout: 5000 }, async (t) => {
  const dir = await directory(t);
  const pack = createPack({ title: "Revisions", stickers: [await staticSticker()] });
  const first = await deliver(pack, "portable", dir, writePortableZip);
  assert.equal(first.changed, true);
  assert.equal(first.revision, digest(pack, "portable"));
  assert.deepEqual(await deliver(pack, "portable", dir, writePortableZip), { ...first, changed: false });
  await writeFile(join(first.directory, "pack.zip"), "damaged");
  const ready = Promise.withResolvers<void>();
  let arrivals = 0;
  const writeRepair = async (value: typeof pack, stage: string) => {
    arrivals += 1;
    if (arrivals === 2) ready.resolve();
    await ready.promise;
    await writePortableZip(value, stage);
  };
  const [left, right] = await Promise.all([
    deliver(pack, "portable", dir, writeRepair),
    deliver(pack, "portable", dir, writeRepair),
  ]);
  assert.equal(left.directory, right.directory);
  assert.notEqual(left.changed, right.changed);
  assert.notEqual(left.directory, first.directory);
  assert.deepEqual(await readArchive(join(left.directory, "pack.zip")), pack);
  assert.equal(await readFile(join(first.directory, "pack.zip"), "utf8"), "damaged");
  assert.equal((await readdir(dir)).length, 2);
});

test("cleans up a staged export if any downloadable file is empty", async (t) => {
  const dir = await directory(t);
  const pack = createPack({ title: "Incomplete pack", stickers: [await staticSticker()] });
  await assert.rejects(deliver(pack, "whatsapp", dir, async (_pack, stage) => {
    await writeFile(join(stage, "pack-01.wastickers"), "data");
    await writeFile(join(stage, "pack-02.wastickers"), "");
  }), /empty file/i);
  assert.deepEqual(await readdir(dir), []);
});

test("reclaims a crashed conversion's staging files and keeps the last completed download", async (t) => {
  const dir = await directory(t);
  const pack = createPack({ title: "Complete pack", stickers: [await staticSticker()] });
  const complete = await deliver(pack, "portable", dir, writePortableZip);
  const download = join(complete.directory, "pack.zip");
  const original = await readFile(download);
  const legacy = await mkdtemp(join(dir, ".transfer-"));
  await writeFile(join(legacy, "existing.txt"), "older staging format");
  const source = `
    import { writeFile } from "node:fs/promises";
    import { join } from "node:path";
    const { readArchive } = await import(${JSON.stringify(new URL("../src/archives.ts", import.meta.url).href)});
    const { deliver } = await import(${JSON.stringify(new URL("../src/transfer.ts", import.meta.url).href)});
    const pack = await readArchive(process.argv[2]);
    await deliver({ ...pack, title: "Unfinished revision" }, "portable", process.argv[1], async (_, stage) => {
      await writeFile(join(stage, "partial.webp"), "partial");
      process.stdout.write(stage + "\\n");
      await new Promise(resolve => setTimeout(resolve, 60000));
    });
  `;
  const worker = spawn(process.execPath, ["--input-type=module", "-e", source, dir, download],
    { stdio: ["ignore", "pipe", "ignore"] });
  const exited = once(worker, "exit");
  let stage: string;
  try {
    const [data] = await Promise.race([
      once(worker.stdout, "data"),
      exited.then(() => { throw new Error("The test worker stopped before staging its export."); }),
    ]);
    stage = String(data).trim();
    assert.deepEqual(await deliver(pack, "portable", dir, writePortableZip), { ...complete, changed: false });
    assert.equal(await readFile(join(stage, "partial.webp"), "utf8"), "partial");
  } finally {
    worker.kill("SIGKILL");
    await exited;
  }
  assert.deepEqual(await deliver(pack, "portable", dir, writePortableZip), { ...complete, changed: false });
  assert.deepEqual((await readdir(dir)).sort(), [basename(complete.directory), basename(legacy)].sort());
  assert.equal(await readFile(join(legacy, "existing.txt"), "utf8"), "older staging format");
  assert.equal(dirname(dirname(stage)), dir);
  assert.deepEqual(await readFile(download), original);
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
