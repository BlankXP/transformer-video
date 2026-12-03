import assert from "node:assert/strict";
import test from "node:test";
import { createTaskRequests, loadTaskDetail, refreshTaskDetail, saveTaskSubtitles } from "../src/hooks/taskRequests.ts";

test("terminal detail is published after a transient failure", async () => {
  let attempts = 0;
  const published = [];
  await refreshTaskDetail("finished", new AbortController().signal, async id => {
    if (++attempts === 1) throw new Error("temporary");
    return { task_id: id, stage: "completed" };
  }, detail => published.push(detail.stage), [0], () => true);
  assert.equal(attempts, 2);
  assert.deepEqual(published, ["completed"]);
});

test("switching tasks cancels a detail retry during backoff", async () => {
  const controller = new AbortController();
  let attempts = 0;
  const detail = refreshTaskDetail("old", controller.signal, async () => {
    attempts++;
    throw new Error("temporary");
  }, () => assert.fail("received cancelled detail"), [500], () => true);
  await new Promise(resolve => setImmediate(resolve));
  controller.abort();
  await assert.rejects(detail, { name: "AbortError" });
  assert.equal(attempts, 1);
});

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

for (const oldOutcome of ["success", "failure"]) {
  test(`an old save ${oldOutcome} cannot update the newly selected task`, async () => {
    const requests = createTaskRequests();
    const draftA = [{ translated_text: "A subtitle" }];
    const draftB = [{ translated_text: "B subtitle" }];
    const submissions = [];
    const notifications = [];
    const oldResponse = Promise.withResolvers();
    const save = (id, revision, draft) => {
      submissions.push({ id, revision, draft });
      return id === "A" ? oldResponse.promise : Promise.resolve({ task_id: id, message: "saved B" });
    };
    const onSaved = result => notifications.push(result.task_id);
    const onError = error => notifications.push(error.message);
    const old = saveTaskSubtitles("A", 2, draftA, requests.begin(), save, onSaved, onError);
    requests.cancel();
    await saveTaskSubtitles("B", 7, draftB, requests.begin(), save, onSaved, onError);

    if (oldOutcome === "success") oldResponse.resolve({ task_id: "A", message: "saved A" });
    else oldResponse.reject(new Error("A save failed"));
    await old;

    assert.deepEqual(submissions, [{ id: "A", revision: 2, draft: draftA }, { id: "B", revision: 7, draft: draftB }]);
    assert.deepEqual(notifications, ["B"]);
  });
}

test("a save response must identify the task that was saved", async () => {
  const requests = createTaskRequests();
  const errors = [];
  await saveTaskSubtitles("B", 7, [], requests.begin(), async () => ({ task_id: "A", message: "saved A" }),
    () => assert.fail("published the wrong save result"), error => errors.push(error.message));
  assert.match(errors[0], /其他任务/);
});
