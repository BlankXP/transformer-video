import assert from "node:assert/strict";
import test from "node:test";
import { createTaskRequests, loadTaskDetail } from "../src/hooks/taskRequests.ts";

test("a late detail response cannot replace the current task or its subtitles", async () => {
  const requests = createTaskRequests();
  let finishOld;
  const oldResponse = new Promise(resolve => { finishOld = resolve; });
  const subtitles = [{ translated_text: "subtitle for selected task" }];
  let editor;
  const publish = detail => { editor = detail; };
  const old = loadTaskDetail("old", requests.begin(), () => oldResponse, publish);

  await loadTaskDetail("selected", requests.begin(), async () => ({ task_id: "selected", subtitles }), publish);
  finishOld({ task_id: "old", subtitles: [{ translated_text: "old subtitle" }] });
  await old;

  assert.equal(editor.task_id, "selected");
  assert.deepEqual(editor.subtitles, subtitles);
});

test("a response carrying the wrong identity cannot be sent to the editor", async () => {
  const requests = createTaskRequests();
  await assert.rejects(
    loadTaskDetail("selected", requests.begin(), async () => ({ task_id: "other" }),
      () => assert.fail("unexpectedly published mismatched subtitles")),
    /其他任务/,
  );
});

test("clearing the selected task discards results already in flight", async () => {
  const requests = createTaskRequests();
  let resolve;
  const pending = new Promise(finish => { resolve = finish; });
  const load = loadTaskDetail("selected", requests.begin(), () => pending, () => assert.fail("published after clear"));
  requests.cancel();
  resolve({ task_id: "selected" });
  await load;
});
