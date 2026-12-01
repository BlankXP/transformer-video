import { useCallback, useEffect, useRef, useState } from "react";
import type { TaskDetail, ProcessRequest, SubtitleEntry } from "../types";
import { getTaskStatus, saveSubtitle, submitTask } from "../api/client";
import { createTaskRequests, loadTaskDetail } from "./taskRequests";

export default function useTask(onError: (error: unknown) => void) {
  const [taskId, setTaskId] = useState<string | null>(null);
  const [run, setRun] = useState(0);
  const [detail, setDetail] = useState<TaskDetail | null>(null);
  const [loading, setLoading] = useState(false);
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
  }, [selection, details, saves]);

  useEffect(() => () => {
    selection.cancel();
    details.cancel();
    saves.cancel();
  }, [selection, details, saves]);

  const refreshStatus = useCallback(async (id: string) => {
    if (currentTask.current !== id) return;
    const signal = details.begin();
    try {
      await loadTaskDetail(id, signal, getTaskStatus, setDetail);
    } catch (error) {
      if (!signal.aborted) onError(error);
    }
  }, [details, onError]);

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

  const saveSubtitles = useCallback(async (id: string, revision: number, subtitles: SubtitleEntry[]) => {
    if (currentTask.current !== id) return;
    const signal = saves.begin();
    try {
      const result = await saveSubtitle(id, revision, subtitles, signal);
      if (signal.aborted) return;
      await refreshStatus(id);
      if (!signal.aborted) return result;
    } catch (error) {
      if (!signal.aborted) onError(error);
    }
  }, [saves, onError, refreshStatus]);

  const status = detail?.task_id === taskId ? detail : null;
  return { taskId, run, status, loading, startTask, refreshStatus, selectTask, clearTask, saveSubtitles };
}
