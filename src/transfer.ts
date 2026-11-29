import { createHash, randomUUID } from "node:crypto";
import { createReadStream } from "node:fs";
import { lstat, mkdir, mkdtemp, readdir, readFile, rename, rm, writeFile } from "node:fs/promises";
import { basename, join } from "node:path";
import { TransferError } from "./model.ts";
import type { Pack } from "./model.ts";

export interface Delivery { readonly directory: string; readonly changed: boolean; }

// Python's default JSON formatting separates every array element with comma-space.
type DigestValue = string | number | readonly DigestValue[];

function digestJson(value: DigestValue): string {
  return Array.isArray(value)
    ? `[${value.map((item) => digestJson(item)).join(", ")}]`
    : JSON.stringify(value);
}

export function digest(pack: Pack, receiver: string, variant = ""): string {
  const hash = createHash("sha256");
  function add(value: Buffer | string) {
    const data = typeof value === "string" ? Buffer.from(value) : value;
    const length = Buffer.alloc(8);
    length.writeBigUInt64BE(BigInt(data.length));
    hash.update(length).update(data);
  }
  add(digestJson([1, receiver, variant, pack.title, pack.publisher, pack.source]));
  add(pack.cover ?? Buffer.alloc(0));
  for (const sticker of pack.stickers) {
    add(digestJson([sticker.name, sticker.format, sticker.emojis, sticker.description]));
    add(sticker.data);
  }
  return hash.digest("hex");
}

async function checksum(path: string): Promise<string> {
  const hash = createHash("sha256");
  for await (const data of createReadStream(path, { highWaterMark: 256 * 1024 })) hash.update(data);
  return hash.digest("hex");
}

export async function verifyDelivery(root: string, { revision, expectedFiles }: {
  revision?: string; expectedFiles?: readonly { name: string; size: number }[];
}): Promise<boolean> {
  try {
    if (!(await lstat(root)).isDirectory()) return false;
    const path = join(root, "transfer.json");
    if (!(await lstat(path)).isFile()) return false;
    const manifest = JSON.parse(await readFile(path, "utf8"));
    if ((revision !== undefined && manifest.digest !== revision) || !manifest.files || Array.isArray(manifest.files) ||
        typeof manifest.files !== "object") return false;
    const files = Object.entries(manifest.files) as [string, { size: number; sha256: string }][];
    if (!files.length) return false;
    if (expectedFiles && (files.length !== expectedFiles.length || expectedFiles.some(({ name, size }) =>
      !Object.hasOwn(manifest.files, name) || manifest.files[name]?.size !== size))) return false;
    for (const [name, metadata] of files) {
      if (name !== basename(name) || !name || name === "transfer.json" || name === ".." || name === ".") return false;
      const file = join(root, name);
      const info = await lstat(file);
      if (!info.isFile() || !info.size || info.size !== metadata.size || await checksum(file) !== metadata.sha256) return false;
    }
    return true;
  } catch {
    return false;
  }
}

export async function deliver(
  pack: Pack, receiver: string, output: string, write: (pack: Pack, dir: string) => Promise<void>,
  options: { variant?: string } = {},
): Promise<Delivery> {
  if (!/^[a-z0-9][a-z0-9_-]*$/i.test(receiver)) throw new TransferError("Invalid receiver name.");
  const revision = digest(pack, receiver, options.variant);
  await mkdir(output, { recursive: true });
  const prefix = `${receiver}-${revision.slice(0, 32)}`;
  for (const name of (await readdir(output)).sort()) {
    if (name !== prefix && !name.startsWith(prefix + "-")) continue;
    const candidate = join(output, name);
    if (await verifyDelivery(candidate, { revision })) return { directory: candidate, changed: false };
  }
  const temp = await mkdtemp(join(output, ".transfer-"));
  try {
    const stage = join(temp, "result");
    await mkdir(stage);
    await write(pack, stage);
    const files: Record<string, { size: number; sha256: string }> = Object.create(null);
    for (const entry of await readdir(stage, { withFileTypes: true })) {
      if (!entry.isFile() || entry.name === "transfer.json") continue;
      const path = join(stage, entry.name);
      files[entry.name] = { size: (await lstat(path)).size, sha256: await checksum(path) };
    }
    if (!Object.keys(files).length) throw new TransferError("The receiver did not produce any files.");
    const manifest = { digest: revision, receiver, title: pack.title, sticker_count: pack.stickers.length, files };
    await writeFile(join(stage, "transfer.json"), JSON.stringify(manifest, null, 2) + "\n", { flag: "wx" });

    let target = join(output, prefix);
    try {
      await rename(stage, target);
    } catch (error) {
      if (!(await lstat(target).catch(() => null))) throw error;
      if (await verifyDelivery(target, { revision })) return { directory: target, changed: false };
      target = join(output, `${prefix}-${randomUUID().slice(0, 8)}`);
      await rename(stage, target);
    }
    return { directory: target, changed: true };
  } finally {
    await rm(temp, { recursive: true, force: true });
  }
}
