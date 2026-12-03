import type { SubtitleEntry, TaskDetail } from "../types";

export function createTaskRequests() {
  let controller: AbortController | undefined;

  return {
    begin() {
      controller?.abort();
      controller = new AbortController();
      return controller.signal;
    },
    cancel() {
      controller?.abort();
    },
  };
}

export async function loadTaskDetail(
  taskId: string,
  signal: AbortSignal,
  load: (id: string, signal: AbortSignal) => Promise<TaskDetail>,
  publish: (detail: TaskDetail) => void,
) {
  const detail = await load(taskId, signal);
  if (signal.aborted) return;
  if (detail.task_id !== taskId) throw new Error("服务器返回了其他任务的详情");
  publish(detail);
}

export async function refreshTaskDetail(
  taskId: string,
  signal: AbortSignal,
  load: (id: string, signal: AbortSignal) => Promise<TaskDetail>,
  publish: (detail: TaskDetail) => void,
  delays: readonly number[],
  canRetry: (error: unknown) => boolean,
) {
  for (const delay of [...delays, null]) {
    try {
      const requestSignal = AbortSignal.any([signal, AbortSignal.timeout(15_000)]);
      await loadTaskDetail(taskId, requestSignal, load, publish);
      requestSignal.throwIfAborted();
      return;
    } catch (error) {
      if (signal.aborted || delay === null || !canRetry(error)) throw error;
      await new Promise<void>((resolve) => {
        const timer = setTimeout(finish, delay);
        function finish() {
          clearTimeout(timer);
          signal.removeEventListener("abort", finish);
          resolve();
        }
        signal.addEventListener("abort", finish, { once: true });
      });
      signal.throwIfAborted();
    }
  }
}

type SaveResult = { task_id: string; message: string };

export async function saveTaskSubtitles(
  taskId: string,
  revision: number,
  subtitles: SubtitleEntry[],
  signal: AbortSignal,
  save: (id: string, revision: number, subtitles: SubtitleEntry[], signal: AbortSignal) => Promise<SaveResult>,
  onSaved: (result: SaveResult) => void,
  onError: (error: unknown) => void,
) {
  try {
    const result = await save(taskId, revision, subtitles, signal);
    if (signal.aborted) return;
    if (result.task_id !== taskId) throw new Error("服务器返回了其他任务的保存结果");
    onSaved(result);
    return result;
  } catch (error) {
    if (!signal.aborted) onError(error);
  }
}
