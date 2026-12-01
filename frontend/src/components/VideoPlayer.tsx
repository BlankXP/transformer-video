import { useEffect, useRef, useState } from "react";
import { API_BASE_URL, issueTaskAccess } from "../api/client";

interface Props {
  taskId: string | null;
  onError: (error: unknown) => void;
}

function VideoPlayer({ taskId, onError }: Props) {
  const [request, setRequest] = useState(0);
  const [source, setSource] = useState<{ url: string; request: number; expiresAt: number } | null>(null);
  const [failedRequest, setFailedRequest] = useState<number | null>(null);
  const resume = useRef<{ time: number; playing: boolean } | null>(null);

  useEffect(() => {
    if (!taskId) return;

    const controller = new AbortController();
    issueTaskAccess(taskId, "preview", controller.signal).then(({ ticket, expires_in }) => {
      if (controller.signal.aborted) return;
      const url = new URL(API_BASE_URL + "/api/video/" + taskId + "/stream", window.location.href);
      url.searchParams.set("ticket", ticket);
      setSource({ url: url.toString(), request, expiresAt: Date.now() + expires_in * 1000 });
    }).catch(error => {
      if (controller.signal.aborted) return;
      setFailedRequest(request);
      onError(error);
    });
    return () => controller.abort();
  }, [taskId, request, onError]);

  if (!taskId || !source || source.request !== request || failedRequest === request) {
    return (
      <div className="bg-white rounded-xl shadow-sm border border-gray-200 p-6">
        <div className="aspect-video bg-gray-100 rounded-lg flex items-center justify-center">
          {failedRequest === request && taskId ? (
            <button type="button" className="text-blue-600" onClick={() => setRequest(value => value + 1)}>
              重新加载视频
            </button>
          ) : (
            <p className="text-gray-500">{taskId ? "正在加载视频..." : "等待视频..."}</p>
          )}
        </div>
      </div>
    );
  }

  return (
    <div className="bg-white rounded-xl shadow-sm border border-gray-200 p-4">
      <video
        key={source.url}
        src={source.url}
        controls
        playsInline
        preload="metadata"
        onError={event => {
          const video = event.currentTarget;
          resume.current = { time: video.currentTime, playing: !video.paused };
          if (Date.now() >= source.expiresAt - 5000) {
            setRequest(value => value + 1);
          } else {
            setFailedRequest(request);
          }
        }}
        onLoadedMetadata={event => {
          const last = resume.current;
          if (!last) return;
          resume.current = null;
          const video = event.currentTarget;
          video.currentTime = last.time;
          if (last.playing) void video.play().catch(() => {});
        }}
        className="w-full rounded-lg"
      />
    </div>
  );
}

export default VideoPlayer;
