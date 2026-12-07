import { randomBytes } from "node:crypto";
import { rm } from "node:fs/promises";
import { MAX_PACK_BYTES, TransferError } from "./model.ts";

interface PendingArchive {
  directory: string;
  path: string;
  bytes: number;
  source: string;
  ownerId: number | undefined;
  sessionToken: string;
  selections: ReadonlySet<string>;
}

interface HeldArchive {
  archive: PendingArchive;
  timer: NodeJS.Timeout;
  remaining: Set<string>;
  busy: boolean;
}

type SelectionResult<T> =
  | { status: "converted"; result: T; hasRemaining: boolean }
  | { status: "busy" }
  | { status: "already-converted" };

const MAX_PENDING_BYTES = 2 * MAX_PACK_BYTES;
const MAX_PENDING_UPLOADS = 32;
const SELECTION_WINDOW_MS = 5 * 60 * 1000;

export class PendingArchiveUploads {
  private readonly pending = new Map<string, HeldArchive>();
  private bytes = 0;
  private count = 0;
  private closed = false;

  hold(archive: PendingArchive): string | undefined {
    if (this.closed || this.count >= MAX_PENDING_UPLOADS || this.bytes + archive.bytes > MAX_PENDING_BYTES) return undefined;
    const token = randomBytes(18).toString("base64url");
    const timer = setTimeout(() => { void this.discard(token); }, SELECTION_WINDOW_MS).unref();
    this.pending.set(token, { archive, timer, remaining: new Set(archive.selections), busy: false });
    this.bytes += archive.bytes;
    this.count++;
    return token;
  }

  async use<T>(token: string, sessionToken: string, selection: string,
    convert: (archive: PendingArchive) => Promise<T>): Promise<SelectionResult<T> | undefined> {
    const entry = this.pending.get(token);
    if (!entry || entry.archive.sessionToken !== sessionToken) return undefined;
    if (!entry.archive.selections.has(selection)) throw new TransferError("The selected pack is not in this archive.");
    if (entry.busy) return { status: "busy" };
    if (!entry.remaining.has(selection)) return { status: "already-converted" };
    entry.busy = true;
    let converted = false;
    try {
      const result = await convert(entry.archive);
      converted = true;
      entry.remaining.delete(selection);
      return { status: "converted", result, hasRemaining: entry.remaining.size > 0 && this.pending.has(token) };
    } finally {
      entry.busy = false;
      // Expiry, sign-out or shutdown can retire an archive during a conversion.
      if (!this.pending.has(token)) await this.remove(entry.archive);
      else if (!converted || !entry.remaining.size) await this.discard(token);
    }
  }

  async discardSession(token: string): Promise<void> {
    await this.discardMatching((archive) => archive.sessionToken === token);
  }

  async discardAccount(id: number): Promise<void> {
    await this.discardMatching((archive) => archive.ownerId === id);
  }

  async close(): Promise<void> {
    this.closed = true;
    await this.discardMatching(() => true);
  }

  private async discardMatching(matches: (archive: PendingArchive) => boolean): Promise<void> {
    const discarded: Promise<void>[] = [];
    for (const [token, { archive }] of this.pending) {
      if (matches(archive)) discarded.push(this.discard(token));
    }
    await Promise.all(discarded);
  }

  private async discard(token: string): Promise<void> {
    const entry = this.pending.get(token);
    if (!entry) return;
    this.pending.delete(token);
    clearTimeout(entry.timer);
    if (!entry.busy) await this.remove(entry.archive);
  }

  private async remove(archive: PendingArchive): Promise<void> {
    try {
      await rm(archive.directory, { recursive: true, force: true });
    } catch {
      console.warn("Could not remove a temporary sticker archive.");
    } finally {
      this.count--;
      this.bytes -= archive.bytes;
    }
  }
}
