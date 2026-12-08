import assert from "node:assert/strict";
import { once } from "node:events";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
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
