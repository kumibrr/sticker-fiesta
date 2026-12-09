import assert from "node:assert/strict";
import { once } from "node:events";
import { mkdtemp, rm } from "node:fs/promises";
import http from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { brotliDecompressSync, gunzipSync } from "node:zlib";
import { signPublicJwt, verifyApiKey, verifyPublicJwt } from "../src/public-server.ts";
import { FiestaStore } from "../src/tracker.ts";
import { createWebServer } from "../src/webapp.ts";

async function startPublicServer(publicConfig: Record<string, unknown>, extraDeps: Record<string, unknown> = {}) {
  const dir = await mkdtemp(join(tmpdir(), "sf-public-test-"));
  const store = new FiestaStore(dir);
  const server = createWebServer(store, {
    publicConfig: { publicMode: true, instanceUrl: "https://api.stickerfiesta.app", ...publicConfig },
    fetchStickerSet: async (name: string) => ({
      name,
      title: "Public Pack",
      sticker_type: "regular",
      stickers: [],
    }),
    ...extraDeps,
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const address = server.address();
  assert(address && typeof address !== "string");
  const baseUrl = `http://127.0.0.1:${address.port}`;
  return {
    baseUrl,
    close: async () => {
      await new Promise<void>((resolve) => server.close(() => resolve()));
      store.close();
      await rm(dir, { recursive: true, force: true });
    },
  };
}

test("public server exposes Cobalt-style /api/info and /api/ready without rate limiting", async () => {
  const srv = await startPublicServer({ rateLimitMax: 2, rateLimitWindowSeconds: 60 });
  try {
    const infoRes = await fetch(`${srv.baseUrl}/api/info`);
    assert.equal(infoRes.status, 200);
    assert.equal(infoRes.headers.get("ratelimit-limit"), null);
    const info = (await infoRes.json()) as {
      sticker_fiesta: {
        mode: string;
        url: string;
        auth: { required: boolean; methods: string[] };
        rateLimit: { max: number };
      };
    };
    assert.equal(info.sticker_fiesta.mode, "public");
    assert.equal(info.sticker_fiesta.url, "https://api.stickerfiesta.app");
    assert.equal(info.sticker_fiesta.auth.required, false);
    assert.deepEqual(info.sticker_fiesta.auth.methods, ["none"]);
    assert.equal(info.sticker_fiesta.rateLimit.max, 2);

    const readyRes = await fetch(`${srv.baseUrl}/api/ready`);
    assert.equal(readyRes.status, 200);
    assert.deepEqual(await readyRes.json(), { ok: true, mode: "public" });
  } finally {
    await srv.close();
  }
});

test("public server allows anonymous Telegram sticker-set fetches and enforces RateLimit-* headers", async () => {
  const srv = await startPublicServer({ rateLimitMax: 2, rateLimitWindowSeconds: 60 });
  try {
    const first = await fetch(`${srv.baseUrl}/api/telegram/sticker-set/fiesta_pack`);
    assert.equal(first.status, 200);
    assert.equal(first.headers.get("ratelimit-limit"), "2");
    assert.equal(first.headers.get("ratelimit-remaining"), "1");
    assert.equal(((await first.json()) as { title: string }).title, "Public Pack");

    const second = await fetch(`${srv.baseUrl}/api/telegram/sticker-set/fiesta_pack`);
    assert.equal(second.status, 200);
    assert.equal(second.headers.get("ratelimit-remaining"), "0");

    const third = await fetch(`${srv.baseUrl}/api/telegram/sticker-set/fiesta_pack`);
    assert.equal(third.status, 429);
    assert.ok(Number(third.headers.get("retry-after")) >= 1);
  } finally {
    await srv.close();
  }
});

test("public server supports optional Api-Key and Turnstile JWT auth when API_AUTH_REQUIRED=1", async () => {
  const srv = await startPublicServer(
    {
      authRequired: true,
      apiKeys: ["secret-key-123"],
      turnstileSitekey: "0xsitekey",
      turnstileSecret: "0xsecret",
      jwtSecret: "test-jwt-secret",
      rateLimitMax: 20,
    },
    {
      verifyTurnstile: async (token: string) => token === "valid-turnstile-token",
    },
  );
  try {
    // Unauthenticated request rejected
    const unauth = await fetch(`${srv.baseUrl}/api/telegram/sticker-set/fiesta_pack`);
    assert.equal(unauth.status, 401);

    // Static Api-Key accepted
    const withKey = await fetch(`${srv.baseUrl}/api/telegram/sticker-set/fiesta_pack`, {
      headers: { Authorization: "Api-Key secret-key-123" },
    });
    assert.equal(withKey.status, 200);

    // Invalid Turnstile rejected
    const badSession = await fetch(`${srv.baseUrl}/api/session`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ turnstile_token: "bad-token" }),
    });
    assert.equal(badSession.status, 401);

    // Valid Turnstile issues Bearer JWT
    const goodSession = await fetch(`${srv.baseUrl}/api/session`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ turnstile_token: "valid-turnstile-token" }),
    });
    assert.equal(goodSession.status, 200);
    const { token } = (await goodSession.json()) as { token: string };
    assert.ok(typeof token === "string" && token.split(".").length === 3);

    const withJwt = await fetch(`${srv.baseUrl}/api/telegram/sticker-set/fiesta_pack`, {
      headers: { Authorization: `Bearer ${token}` },
    });
    assert.equal(withJwt.status, 200);
  } finally {
    await srv.close();
  }
});

