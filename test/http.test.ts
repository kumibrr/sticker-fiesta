import assert from "node:assert/strict";
import { once } from "node:events";
import { createServer } from "node:http";
import { test } from "node:test";
import { HTTPStatusError, httpRequest, setFetchForTesting } from "../src/http.ts";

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
