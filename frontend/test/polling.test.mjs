import assert from "node:assert/strict";
import test from "node:test";
import { startPolling } from "../src/hooks/polling.ts";

class Visibility extends EventTarget {
  visibilityState = "visible";

  show(state) {
    this.visibilityState = state;
    this.dispatchEvent(new Event("visibilitychange"));
  }
}

test("polling waits for slow requests and coalesces refreshes", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const visibility = new Visibility();
  const requests = [];
  const poller = startPolling(signal => new Promise(resolve => requests.push({ signal, resolve })), 1000, visibility);
  try {
    t.mock.timers.tick(0);
    assert.equal(requests.length, 1);
    t.mock.timers.tick(3000);
    poller.refresh();
    visibility.show("hidden");
    visibility.show("visible");
    t.mock.timers.tick(0);
    assert.equal(requests.length, 1);

    poller.refresh(true);
    poller.refresh(true);
    requests[0].resolve();
    await Promise.resolve();
    t.mock.timers.tick(0);
    assert.equal(requests.length, 2);

    requests[1].resolve(false);
    await Promise.resolve();
    t.mock.timers.tick(5000);
    assert.equal(requests.length, 2);
  } finally {
    poller.stop();
  }
});

test("polling pauses in hidden tabs and aborts when stopped", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const visibility = new Visibility();
  visibility.show("hidden");
  const requests = [];
  const poller = startPolling(signal => new Promise(resolve => requests.push({ signal, resolve })), 1000, visibility);
  t.mock.timers.tick(3000);
  assert.equal(requests.length, 0);

  visibility.show("visible");
  t.mock.timers.tick(0);
  assert.equal(requests.length, 1);
  poller.stop();
  assert.equal(requests[0].signal.aborted, true);
  requests[0].resolve();
  await Promise.resolve();
  visibility.show("visible");
  t.mock.timers.tick(3000);
  assert.equal(requests.length, 1);
});

test("navigation and visibility changes share one slow history request", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const visibility = new Visibility();
  const requests = [];
  let cursor = "old-page";
  const poller = startPolling(() => new Promise(resolve => requests.push({ cursor, resolve })), 1000, visibility);
  try {
    t.mock.timers.tick(0);
    cursor = "middle-page";
    poller.refresh(true);
    cursor = "newest-page";
    poller.refresh(true);
    visibility.show("hidden");
    visibility.show("visible");
    t.mock.timers.tick(2000);
    assert.deepEqual(requests.map(request => request.cursor), ["old-page"]);

    requests[0].resolve();
    await Promise.resolve();
    t.mock.timers.tick(0);
    assert.deepEqual(requests.map(request => request.cursor), ["old-page", "newest-page"]);
    requests[1].resolve();
  } finally {
    poller.stop();
  }
});
