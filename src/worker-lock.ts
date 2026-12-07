import { randomBytes } from "node:crypto";
import { mkdirSync, rmSync, statSync } from "node:fs";
import { hostname } from "node:os";
import { join } from "node:path";
import { DatabaseSync } from "node:sqlite";

const WORKER_LABEL = /^lock:([A-Za-z0-9_-]{24})$/;

export class WorkerLock {
  readonly id = randomBytes(18).toString("base64url");
  readonly label = "lock:" + this.id;
  private readonly legacyHost = hostname();
  private readonly directory: string;
  private readonly filenamePrefix: string;
  private database?: DatabaseSync;

  constructor(directory: string, filenamePrefix = "") {
    this.directory = directory;
    this.filenamePrefix = filenamePrefix;
  }

  acquire(): string {
    if (this.database) return this.label;
    mkdirSync(this.directory, { recursive: true, mode: 0o700 });
    const database = new DatabaseSync(this.path(this.id), { timeout: 0 });
    try {
      // The separate SQLite file holds an OS lock without blocking writes to the store.
      database.exec("BEGIN IMMEDIATE");
      this.database = database;
      return this.label;
    } catch (error) {
      database.close();
      throw error;
    }
  }

  isRunning(label: string, pid: number): boolean {
    const id = WORKER_LABEL.exec(label)?.[1];
    if (!id) {
      // Older workers wrote a hostname and PID. A foreign PID is still inconclusive.
      if (label !== this.legacyHost) return true;
      try {
        process.kill(pid, 0);
        return true;
      } catch (error) {
        return (error as NodeJS.ErrnoException).code !== "ESRCH";
      }
    }
    return this.isLocked(id);
  }

  isLocked(id: string): boolean {
    if (!/^[A-Za-z0-9_-]{24}$/.test(id)) return true;
    if (id === this.id && this.database) return true;
    const path = this.path(id);
    if (!statSync(path, { throwIfNoEntry: false })) return false;
    const probe = new DatabaseSync(path, { timeout: 0 });
    try {
      probe.exec("BEGIN IMMEDIATE");
    } catch (error) {
      if ((error as { errcode?: number }).errcode === 5) return true; // SQLITE_BUSY
      throw error;
    } finally {
      probe.close();
    }
    this.discard(path);
    return false;
  }

  close(): void {
    if (!this.database) return;
    this.database.close();
    this.database = undefined;
    this.discard(this.path(this.id));
  }

  private path(id: string): string {
    return join(this.directory, this.filenamePrefix + id + ".sqlite3");
  }

  private discard(path: string): void {
    try {
      rmSync(path, { force: true });
    } catch {
      // Another probe may still have the file open. The released lock is sufficient.
    }
  }
}
