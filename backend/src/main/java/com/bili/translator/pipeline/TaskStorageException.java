package com.bili.translator.pipeline;

public class TaskStorageException extends RuntimeException {
    TaskStorageException(Throwable cause) {
        this("任务状态保存失败，请检查存储或稍后重试", cause);
    }

    TaskStorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
