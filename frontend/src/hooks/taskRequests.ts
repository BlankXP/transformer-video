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
