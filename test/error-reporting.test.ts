import assert from "node:assert/strict";
import { createServer } from "node:http";
import { once } from "node:events";
import { test } from "node:test";
import { close } from "@sentry/node";
import { reportUnexpectedError, startErrorReporting } from "../src/error-reporting.ts";

test("sends a release-tagged diagnostic stack to the DSN project", async () => {
  const envelopes: string[] = [];
  const paths: string[] = [];
  const server = createServer(async (request, response) => {
    paths.push(new URL(request.url ?? "/", "http://localhost").pathname);
    const chunks: Buffer[] = [];
    for await (const chunk of request) chunks.push(chunk);
    envelopes.push(Buffer.concat(chunks).toString());
    response.end("{}");
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const previousRelease = process.env.GLITCHTIP_RELEASE;
  const release = "sticker-fiesta-backend@0123456789abcdef";
  process.env.GLITCHTIP_RELEASE = release;
  try {
    const address = server.address();
    assert.ok(address && typeof address !== "string");
    const error = new Error("private-sticker-url", { cause: new Error("private-provider-token") });
    reportUnexpectedError(error, "web");
    assert.equal(envelopes.length, 0);
    startErrorReporting(`http://test@127.0.0.1:${address.port}/1`);
    reportUnexpectedError(error, "web");
    assert.equal(await close(2_000), true);

    assert.equal(envelopes.length, 1);
    assert.deepEqual(paths, ["/api/1/envelope/"]);
    assert.doesNotMatch(envelopes[0], /private-sticker-url|private-provider-token/);
    const event = JSON.parse(envelopes[0].trim().split("\n")[2]);
    assert.equal(event.release, release);
    assert.equal(event.tags.component, "web");
    assert.equal(event.exception.values[0].type, "Error");
    assert.ok(event.exception.values[0].stacktrace.frames.length);
    assert.equal(event.request, undefined);
    assert.equal(event.user, undefined);
  } finally {
    if (previousRelease === undefined) delete process.env.GLITCHTIP_RELEASE;
    else process.env.GLITCHTIP_RELEASE = previousRelease;
    await close(2_000);
    server.close();
  }
});
