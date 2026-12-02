package com.bili.translator.model;

public record TaskProgress(String taskId, TaskStage stage, double progress, String message) {}
