package com.bili.translator.model;

public record TaskIssue(TaskStage stage, String code, String message, Double startSeconds, Double endSeconds) {
    public static TaskIssue atStage(TaskStage stage, String code, String message) {
        return new TaskIssue(stage, code, message, null, null);
    }
}
