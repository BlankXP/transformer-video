import { useCallback, useEffect, useRef, useState } from "react";
import type { TaskDetail, ProcessRequest, SubtitleEntry } from "../types";
import { AuthError, HttpError, getTaskStatus, saveSubtitle, submitTask } from "../api/client";
import { createTaskRequests, refreshTaskDetail, saveTaskSubtitles } from "./taskRequests";

export default function useTask(onError: (error: unknown) => void) {
  const [taskId, setTaskId] = useState<string | null>(null);
  const [run, setRun] = useState(0);
  const [detail, setDetail] = useState<TaskDetail | null>(null);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [detailError, setDetailError] = useState<string | null>(null);
  const currentTask = useRef<string | null>(null);
  const [selection] = useState(createTaskRequests);
  const [details] = useState(createTaskRequests);
  const [saves] = useState(createTaskRequests);

  const clearTask = useCallback((expectedId?: string) => {
    if (expectedId && currentTask.current !== expectedId) return;
    selection.cancel();
    details.cancel();
    saves.cancel();
    currentTask.current = null;
    setTaskId(null);
    setDetail(null);
    setLoading(false);
    setSaving(false);
    setDetailError(null);
  }, [selection, details, saves]);

  useEffect(() => () => {
    selection.cancel();
    details.cancel();
    saves.cancel();
  }, [selection, details, saves]);

  const refreshStatus = useCallback(async (id: string, retry = false) => {
    if (currentTask.current !== id) return;
    const signal = details.begin();
    setDetailError(null);
    try {
      await refreshTaskDetail(id, signal, getTaskStatus, setDetail, retry ? [500, 1_500] : [],
        error => !(error instanceof AuthError) && (!(error instanceof HttpError) || error.status >= 500 || error.status === 429));
    } catch (error) {
      if (!signal.aborted) setDetailError(error instanceof Error ? error.message : "任务详情加载失败");
    }
  }, [details]);

  const showTask = useCallback((id: string) => {
    currentTask.current = id;
    setTaskId(id);
    setRun(run => run + 1);
    void refreshStatus(id);
  }, [refreshStatus]);

  const startTask = useCallback(async (request: ProcessRequest) => {
    clearTask();
    const signal = selection.begin();
    setLoading(true);
    try {
      const result = await submitTask(request, signal);
      if (!signal.aborted) showTask(result.task_id);
    } catch (error) {
      if (!signal.aborted) onError(error);
    } finally {
      if (!signal.aborted) setLoading(false);
    }
  }, [clearTask, selection, showTask, onError]);

  const selectTask = useCallback((id: string) => {
    clearTask();
    showTask(id);
  }, [clearTask, showTask]);

  const saveSubtitles = useCallback(async (id: string, revision: number, subtitles: SubtitleEntry[], onSaved: (message: string) => void) => {
    if (currentTask.current !== id) return;
    const signal = saves.begin();
    setSaving(true);
    try {
      const result = await saveTaskSubtitles(id, revision, subtitles, signal, saveSubtitle,
        saved => onSaved(saved.message), onError);
      if (result && !signal.aborted) await refreshStatus(id, true);
    } finally {
      if (!signal.aborted) setSaving(false);
    }
  }, [saves, onError, refreshStatus]);

  const status = detail?.task_id === taskId ? detail : null;
  return { taskId, run, status, loading, saving, detailError, startTask, refreshStatus, selectTask, clearTask, saveSubtitles };
}
