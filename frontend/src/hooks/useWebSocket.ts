import { useEffect, useState } from "react";
import type { TaskProgress } from "../types";
import { isTerminalStage } from "../types";
import { AuthError, HttpError, getTaskProgress, issueTaskAccess, websocketUrl } from "../api/client";
import { startPolling } from "./polling";

const MAX_RETRIES = 5;
const POLL_INTERVAL_MS = 3000;

export default function useWebSocket(taskId: string | null, run: number, onError: (error: unknown) => void) {
  const [snapshot, setSnapshot] = useState<{ run: number; data: TaskProgress } | null>(null);

  useEffect(() => {
    if (!taskId) return;
    const id = taskId;

    const controller = new AbortController();
    const { signal } = controller;
    let socket: WebSocket | undefined;
    let timer: number | undefined;
    let fallback: ReturnType<typeof startPolling> | undefined;
    let terminal = false;
    let retries = 0;

    const publish = (data: TaskProgress) => {
      if (signal.aborted || data.task_id !== taskId) return;
      setSnapshot({ run, data });
      terminal = isTerminalStage(data.stage);
    };

    const poll = async (pollSignal: AbortSignal) => {
      try {
        publish(await getTaskProgress(id, pollSignal));
      } catch (error) {
        if (pollSignal.aborted) return false;
        if (error instanceof AuthError || error instanceof HttpError && error.status === 404) {
          onError(error);
          return false;
        }
      }
      return !terminal;
    };

    const retry = () => {
      if (signal.aborted || terminal) return;
      if (retries >= MAX_RETRIES) {
        fallback ??= startPolling(poll, POLL_INTERVAL_MS);
        return;
      }
      const delay = Math.min(1000 * 2 ** retries, 15000);
      retries += 1;
      timer = window.setTimeout(connect, delay);
    };

    async function connect() {
      try {
        const { ticket } = await issueTaskAccess(id, "progress", signal);
        if (signal.aborted) return;
        const connection = new WebSocket(websocketUrl(id, ticket));
        socket = connection;
        connection.onmessage = (event) => {
          try {
            const data: TaskProgress = JSON.parse(event.data);
            if (data.task_id !== taskId || signal.aborted) return;
            retries = 0;
            publish(data);
            if (terminal) connection.close();
          } catch {
            // 下次有效的进度消息会继续更新。
          }
        };
        connection.onclose = retry;
      } catch (error) {
        if (signal.aborted) return;
        if (error instanceof AuthError || error instanceof HttpError && error.status === 404) {
          onError(error);
          return;
        }
        retry();
      }
    }

    void connect();
    return () => {
      controller.abort();
      window.clearTimeout(timer);
      fallback?.stop();
      socket?.close();
    };
  }, [taskId, run, onError]);

  return snapshot?.run === run && snapshot.data.task_id === taskId ? snapshot.data : null;
}
