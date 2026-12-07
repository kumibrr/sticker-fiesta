import assert from "node:assert/strict";
import { once } from "node:events";
import { createServer } from "node:http";
import { test } from "node:test";
import { HTTPStatusError, httpRequest, setFetchForTesting } from "../src/http.ts";
import { publicLookup } from "../src/public-https.ts";

test("public artwork requests reject local addresses before fetching", async (t) => {
  setFetchForTesting(async () => assert.fail("A private address reached the transport"));
  t.after(() => setFetchForTesting(null));
  for (const host of ["127.0.0.1", "10.0.0.1", "169.254.1.1", "[::1]", "[::ffff:7f00:1]"]) {
    await assert.rejects(httpRequest(`https://${host}/artwork.png`, { publicNetwork: true }),
      /public HTTPS/i);
  }
});

test("public artwork connections use only validated DNS results", async () => {
  const publicAddresses = [
    { address: "1.1.1.1", family: 4 },
    { address: "2606:4700:4700::1111", family: 6 },
  ];
  const resolve = (addresses: typeof publicAddresses, all = true) => new Promise((accept, reject) => {
    const lookup = publicLookup((_hostname, callback) => callback(null, addresses));
    lookup("fixtures.example", { all }, (error, results, family) => {
      if (error) reject(error);
      else accept(all ? results : { address: results, family });
    });
  });
  assert.deepEqual(await resolve(publicAddresses), publicAddresses);
  assert.deepEqual(await resolve(publicAddresses, false), publicAddresses[0]);
  await assert.rejects(resolve([...publicAddresses, { address: "192.168.0.10", family: 4 }]), /public HTTPS/i);
  await assert.rejects(resolve([{ address: "fc00::1", family: 6 }]), /public HTTPS/i);
});

test("provider timeout covers a stalled response body after headers arrive", async (t) => {
  const statuses: number[] = [];
  const server = createServer((request, response) => {
    response.writeHead(request.url === "/error" ? 502 : 200, { "Content-Length": 2 });
    response.write("a");
    const timer = setTimeout(() => response.end("b"), 1500);
    response.once("close", () => clearTimeout(timer));
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(async () => {
    setFetchForTesting(null);
    server.closeAllConnections();
    await new Promise<void>((resolve) => server.close(() => resolve()));
  });
  const address = server.address();
  assert.ok(address && typeof address !== "string");
  // Exercise real fetch streaming while the provider helper enforces HTTPS in production.
  setFetchForTesting(async (url, init) => {
    const response = await fetch(`http://127.0.0.1:${address.port}${new URL(url).pathname}`, init);
    statuses.push(response.status);
    return response;
  });
  const options = { timeoutMs: 500 };
  await assert.rejects(httpRequest("https://fixtures.example", options), /request timed out/i);
  await assert.rejects(httpRequest("https://fixtures.example/error", options),
    (error: unknown) => error instanceof HTTPStatusError && error.status === 502 && error.body.length === 0);
  assert.deepEqual(statuses, [200, 502]);
});

test("provider rate-limit errors preserve fractional retry delays", async (t) => {
  setFetchForTesting(async () => new Response(null, { status: 429, headers: { "Retry-After": "0.04" } }));
  t.after(() => setFetchForTesting(null));
  await assert.rejects(httpRequest("https://fixtures.example"),
    (error: unknown) => error instanceof HTTPStatusError && error.status === 429 && error.retryAfter === 0.04);
});
