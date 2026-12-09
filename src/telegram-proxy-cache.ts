/** Per-server cache for successful Telegram proxy response bodies. */
export class TelegramProxyCache {
  private readonly entries = new Map<string, { body: Buffer; expiresAt: number }>();
  private readonly pending = new Map<string, Promise<Buffer>>();
  private bytes = 0;

  private readonly ttlMs: number;
  private readonly maxEntries: number;
  private readonly maxBytes: number;

  constructor(ttlMs: number, maxEntries: number, maxBytes: number) {
    this.ttlMs = ttlMs;
    this.maxEntries = maxEntries;
    this.maxBytes = maxBytes;
  }

  async get(key: string, load: () => Promise<Buffer>): Promise<Buffer> {
    const entry = this.entries.get(key);
    if (entry) {
      this.entries.delete(key);
      if (entry.expiresAt > performance.now()) {
        this.entries.set(key, entry);
        return entry.body;
      }
      this.bytes -= entry.body.length;
    }

    const pending = this.pending.get(key);
    if (pending) return pending;
    // Keep the number of tracked misses bounded, too.
    if (this.pending.size >= this.maxEntries) return load();
    const loading = load().then((body) => {
      if (body.length <= this.maxBytes) {
        while (this.entries.size >= this.maxEntries || this.bytes + body.length > this.maxBytes) {
          const oldest = this.entries.keys().next().value!;
          this.bytes -= this.entries.get(oldest)!.body.length;
          this.entries.delete(oldest);
        }
        this.entries.set(key, { body, expiresAt: performance.now() + this.ttlMs });
        this.bytes += body.length;
      }
      return body;
    }).finally(() => this.pending.delete(key));
    this.pending.set(key, loading);
    return loading;
  }
}
