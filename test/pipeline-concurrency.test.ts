import assert from "node:assert/strict";
import { test } from "node:test";

test("bounded pipeline work preserves input order and drains after a failure", async () => {
  const { mapOrdered } = await import("../src/transfer.ts");
  const { promise: held, resolve: release } = Promise.withResolvers<void>();
  const started: number[] = [];
  const result = mapOrdered([0, 1, 2], 2, async (value) => {
    started.push(value);
    if (value === 0) await held;
    return value * 2;
  });
  assert.deepEqual(started, [0, 1]);
  release();
  assert.deepEqual(await result, [0, 2, 4]);

  const { promise: pending, resolve: finish } = Promise.withResolvers<void>();
  const failure = new Error("conversion failed");
  const processed: number[] = [];
  const failed = mapOrdered([0, 1, 2], 2, async (value) => {
    if (value === 0) throw failure;
    await pending;
    processed.push(value);
  });
  const checked = assert.rejects(failed, (error) => {
    assert.deepEqual(processed, [1]);
    return error === failure;
  });
  finish();
  await checked;
});
