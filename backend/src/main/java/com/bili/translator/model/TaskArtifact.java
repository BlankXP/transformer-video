package com.bili.translator.model;

import java.util.function.Function;

public enum TaskArtifact {
    VIDEO("video", "video.mp4", "application/octet-stream", TaskResult::getVideoPath),
    BURNED("burned", "burned.mp4", "application/octet-stream", TaskResult::getBurnedVideoPath),
    SRT("srt", "subtitles.srt", "text/plain;charset=UTF-8", TaskResult::getSrtPath),
    TXT("txt", "recognized.txt", "text/plain;charset=UTF-8", TaskResult::getRecognizedTextPath);

    private final String key;
    private final String filename;
    private final String contentType;
    private final Function<TaskResult, String> recordedPath;

    TaskArtifact(String key, String filename, String contentType, Function<TaskResult, String> recordedPath) {
        this.key = key;
        this.filename = filename;
        this.contentType = contentType;
        this.recordedPath = recordedPath;
    }

    public static TaskArtifact fromKey(String key) {
        for (TaskArtifact kind : values()) {
            if (kind.key.equals(key)) return kind;
        }
        throw new IllegalArgumentException("不支持的下载类型");
    }

    public String filename(String taskId) {
        return taskId + "_" + filename;
    }

    public String contentType() {
        return contentType;
    }

    public String recordedPath(TaskResult result) {
        return result == null ? null : recordedPath.apply(result);
    }
}
