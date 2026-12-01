import { useState, useEffect, useCallback } from "react";
import { AuthError, listTasks, retryTask, deleteTask } from "../api/client";
import { createTaskRequests } from "../hooks/taskRequests";
import type { TaskSummary, TaskStage } from "../types";
import { isRetryableStage } from "../types";

const STAGE_LABELS: Record<string, string> = {
  downloading: "下载视频",
  extracting_audio: "提取音频",
  recognizing: "语音识别",
  translating: "翻译字幕",
  generating_subtitle: "生成字幕",
  burning_subtitle: "烧录字幕",
  completed: "已完成",
  partial: "部分完成",
  no_speech: "无可用语音",
  failed: "失败",
};

function formatTime(ts?: number): string {
  if (!ts) return "-";
  return new Date(ts).toLocaleString("zh-CN", {
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
  });
}

function getStageColor(stage: TaskStage | string): string {
  if (stage === "completed") return "text-green-600 bg-green-50";
  if (stage === "failed") return "text-red-600 bg-red-50";
  if (stage === "partial") return "text-amber-800 bg-amber-50";
  if (stage === "no_speech") return "text-gray-700 bg-gray-100";
  return "text-blue-600 bg-blue-50";
}

interface Props {
  authenticated: boolean;
  onTaskSelect: (taskId: string) => void;
  onRetry: (taskId: string) => void;
  onDelete: (taskId: string) => void;
  /** 操作失败原因冒泡到全局 toast，保留后端 409「任务正在处理中」等具体文案 */
  onError: (error: unknown) => void;
}

function TaskHistoryPanel({ authenticated, onTaskSelect, onRetry, onDelete, onError }: Props) {
  const [tasks, setTasks] = useState<TaskSummary[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [retrying, setRetrying] = useState<string | null>(null);
  const [deleting, setDeleting] = useState<string | null>(null);
  const [requests] = useState(createTaskRequests);
  const [actions] = useState(createTaskRequests);

  const fetchTasks = useCallback(async () => {
    if (!authenticated) return;
    const signal = requests.begin();
    try {
      const data = await listTasks(signal);
      if (signal.aborted) return;
      setTasks(data);
      setError(null);
    } catch (e) {
      if (signal.aborted) return;
      if (e instanceof AuthError) onError(e);
      setError(e instanceof Error ? e.message : "任务列表加载失败");
    } finally {
      if (!signal.aborted) setLoading(false);
    }
  }, [authenticated, onError, requests]);

  // 页面隐藏时暂停轮询，切回时立即补一次，避免后台标签页白白拉任务列表
  useEffect(() => {
    if (!authenticated) return;
    let stopped = false;
    let timer: number;

    const tick = async () => {
      if (document.visibilityState === "visible") {
        await fetchTasks();
      }
      if (!stopped) timer = window.setTimeout(tick, 10000);
    };
    timer = window.setTimeout(tick, 0);

    const onVisibilityChange = () => {
      if (document.visibilityState === "visible") {
        fetchTasks();
      }
    };
    document.addEventListener("visibilitychange", onVisibilityChange);

    return () => {
      stopped = true;
      window.clearTimeout(timer);
      document.removeEventListener("visibilitychange", onVisibilityChange);
      requests.cancel();
      actions.cancel();
    };
  }, [authenticated, fetchTasks, requests, actions]);

  const handleRetry = async (taskId: string) => {
    setRetrying(taskId);
    const signal = actions.begin();
    try {
      await retryTask(taskId, signal);
      if (signal.aborted) return;
      onRetry(taskId);
      await fetchTasks();
    } catch (e: unknown) {
      if (!signal.aborted) onError(e);
    } finally {
      setRetrying(null);
    }
  };

  const handleDelete = async (taskId: string) => {
    if (!confirm("确定删除该任务？删除后不可恢复。")) return;
    setDeleting(taskId);
    const signal = actions.begin();
    try {
      await deleteTask(taskId, signal);
      if (signal.aborted) return;
      onDelete(taskId);
      await fetchTasks();
    } catch (e: unknown) {
      if (!signal.aborted) onError(e);
    } finally {
      setDeleting(null);
    }
  };

  if (!authenticated) return null;

  return (
    <div className="bg-white rounded-xl shadow-sm border border-gray-200 p-6">
      <div className="flex items-center justify-between mb-4">
        <h3 className="text-sm font-semibold text-gray-700">历史任务</h3>
        <button
          onClick={() => {
            setLoading(true);
            void fetchTasks();
          }}
          disabled={loading}
          className="text-xs text-blue-600 hover:text-blue-700 disabled:text-gray-400 transition"
        >
          {loading ? "加载中..." : "刷新"}
        </button>
      </div>
      {error && (
        <p className="text-xs text-red-500 bg-red-50 rounded px-2 py-1.5 mb-3">{error}</p>
      )}
      {tasks.length === 0 ? (
        <p className="text-gray-400 text-sm text-center py-4">暂无历史任务</p>
      ) : (
        <div className="space-y-2 max-h-[400px] overflow-y-auto">
          {tasks.map((task) => (
            <div
              key={task.task_id}
              className="flex items-center justify-between p-3 rounded-lg border border-gray-100 hover:bg-gray-50 transition"
            >
              <div
                className="flex-1 min-w-0 cursor-pointer"
                onClick={() => onTaskSelect(task.task_id)}
              >
                <div className="flex items-center gap-2">
                  <span className={`text-xs px-2 py-0.5 rounded-full font-medium ${getStageColor(task.stage)}`}>
                    {STAGE_LABELS[task.stage] || task.stage}
                  </span>
                  <span className="text-xs text-gray-400">{formatTime(task.created_at)}</span>
                </div>
                <p className="text-sm text-gray-700 truncate mt-1">
                  {task.url || task.task_id}
                </p>
                {isRetryableStage(task.stage) && task.message && (
                  <p className="text-xs text-red-500 truncate mt-0.5">{task.message}</p>
                )}
              </div>
              <div className="flex items-center gap-2 ml-3">
                {isRetryableStage(task.stage) && (
                  <button
                    onClick={() => handleRetry(task.task_id)}
                    disabled={retrying !== null || deleting !== null}
                    className="text-xs px-3 py-1.5 bg-orange-500 text-white rounded-lg hover:bg-orange-600 disabled:bg-gray-300 transition whitespace-nowrap"
                  >
                    {retrying === task.task_id ? "重试中..." : "重试"}
                  </button>
                )}
                <button
                  onClick={() => handleDelete(task.task_id)}
                  disabled={retrying !== null || deleting !== null}
                  className="text-xs px-3 py-1.5 bg-gray-200 text-gray-600 rounded-lg hover:bg-red-500 hover:text-white disabled:bg-gray-300 transition whitespace-nowrap"
                >
                  {deleting === task.task_id ? "删除中..." : "删除"}
                </button>
              </div>
            </div>
          ))}
        </div>
      )}
    </div>
  );
}

export default TaskHistoryPanel;
