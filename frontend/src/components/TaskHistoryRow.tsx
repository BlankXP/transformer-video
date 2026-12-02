import type { TaskStage, TaskSummary } from "../types";
import { isRetryableStage } from "../types";

const STAGE_LABELS: Record<TaskStage, string> = {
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

const dateFormat = new Intl.DateTimeFormat("zh-CN", {
  month: "2-digit",
  day: "2-digit",
  hour: "2-digit",
  minute: "2-digit",
});

function getStageColor(stage: TaskStage): string {
  if (stage === "completed") return "text-green-700 bg-green-50";
  if (stage === "failed") return "text-red-700 bg-red-50";
  if (stage === "partial") return "text-amber-800 bg-amber-50";
  if (stage === "no_speech") return "text-gray-700 bg-gray-100";
  return "text-blue-700 bg-blue-50";
}

interface Props {
  task: TaskSummary;
  selected: boolean;
  action: "retry" | "delete" | null;
  actionsDisabled: boolean;
  onSelect: () => void;
  onRetry: () => void;
  onDelete: () => void;
}

export default function TaskHistoryRow({ task, selected, action, actionsDisabled, onSelect, onRetry, onDelete }: Props) {
  const target = task.url || task.task_id;
  return (
    <li className="flex items-center justify-between gap-3 rounded-lg border border-gray-200 p-3">
      <button
        type="button"
        aria-current={selected ? "true" : undefined}
        className="min-w-0 flex-1 rounded text-left hover:bg-gray-50 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-blue-600"
        onClick={onSelect}
      >
        <span className="flex items-center gap-2">
          <span className={"text-xs px-2 py-0.5 rounded-full font-medium " + getStageColor(task.stage)}>
            {STAGE_LABELS[task.stage] ?? task.stage}
          </span>
          <span className="text-xs text-gray-600">{task.created_at ? dateFormat.format(task.created_at) : "-"}</span>
        </span>
        <span className="mt-1 block truncate text-sm text-gray-700">{target}</span>
        {isRetryableStage(task.stage) && task.message && (
          <span className="mt-0.5 block truncate text-xs text-red-700">{task.message}</span>
        )}
      </button>
      <div className="flex items-center gap-2">
        {isRetryableStage(task.stage) && (
          <button
            type="button"
            aria-label={(action === "retry" ? "重试中 " : "重试任务 ") + target}
            onClick={onRetry}
            disabled={actionsDisabled}
            className="text-xs px-3 py-1.5 bg-orange-700 text-white rounded-lg hover:bg-orange-800 disabled:bg-gray-300 focus-visible:outline-2 focus-visible:outline-offset-2 whitespace-nowrap"
          >
            {action === "retry" ? "重试中..." : "重试"}
          </button>
        )}
        <button
          type="button"
          aria-label={(action === "delete" ? "删除中 " : "删除任务 ") + target}
          onClick={onDelete}
          disabled={actionsDisabled}
          className="text-xs px-3 py-1.5 bg-gray-200 text-gray-800 rounded-lg hover:bg-red-700 hover:text-white disabled:bg-gray-300 focus-visible:outline-2 focus-visible:outline-offset-2 whitespace-nowrap"
        >
          {action === "delete" ? "删除中..." : "删除"}
        </button>
      </div>
    </li>
  );
}
