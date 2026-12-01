import { useState, useEffect, useCallback, useSyncExternalStore } from "react";
import VideoInput from "./components/VideoInput";
import ProgressPanel from "./components/ProgressPanel";
import SubtitleEditor from "./components/SubtitleEditor";
import VideoPlayer from "./components/VideoPlayer";
import DownloadPanel from "./components/DownloadPanel";
import TaskHistoryPanel from "./components/TaskHistoryPanel";
import LoginPage from "./components/LoginPage";
import useTask from "./hooks/useTask";
import useWebSocket from "./hooks/useWebSocket";
import {
  login,
  getToken,
  setToken,
  removeToken,
  subscribeToSession,
} from "./api/client";
import type { SubtitleEntry, ProcessRequest } from "./types";
import { isTerminalStage } from "./types";

interface Toast {
  text: string;
  type: "ok" | "error";
}

function App() {
  const authenticated = useSyncExternalStore(subscribeToSession, getToken) !== null;
  const [showLogin, setShowLogin] = useState(false);
  const [authLoading, setAuthLoading] = useState(false);
  const [authError, setAuthError] = useState<string | null>(null);
  const [username, setUsername] = useState<string>("");
  const [selectedUrl, setSelectedUrl] = useState<string>("");
  const [toast, setToast] = useState<Toast | null>(null);

  const reportError = useCallback((error: unknown) => {
    setToast({ text: error instanceof Error ? error.message : "操作失败", type: "error" });
  }, []);
  const { taskId, run, status, loading, startTask, refreshStatus, selectTask, clearTask, saveSubtitles } = useTask(reportError);
  const live = useWebSocket(authenticated ? taskId : null, run, reportError);
  const liveStage = live?.stage;
  const processingIssues = status?.issues ?? [];
  const shownProgress = isTerminalStage(status?.stage) ? status : live ?? status;
  useEffect(() => subscribeToSession(() => clearTask()), [clearTask]);

  useEffect(() => {
    if (isTerminalStage(liveStage) && taskId && liveStage !== status?.stage) {
      void refreshStatus(taskId);
    }
  }, [liveStage, status?.stage, taskId, refreshStatus]);

  useEffect(() => {
    if (!toast) return;
    const timer = window.setTimeout(() => setToast(null), 3500);
    return () => window.clearTimeout(timer);
  }, [toast]);

  const handleLogin = async (user: string, pass: string) => {
    setAuthLoading(true);
    setAuthError(null);
    try {
      const result = await login(user, pass);
      clearTask();
      setToken(result.token);
      setUsername(result.username);
      setShowLogin(false);
    } catch (e: unknown) {
      setAuthError(e instanceof Error ? e.message : "登录失败");
    } finally {
      setAuthLoading(false);
    }
  };

  const handleLogout = () => {
    removeToken();
    clearTask();
    setUsername("");
  };

  const handleSubmit = async (request: ProcessRequest) => {
    setSelectedUrl(request.url);
    // 查重与创建在后端一次完成（按 URL + 是否翻译 + 目标语言），
    // 命中已有任务时复用并回填状态，避免前端先查后建的竞态
    await startTask(request);
  };

  const handleSaveSubtitles = async (id: string, revision: number, updatedSubtitles: SubtitleEntry[]) => {
    const result = await saveSubtitles(id, revision, updatedSubtitles);
    if (result) {
      setToast({ text: result.message || "字幕已保存", type: "ok" });
    }
  };

  const toastNode = toast ? (
    <div
      className={`fixed top-4 left-1/2 -translate-x-1/2 z-50 px-4 py-2 rounded-lg text-sm text-white shadow-lg transition ${
        toast.type === "ok" ? "bg-green-600" : "bg-red-600"
      }`}
      role="status"
    >
      {toast.text}
    </div>
  ) : null;

  if (showLogin && !authenticated) {
    return (
      <div className="min-h-screen bg-gray-50">
        {toastNode}
        <div className="max-w-sm mx-auto pt-20">
          <LoginPage onLogin={handleLogin} error={authError} loading={authLoading} />
          <div className="text-center mt-4">
            <button
              onClick={() => { setShowLogin(false); setAuthError(null); }}
              className="text-sm text-gray-500 hover:text-gray-700 transition"
            >
              返回
            </button>
          </div>
        </div>
      </div>
    );
  }

  return (
    <div className="min-h-screen bg-gray-50">
      {toastNode}
      <header className="bg-white shadow-sm border-b border-gray-200">
        <div className="max-w-7xl mx-auto px-4 py-4 flex items-center justify-between">
          <h1 className="text-xl font-semibold text-gray-900">
            B站视频翻译字幕生成器
          </h1>
          <div className="flex items-center gap-3">
            {authenticated ? (
              <>
                <span className="text-sm text-gray-500">{username}</span>
                <button
                  onClick={handleLogout}
                  className="text-sm text-gray-500 hover:text-red-600 transition"
                >
                  退出登录
                </button>
              </>
            ) : (
              <button
                onClick={() => setShowLogin(true)}
                className="px-4 py-1.5 text-sm bg-blue-600 text-white rounded-lg hover:bg-blue-700 transition"
              >
                登录
              </button>
            )}
          </div>
        </div>
      </header>
      <main className="max-w-7xl mx-auto px-4 py-6 space-y-6">
        <VideoInput onSubmit={handleSubmit} loading={loading} authenticated={authenticated} onLoginClick={() => setShowLogin(true)} initialUrl={selectedUrl} />
        <div className="grid grid-cols-1 lg:grid-cols-2 gap-6">
          <ProgressPanel
            stage={authenticated ? shownProgress?.stage ?? null : null}
            progress={shownProgress?.progress ?? 0}
            message={shownProgress?.message ?? ""}
          />
          <VideoPlayer key={authenticated ? taskId : null} taskId={authenticated && status?.has_video ? status.task_id : null} onError={reportError} />
        </div>
        {authenticated && processingIssues.length > 0 && (
          <details className="rounded-xl border border-amber-200 bg-amber-50 p-4 text-sm">
            <summary className="cursor-pointer font-medium">处理记录（{processingIssues.length} 项）</summary>
            <ul className="mt-2 space-y-1">
              {processingIssues.slice(0, 20).map((issue, index) => (
                <li key={index}>
                  {issue.start_seconds != null && issue.end_seconds != null && (
                    <span>{issue.start_seconds.toFixed(1)}–{issue.end_seconds.toFixed(1)} 秒 · </span>
                  )}
                  {issue.message}
                </li>
              ))}
              {processingIssues.length > 20 && <li>另有 {processingIssues.length - 20} 项未展开</li>}
            </ul>
          </details>
        )}
        {authenticated && status && (
          <SubtitleEditor
            key={status.task_id + ":" + run + ":" + status.subtitle_revision}
            subtitles={status.subtitles}
            onSave={subtitles => handleSaveSubtitles(status.task_id, status.subtitle_revision, subtitles)}
            disabled={loading || !isTerminalStage(status.stage)}
          />
        )}
        {authenticated && <DownloadPanel taskId={taskId} task={status} />}
        {authenticated && <TaskHistoryPanel
          authenticated={authenticated}
          onTaskSelect={selectTask}
          onRetry={selectTask}
          onDelete={clearTask}
          onError={reportError}
        />}
      </main>
    </div>
  );
}

export default App;
