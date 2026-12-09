import { createHash } from "node:crypto";
import { createReadStream } from "node:fs";
import { lstat, mkdir, mkdtemp, readdir, readFile, rename, rm, writeFile } from "node:fs/promises";
import { basename, join } from "node:path";
import { TransferError } from "./model.ts";
import type { Pack } from "./model.ts";
import { WorkerLock } from "./worker-lock.ts";

export interface Delivery {
  readonly directory: string;
  readonly changed: boolean;
  readonly revision?: string;
}

const LOCKED_STAGE = /^\.transfer-lock-([A-Za-z0-9_-]{24})-[A-Za-z0-9]+$/;

// Keep output in input order and drain started jobs before propagating a failure.
export async function mapOrdered<T, U>(
  items: readonly T[], concurrency: number, run: (item: T, index: number) => Promise<U>,
): Promise<U[]> {
  const results = new Array<U>(items.length);
  let next = 0;
  let failure: { index: number; error: unknown } | undefined;

  function recordFailure(index: number, error: unknown) {
    if (!failure || index < failure.index) failure = { index, error };
  }

  async function work() {
    while (!failure && next < items.length) {
      const index = next++;
      try {
        results[index] = await run(items[index], index);
      } catch (error) {
        recordFailure(index, error);
      }
    }
  }

  await Promise.all(Array.from({ length: Math.min(concurrency, items.length) }, work));
  if (failure) throw failure.error;
  return results;
}

// Python's default JSON formatting separates every array element with comma-space.
type DigestValue = string | number | readonly DigestValue[];

function digestJson(value: DigestValue): string {
  return Array.isArray(value)
    ? `[${value.map((item) => digestJson(item)).join(", ")}]`
    : JSON.stringify(value);
}

export function digest(pack: Pack, receiver: string, variant = ""): string {
  const hash = createHash("sha256");
  const length = Buffer.allocUnsafe(8);
  function add(value: Buffer | string) {
    const bytes = typeof value === "string" ? Buffer.byteLength(value) : value.length;
    length.writeBigUInt64BE(BigInt(bytes));
    hash.update(length);
    if (typeof value === "string") hash.update(value, "utf8");
    else hash.update(value);
  }
  add(digestJson([1, receiver, variant, pack.title, pack.publisher, pack.source]));
  add(pack.cover ?? "");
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

export async function verifyDelivery(root: string, { revision, expectedFiles, fileName }: {
  revision?: string; expectedFiles?: readonly { name: string; size: number }[]; fileName?: string;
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
    const selected = fileName === undefined ? files : files.filter(([name]) => name === fileName);
    if (!selected.length) return false;
    if (selected.some(([name]) => name !== basename(name) || !name || name === "transfer.json" || name === ".." || name === ".")) {
      return false;
    }
    let valid = true;
    await mapOrdered(selected, 4, async ([name, metadata]) => {
      if (!valid) return;
      const file = join(root, name);
      const info = await lstat(file);
      if (!info.isFile() || !info.size || info.size !== metadata.size || await checksum(file) !== metadata.sha256) valid = false;
    });
    return valid;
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
  const worker = new WorkerLock(output, ".transfer-worker-");
  const entries = await readdir(output, { withFileTypes: true });
  for (const entry of entries) {
    const owner = entry.isDirectory() ? LOCKED_STAGE.exec(entry.name)?.[1] : undefined;
    if (!owner) continue;
    try {
      if (!worker.isLocked(owner)) await rm(join(output, entry.name), { recursive: true, force: true });
    } catch {
      // Staging cleanup is optional when liveness or filesystem access is uncertain.
    }
  }
  for (const name of entries.map(({ name }) => name).filter((name) => name === prefix || name.startsWith(prefix + "-")).sort()) {
    const candidate = join(output, name);
    if (await verifyDelivery(candidate, { revision })) return { directory: candidate, changed: false, revision };
  }
  worker.acquire();
  let temp: string | undefined;
  try {
    temp = await mkdtemp(join(output, `.transfer-lock-${worker.id}-`));
    const stage = join(temp, "result");
    await mkdir(stage);
    await write(pack, stage);
    const outputs = (await readdir(stage, { withFileTypes: true }))
      .filter((entry) => entry.isFile() && entry.name !== "transfer.json");
    if (!outputs.length) throw new TransferError("The receiver did not produce any files.");
    const files = Object.fromEntries(await mapOrdered(outputs, 4, async ({ name }) => {
      const path = join(stage, name);
      const { size } = await lstat(path);
      if (!size) throw new TransferError(`The receiver produced an empty file: ${name}.`);
      return [name, { size, sha256: await checksum(path) }] as const;
    }));
    const manifest = { digest: revision, receiver, title: pack.title, sticker_count: pack.stickers.length, files };
    await writeFile(join(stage, "transfer.json"), JSON.stringify(manifest, null, 2) + "\n", { flag: "wx" });

    // Competing repairs try the same path so an already published result can be reused.
    for (let attempt = 0; ; attempt += 1) {
      const target = join(output, attempt === 0 ? prefix : `${prefix}-repair-${attempt}`);
      try {
        await rename(stage, target);
        return { directory: target, changed: true, revision };
      } catch (error) {
        if (!(await lstat(target).catch(() => null))) throw error;
        if (await verifyDelivery(target, { revision })) return { directory: target, changed: false, revision };
      }
    }
  } finally {
    try {
      if (temp) await rm(temp, { recursive: true, force: true });
    } finally {
      worker.close();
    }
  }
}
