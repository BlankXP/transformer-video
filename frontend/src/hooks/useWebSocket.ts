import { useEffect, useState } from "react";
import type { TaskStage } from "../types";
import { isTerminalStage } from "../types";
import { AuthError, getTaskStatus, issueTaskAccess, websocketUrl } from "../api/client";

interface Progress {
  task_id: string;
  stage: TaskStage;
  progress: number;
  message: string;
}

const MAX_RETRIES = 5;
const POLL_INTERVAL_MS = 3000;

export default function useWebSocket(taskId: string | null, run: number, onError: (error: unknown) => void) {
  const [snapshot, setSnapshot] = useState<{ run: number; data: Progress } | null>(null);

  useEffect(() => {
    if (!taskId) return;
    const id = taskId;

    const controller = new AbortController();
    const { signal } = controller;
    let socket: WebSocket | undefined;
    let timer: number | undefined;
    let terminal = false;
    let retries = 0;

    const publish = (data: Progress) => {
      if (signal.aborted || data.task_id !== taskId) return;
      setSnapshot({ run, data });
      terminal = isTerminalStage(data.stage);
    };

    const poll = async () => {
      try {
        publish(await getTaskStatus(taskId, signal));
      } catch (error) {
        if (signal.aborted) return;
        if (error instanceof AuthError) {
          onError(error);
          return;
        }
      }
      if (!signal.aborted && !terminal) timer = window.setTimeout(poll, POLL_INTERVAL_MS);
    };

    const retry = () => {
      if (signal.aborted || terminal) return;
      if (retries >= MAX_RETRIES) {
        void poll();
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
            const data: Progress = JSON.parse(event.data);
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
        if (error instanceof AuthError) {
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
      socket?.close();
    };
  }, [taskId, run, onError]);

  return snapshot?.run === run && snapshot.data.task_id === taskId ? snapshot.data : null;
}
