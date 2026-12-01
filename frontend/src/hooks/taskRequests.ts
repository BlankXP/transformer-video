import type { TaskDetail } from "../types";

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