test("JWT and Api-Key helpers validate signatures and expiration", () => {
  const { token } = signPublicJwt("my-secret", 60, 1000);
  assert.equal(verifyPublicJwt(token, "my-secret", 1030), true);
  assert.equal(verifyPublicJwt(token, "my-secret", 1061), false);
  assert.equal(verifyPublicJwt(token, "wrong-secret", 1030), false);
  assert.equal(verifyApiKey("Api-Key abc123", ["abc123"]), true);
  assert.equal(verifyApiKey("Api-Key wrong", ["abc123"]), false);
});

test("public server supports Telegram webhook delivery and login start without long-polling", async () => {
  const received: unknown[] = [];
  const srv = await startPublicServer(
    { rateLimitMax: 20 },
    {
      telegramWebhookSecret: "wh-secret-123",
      telegramBot: {
        handleUpdate: async (update: unknown) => {
          received.push(update);
        },
      },
      fetchBotUsername: async () => "StickerFiestaBot",
    },
  );
  try {
    const bad = await fetch(`${srv.baseUrl}/api/telegram/webhook`, {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Telegram-Bot-Api-Secret-Token": "wrong" },
      body: JSON.stringify({ update_id: 1 }),
    });
    assert.equal(bad.status, 401);

    const ok = await fetch(`${srv.baseUrl}/api/telegram/webhook`, {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-Telegram-Bot-Api-Secret-Token": "wh-secret-123" },
      body: JSON.stringify({ update_id: 42 }),
    });
    assert.equal(ok.status, 200);
    assert.deepEqual(received, [{ update_id: 42 }]);

    const loginStart = await fetch(`${srv.baseUrl}/api/auth/telegram/start`, { method: "POST" });
    assert.equal(loginStart.status, 200);
    const body = (await loginStart.json()) as { bot_username: string; nonce: string };
    assert.equal(body.bot_username, "StickerFiestaBot");
    assert.ok(body.nonce.length >= 16);
  } finally {
    await srv.close();
  }
});

test("public tracking requires a Telegram account", async () => {
  const srv = await startPublicServer({});
  try {
    assert.equal((await fetch(`${srv.baseUrl}/api/tracked`)).status, 401);
    assert.equal((await fetch(`${srv.baseUrl}/api/tracked/1`, { method: "DELETE" })).status, 401);
  } finally {
    await srv.close();
  }
});

test("public rate limiting uses the configured proxy header", async () => {
  const srv = await startPublicServer({ trustProxy: true, clientIpHeader: "fly-client-ip", rateLimitMax: 1 });
  try {
    for (const [claimedIp, status] of [["192.0.2.1", 200], ["192.0.2.2", 429]] as const) {
      const response = await fetch(`${srv.baseUrl}/api/telegram/sticker-set/fiesta_pack`, {
        headers: { "fly-client-ip": "203.0.113.1", "cf-connecting-ip": claimedIp, "x-forwarded-for": claimedIp },
      });
      assert.equal(response.status, status);
    }
  } finally {
    await srv.close();
  }
});

