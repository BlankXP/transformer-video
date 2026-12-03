export type TaskStage =
  | "downloading"
  | "extracting_audio"
  | "recognizing"
  | "translating"
  | "generating_subtitle"
  | "burning_subtitle"
  | "completed"
  | "partial"
  | "no_speech"
  | "failed";

export function isRetryableStage(stage: TaskStage | null | undefined) {
  return stage === "partial" || stage === "failed";
}

export function isTerminalStage(stage: TaskStage | null | undefined) {
  return stage === "completed" || stage === "no_speech" || isRetryableStage(stage);
}

export const PIPELINE_STAGES = [
  "downloading", "extracting_audio", "recognizing", "translating", "generating_subtitle", "burning_subtitle",
] as const satisfies readonly TaskStage[];

export const STAGE_LABELS: Record<TaskStage, string> = {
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

export interface TaskProgress {
  task_id: string;
  stage: TaskStage;
  progress: number;
  message: string;
}

export interface TaskSummary extends TaskProgress {
  created_at?: number;
  url?: string;
  target_language?: string;
  translate_subtitles?: boolean;
  has_video: boolean;
  has_burned_video: boolean;
  has_srt: boolean;
  has_recognized_text: boolean;
  duration: number;
  subtitle_count: number;
}

export interface TaskPage {
  items: TaskSummary[];
  next_cursor: string | null;
}

/** 任务详情：单任务查询返回，额外带字幕内容供编辑器使用 */
export interface TaskDetail extends Omit<TaskSummary, "subtitle_count"> {
  subtitles: SubtitleEntry[];
  subtitle_revision: number;
  issues: TaskIssue[];
  completed_steps: TaskStage[];
}

export interface TaskIssue {
  stage: TaskStage;
  code: string;
  message: string;
  start_seconds?: number | null;
  end_seconds?: number | null;
}

export interface SubtitleEntry {
  index: number;
  start_time: string;
  end_time: string;
  source_text: string;
  translated_text: string;
}

export interface ProcessRequest {
  url: string;
  target_language: string;
  translate_subtitles: boolean;
}
