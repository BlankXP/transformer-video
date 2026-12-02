import { useEffect, useEffectEvent, useRef, useState } from "react";
import { AuthError, deleteTask, listTaskPage, retryTask } from "../api/client";
import { startPolling } from "../hooks/polling";
import { createTaskRequests } from "../hooks/taskRequests";
import type { TaskPage } from "../types";
import TaskHistoryRow from "./TaskHistoryRow";

interface Props {
  selectedTaskId: string | null;
  onTaskSelect: (taskId: string) => void;
  onRetry: (taskId: string) => void;
  onDelete: (taskId: string) => void;
  onError: (error: unknown) => void;
}

type Action = "retry" | "delete";

function TaskHistoryPanel({ selectedTaskId, onTaskSelect, onRetry, onDelete, onError }: Props) {
  const [cursors, setCursors] = useState<(string | null)[]>([null]);
  const cursor = cursors[cursors.length - 1];
  const activePage = useRef(cursors);
  const [loaded, setLoaded] = useState<{ cursor: string | null; page: TaskPage } | null>(null);
  const [failure, setFailure] = useState<{ cursor: string | null; message: string } | null>(null);
  const [fetching, setFetching] = useState(false);
  const [pending, setPending] = useState<{ taskId: string; action: Action } | null>(null);
  const [actions] = useState(createTaskRequests);
  const poller = useRef<ReturnType<typeof startPolling> | null>(null);

  const fetchPage = useEffectEvent(async (signal: AbortSignal) => {
    const pageRequest = activePage.current;
    const cursor = pageRequest[pageRequest.length - 1];
    setFetching(true);
    try {
      const page = await listTaskPage(cursor, signal);
      if (signal.aborted) return false;
      if (activePage.current !== pageRequest) return;
      setLoaded({ cursor, page });
      setFailure(null);
    } catch (error) {
      if (signal.aborted) return false;
      if (activePage.current !== pageRequest) return;
      setFailure({ cursor, message: error instanceof Error ? error.message : "任务列表加载失败" });
      if (error instanceof AuthError) {
        onError(error);
        return false;
      }
    } finally {
      if (!signal.aborted) setFetching(false);
    }
  });

  useEffect(() => {
    const current = startPolling(signal => fetchPage(signal), 10000);
    poller.current = current;
    return () => {
      current.stop();
      poller.current = null;
    };
  }, []);

  useEffect(() => () => actions.cancel(), [actions]);

  function navigate(next: (current: (string | null)[]) => (string | null)[]) {
    activePage.current = next(activePage.current);
    setCursors(activePage.current);
    poller.current?.refresh(true);
  }

  async function runAction(taskId: string, action: Action) {
    if (action === "delete" && !confirm("确定删除该任务？删除后不可恢复。")) return;
    const signal = actions.begin();
    setPending({ taskId, action });
    try {
      if (action === "retry") {
        await retryTask(taskId, signal);
        if (!signal.aborted) onRetry(taskId);
      } else {
        await deleteTask(taskId, signal);
        if (!signal.aborted) onDelete(taskId);
      }
      if (!signal.aborted) poller.current?.refresh(true);
    } catch (error) {
      if (!signal.aborted) onError(error);
    } finally {
      if (!signal.aborted) setPending(null);
    }
  }

  const page = loaded?.cursor === cursor ? loaded.page : null;
  const error = failure?.cursor === cursor ? failure.message : null;
  const nextCursor = page?.next_cursor;

  return (
    <section className="bg-white rounded-xl shadow-sm border border-gray-200 p-6" aria-label="历史任务">
      <div className="flex items-center justify-between mb-4">
        <h3 className="text-sm font-semibold text-gray-700">历史任务</h3>
        <button
          type="button"
          onClick={() => poller.current?.refresh()}
          disabled={fetching}
          className="text-xs text-blue-700 hover:text-blue-800 disabled:text-gray-500"
        >
          刷新
        </button>
      </div>
      {error && <p className="mb-3 rounded bg-red-50 p-2 text-xs text-red-700" role="alert">{error}</p>}
      {!page && !error && <p className="py-4 text-center text-sm text-gray-600" role="status">正在加载任务...</p>}
      {page && (
        page.items.length === 0 ? <p className="py-4 text-center text-sm text-gray-600">本页暂无任务</p> :
          <ul className="space-y-2 max-h-[400px] overflow-y-auto" aria-busy={fetching}>
            {page.items.map(task => (
              <TaskHistoryRow
                key={task.task_id}
                task={task}
                selected={task.task_id === selectedTaskId}
                action={pending?.taskId === task.task_id ? pending.action : null}
                actionsDisabled={pending !== null}
                onSelect={() => onTaskSelect(task.task_id)}
                onRetry={() => void runAction(task.task_id, "retry")}
                onDelete={() => void runAction(task.task_id, "delete")}
              />
            ))}
          </ul>
      )}
      {(cursors.length > 1 || nextCursor) && (
        <nav className="mt-4 flex items-center justify-between text-sm" aria-label="历史任务分页">
          <button
            type="button"
            disabled={cursors.length === 1}
            onClick={() => navigate(current => current.slice(0, -1))}
            className="rounded px-3 py-1 text-blue-700 disabled:text-gray-500"
          >
            上一页
          </button>
          <span className="text-gray-600" aria-live="polite">第 {cursors.length} 页</span>
          <button
            type="button"
            disabled={!nextCursor}
            onClick={() => {
              if (nextCursor) navigate(current => [...current, nextCursor]);
            }}
            className="rounded px-3 py-1 text-blue-700 disabled:text-gray-500"
          >
            下一页
          </button>
        </nav>
      )}
    </section>
  );
}

export default TaskHistoryPanel;