test("pack landing page escapes store links and excludes non-HTTPS destinations", async (t) => {
  const previous = { APP_STORE_URL: process.env.APP_STORE_URL, PLAY_STORE_URL: process.env.PLAY_STORE_URL };
  t.after(() => {
    for (const [key, value] of Object.entries(previous)) {
      if (value === undefined) delete process.env[key];
      else process.env[key] = value;
    }
  });
  process.env.APP_STORE_URL = "https://example.com/store?a=1&b=2";
  process.env.PLAY_STORE_URL = "javascript:alert(1)";
  const srv = await startPublicServer({});
  try {
    const response = await fetch(`${srv.baseUrl}/open/pack/FiestaPack`);
    assert.equal(response.status, 200);
    const html = await response.text();
    assert.match(html, /stickerfiesta:\/\/pack\/FiestaPack/);
    assert.match(html, /a=1&amp;b=2/);
    assert.doesNotMatch(html, /javascript:/);
  } finally {
    await srv.close();
  }
});

test("the public provider catalog omits direct publish destinations", async () => {
  const srv = await startPublicServer({});
  try {
    const response = await fetch(`${srv.baseUrl}/api/providers`);
    const { receivers } = await response.json() as { receivers: { category: string }[] };
    assert.ok(receivers.length > 0);
    assert.ok(receivers.every(({ category }) => category !== "publish"));
  } finally {
    await srv.close();
  }
});

test("a public deployment rejects direct publishing before loading media", async () => {
  const dir = await mkdtemp(join(tmpdir(), "sf-public-publish-test-"));
  const store = new FiestaStore(dir, {
    allowPublishing: false,
    readPack: () => { throw new Error("Media must not be loaded."); },
  });
  try {
    await assert.rejects(store.convertAndStore("telegram", "FiestaPack", "telegram", { target: "12345" }),
      /Direct publishing is disabled/);
    assert.throws(() => store.addTracked("telegram", "FiestaPack", "telegram-update", { target: "FiestaPack" }),
      /Direct publishing is disabled/);
  } finally {
    store.close();
    await rm(dir, { recursive: true, force: true });
  }
});

function rawGet(url: string, headers: Record<string, string> = {}): Promise<{ status: number; headers: http.IncomingHttpHeaders; body: Buffer }> {
  return new Promise((resolve, reject) => {
    const req = http.get(url, { headers }, (res) => {
      const chunks: Buffer[] = [];
      res.on("data", (chunk: Buffer) => chunks.push(chunk));
      res.on("end", () => resolve({ status: res.statusCode ?? 0, headers: res.headers, body: Buffer.concat(chunks) }));
    });
    req.on("error", reject);
  });
}

test("server compresses large HTML/JSON with brotli or gzip and skips small or binary responses", async () => {
  const binaryPayload = Buffer.alloc(4096, 0xab);
  const srv = await startPublicServer(
    { rateLimitMax: 20 },
    { fetchStickerFile: async () => binaryPayload },
  );
  try {
    // Brotli on large HTML (/privacy)
    const brHtml = await rawGet(`${srv.baseUrl}/privacy`, { "Accept-Encoding": "gzip, br" });
    assert.equal(brHtml.status, 200);
    assert.equal(brHtml.headers["content-encoding"], "br");
    assert.match(String(brHtml.headers.vary), /Accept-Encoding/i);
    assert.match(brotliDecompressSync(brHtml.body).toString("utf8"), /Privacy/i);

    // Gzip on large JSON (/api/providers)
    const gzipJson = await rawGet(`${srv.baseUrl}/api/providers`, { "Accept-Encoding": "gzip" });
    assert.equal(gzipJson.status, 200);
    assert.equal(gzipJson.headers["content-encoding"], "gzip");
    assert.match(String(gzipJson.headers.vary), /Accept-Encoding/i);
    const parsed = JSON.parse(gunzipSync(gzipJson.body).toString("utf8")) as { sources: unknown[] };
    assert.ok(Array.isArray(parsed.sources) && parsed.sources.length > 0);

    // Small JSON (< 1 KiB) stays uncompressed
    const smallJson = await rawGet(`${srv.baseUrl}/api/ready`, { "Accept-Encoding": "br, gzip" });
    assert.equal(smallJson.status, 200);
    assert.equal(smallJson.headers["content-encoding"], undefined);
    assert.deepEqual(JSON.parse(smallJson.body.toString("utf8")), { ok: true, mode: "public" });

    // Binary response stays uncompressed even when >= 1 KiB
    const binRes = await rawGet(`${srv.baseUrl}/api/telegram/file?file_id=test-bin`, { "Accept-Encoding": "br, gzip" });
    assert.equal(binRes.status, 200);
    assert.equal(binRes.headers["content-encoding"], undefined);
    assert.deepEqual(binRes.body, binaryPayload);
  } finally {
    await srv.close();
  }
});
