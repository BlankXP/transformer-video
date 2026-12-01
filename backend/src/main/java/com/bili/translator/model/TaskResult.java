package com.bili.translator.model;

import java.util.List;

public class TaskResult {

    private volatile String videoPath;
    private volatile String srtPath;
    private volatile String recognizedTextPath;
    private volatile String burnedVideoPath;
    private volatile List<SubtitleEntry> subtitles;
    private volatile double duration;
    private String completedSteps;
    private String audioPath;
    private volatile List<TaskIssue> issues = List.of();
    private volatile long subtitleRevision;

    public TaskResult() {}

    public TaskResult(TaskResult source) {
        videoPath = source.videoPath;
        srtPath = source.srtPath;
        recognizedTextPath = source.recognizedTextPath;
        burnedVideoPath = source.burnedVideoPath;
        subtitles = source.subtitles;
        duration = source.duration;
        completedSteps = source.completedSteps;
        audioPath = source.audioPath;
        issues = source.issues;
        subtitleRevision = source.subtitleRevision;
    }

    public List<TaskIssue> getIssues() { return issues == null ? List.of() : issues; }
    public void setIssues(List<TaskIssue> value) { issues = value; }
    public long getSubtitleRevision() { return subtitleRevision; }
    public void setSubtitleRevision(long value) { subtitleRevision = value; }

    public String getVideoPath() {
        return videoPath;
    }

    public void setVideoPath(String videoPath) {
        this.videoPath = videoPath;
    }

    public String getSrtPath() {
        return srtPath;
    }

    public void setSrtPath(String srtPath) {
        this.srtPath = srtPath;
    }

    public String getRecognizedTextPath() {
        return recognizedTextPath;
    }

    public void setRecognizedTextPath(String recognizedTextPath) {
        this.recognizedTextPath = recognizedTextPath;
    }

    public String getBurnedVideoPath() {
        return burnedVideoPath;
    }

    public void setBurnedVideoPath(String burnedVideoPath) {
        this.burnedVideoPath = burnedVideoPath;
    }

    public List<SubtitleEntry> getSubtitles() {
        return subtitles;
    }

    public void setSubtitles(List<SubtitleEntry> subtitles) {
        this.subtitles = subtitles;
    }

    public double getDuration() {
        return duration;
    }

    public void setDuration(double duration) {
        this.duration = duration;
    }

    public String getCompletedSteps() {
        return completedSteps;
    }

    public void setCompletedSteps(String completedSteps) {
        this.completedSteps = completedSteps;
    }

    public String getAudioPath() {
        return audioPath;
    }

    public void setAudioPath(String audioPath) {
        this.audioPath = audioPath;
    }
}
