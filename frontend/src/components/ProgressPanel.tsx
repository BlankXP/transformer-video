import type { TaskStage } from "../types";
import { isTerminalStage, PIPELINE_STAGES, STAGE_LABELS } from "../types";

interface Props {
  stage: TaskStage | null;
  progress: number;
  message: string;
  translateSubtitles?: boolean;
  completedSteps?: TaskStage[];
}

function ProgressPanel({ stage, progress, message, translateSubtitles, completedSteps }: Props) {
  if (!stage) {
    return (
      <div className="bg-white rounded-xl shadow-sm border border-gray-200 p-6">
        <p className="text-gray-400 text-center">等待任务开始...</p>
      </div>
    );
  }

  const stageIndex = PIPELINE_STAGES.findIndex(step => step === stage);
  const visibleStages = translateSubtitles === false ? PIPELINE_STAGES.slice(0, 1) : PIPELINE_STAGES;
  const isFailed = stage === "failed";
  const terminal = isTerminalStage(stage);
  const percent = Math.min(100, Math.max(0, Math.round(progress * 100)));

  return (
    <div className="bg-white rounded-xl shadow-sm border border-gray-200 p-6 space-y-3">
      <h3 className="text-sm font-semibold text-gray-700">处理进度</h3>
      {visibleStages.map((step, i) => {
        const isDone = terminal && completedSteps ? completedSteps.includes(step) : i < stageIndex;
        const isCurrent = step === stage && !terminal;
        return (
          <div key={step} aria-current={isCurrent ? "step" : undefined} className="flex items-center gap-2">
            <span aria-hidden="true" className={`w-5 h-5 flex items-center justify-center rounded-full text-xs ${
              isDone ? "bg-green-500 text-white" : isCurrent ? "bg-blue-500 text-white animate-pulse" : "bg-gray-200 text-gray-400"
            }`}>
              {isDone ? "✓" : i + 1}
            </span>
            <span className={`text-sm ${isDone ? "text-green-600" : isCurrent ? "text-blue-600 font-medium" : "text-gray-400"}`}>
              {STAGE_LABELS[step]}
            </span>
          </div>
        );
      })}
      {!terminal && (
        <div className="mt-3">
          <div role="progressbar" aria-label="任务进度" aria-valuenow={percent} aria-valuetext={message || undefined}
            className="w-full bg-gray-200 rounded-full h-2">
            <div
              className="bg-blue-500 h-2 rounded-full transition-all duration-300"
              style={{ width: `${percent}%` }}
            />
          </div>
          <p className="text-xs text-gray-500 mt-1">{message}</p>
        </div>
      )}
      {terminal && (
        <p className={isFailed ? "text-red-600 text-sm" : stage === "partial" ? "text-amber-700 text-sm" : "text-green-700 text-sm"} role="status">
          {message || (isFailed ? "处理失败" : "处理完成")}
        </p>
      )}
    </div>
  );
}

export default ProgressPanel;
