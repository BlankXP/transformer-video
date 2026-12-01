import assert from "node:assert/strict";
import test from "node:test";
import { isRetryableStage, isTerminalStage } from "../src/types/index.ts";

test("partial success is terminal and still retryable", () => {
  assert.equal(isTerminalStage("partial"), true);
  assert.equal(isRetryableStage("partial"), true);
});

test("silence is terminal and does not present a retry", () => {
  assert.equal(isTerminalStage("no_speech"), true);
  assert.equal(isRetryableStage("no_speech"), false);
  assert.equal(isTerminalStage("recognizing"), false);
});
