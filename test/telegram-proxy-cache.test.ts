import assert from "node:assert/strict";
import { test } from "node:test";
import { TelegramProxyCache } from "../src/telegram-proxy-cache.ts";

test("Telegram proxy cache bounds bytes, evicts least-recently-used entries, and expires hits", async (t) => {
  let now = 0;
  t.mock.method(performance, "now", () => now);
  const cache = new TelegramProxyCache(60, 3, 4);
  const load = (value: string) => async () => Buffer.from(value);
  const unexpected = async () => assert.fail("Expected a cached response");

  await cache.get("a", load("aa"));
  await cache.get("b", load("bb"));
  assert.equal((await cache.get("a", unexpected)).toString(), "aa");
  await cache.get("c", load("cc"));
  assert.equal((await cache.get("a", unexpected)).toString(), "aa");
  assert.equal((await cache.get("b", load("B"))).toString(), "B");
  assert.equal((await cache.get("oversized", load("12345"))).toString(), "12345");
  assert.equal((await cache.get("oversized", load("ok"))).toString(), "ok");

  now = 60;
  assert.equal((await cache.get("oversized", load("new"))).toString(), "new");
});

test("Telegram proxy cache shares concurrent misses and retries failed loads", async () => {
  const cache = new TelegramProxyCache(60_000, 1, 10);
  const upstream = Promise.withResolvers<Buffer>();
  const first = cache.get("file", () => upstream.promise);
  const second = cache.get("file", async () => assert.fail("Expected an in-flight load"));
  const rejected = Promise.all([assert.rejects(first, /upstream/), assert.rejects(second, /upstream/)]);
  upstream.reject(new Error("upstream"));
  await rejected;

  const body = Buffer.from("ok");
  assert.equal(await cache.get("file", async () => body), body);
  assert.equal(await cache.get("file", async () => assert.fail("Expected a cached response")), body);
  await cache.get("next", async () => body);
  assert.equal((await cache.get("file", async () => Buffer.from("refetched"))).toString(), "refetched");
});
