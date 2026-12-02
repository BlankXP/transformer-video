package com.bili.translator.pipeline;

import com.bili.translator.config.AppProperties;
import com.bili.translator.model.ProcessRequest;
import com.bili.translator.model.SubtitleEntry;
import com.bili.translator.model.TaskArtifact;
import com.bili.translator.model.TaskDetail;
import com.bili.translator.model.TaskIssue;
import com.bili.translator.model.TaskPage;
import com.bili.translator.model.TaskProgress;
import com.bili.translator.model.TaskResult;
import com.bili.translator.model.TaskStatus;
import com.bili.translator.model.TaskSummary;
import com.bili.translator.service.FileManager;
import com.bili.translator.service.SubtitleGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import static com.bili.translator.model.TaskStage.*;
import static com.bili.translator.pipeline.TaskFiles.*;

@Service
public class PipelineProcessor {
    private static final Logger log = LoggerFactory.getLogger(PipelineProcessor.class);
    private final Object lifecycleLock = new Object();
    private final Set<String> running = new HashSet<>();

    private final AppProperties properties;
    private final FileManager files;
    private final TaskStore store;
    private final MediaPipeline pipeline;
    private final SubtitleGenerator subtitles;
    private final Executor executor;

    public PipelineProcessor(AppProperties properties, FileManager files, TaskStore store, MediaPipeline pipeline,
                             SubtitleGenerator subtitles, @Qualifier("taskExecutor") Executor executor) {
        this.properties = properties;
        this.files = files;
        this.store = store;
        this.pipeline = pipeline;
        this.subtitles = subtitles;
        this.executor = executor;
    }

    public CreateResult submit(ProcessRequest request) {
        synchronized (lifecycleLock) {
            String existing = store.findDuplicate(request);
            if (existing != null) return new CreateResult(existing, true);
            TaskStatus task = store.create(request);
            launch(task);
            return new CreateResult(task.getTaskId(), false);
        }
    }

    public boolean retry(String taskId) {
        synchronized (lifecycleLock) {
            if (running.contains(taskId)) throw new IllegalStateException("任务已在执行中");
            TaskStatus task = store.workingCopy(taskId);
            if (task == null) return false;
            if (!task.getStage().isRetryable() || task.getRequest() == null) {
                throw new IllegalArgumentException("只能重试保留了请求参数的失败任务");
            }
            task.setStage(DOWNLOADING);
            task.setProgress(0.0);
            task.setMessage("正在重试任务...");
            try {
                store.save(task);
            } catch (TaskStorageException e) {
                pipeline.fail(task, e.getMessage());
                throw e;
            }
            launch(task);
            return true;
        }
    }

    // 调用方持锁。排队期间仍占用该任务，直到工作线程收尾或提交失败。
    private void launch(TaskStatus task) {
        String id = task.getTaskId();
        running.add(id);
        try {
            executor.execute(() -> {
                try {
                    pipeline.run(task);
                } finally {
                    synchronized (lifecycleLock) {
                        running.remove(id);
                    }
                }
            });
        } catch (RuntimeException e) {
            running.remove(id);
            boolean rejected = e instanceof RejectedExecutionException;
            pipeline.fail(task, rejected ? "服务器繁忙，任务未能启动，请稍后重试" : "任务未能启动，请稍后重试");
            if (rejected) throw new TaskRejectedException("任务队列已满，请稍后重试", e);
            throw e;
        }
    }

    public boolean updateSubtitles(String taskId, long revision, List<SubtitleEntry> entries) {
        synchronized (lifecycleLock) {
            TaskStatus task = store.workingCopy(taskId);
            if (task == null || task.getResult() == null || task.getResult().getSubtitles() == null) return false;
            if (running.contains(taskId)) throw new IllegalStateException("任务运行期间无法修改字幕");

            TaskResult result = task.getResult();
            if (revision != result.getSubtitleRevision()) throw new IllegalStateException("字幕已更新，请重新载入后再保存");
            SubtitleGenerator.validateEdit(entries, result.getDuration(), properties.getMaxVideoDuration());
            Path dir = files.getTaskDir(taskId);
            long nextRevision = revision + 1;
            Path srt = dir.resolve("subtitles-v" + nextRevision + ".srt");
            String previousSrt = result.getSrtPath();
            String previousBurn = result.getBurnedVideoPath();

            var steps = TaskCheckpoints.recorded(result);
            steps.remove(BURNING_SUBTITLE);
            TaskCheckpoints.writeSteps(result, steps);
            result.setSubtitles(entries.stream().map(SubtitleEntry::new).toList());
            result.setSubtitleRevision(nextRevision);
            result.setSrtPath(srt.toString());
            result.setBurnedVideoPath(null);
            var issues = new ArrayList<>(result.getIssues().stream()
                    .filter(issue -> issue.stage() != BURNING_SUBTITLE).toList());
            issues.add(TaskIssue.atStage(BURNING_SUBTITLE, "burn_outdated", "字幕已修改，可重试烧录"));
            result.setIssues(List.copyOf(issues));
            task.setStage(PARTIAL);
            task.setProgress(1.0);
            task.setMessage("字幕已保存，视频待重新烧录");
            try {
                files.checkDiskBudget(taskId);
                subtitles.generateSrt(result.getSubtitles(), srt, true);
                files.checkDiskBudget(taskId);
                store.save(task);
            } catch (Exception e) {
                deleteTemporary(srt);
                log.error("字幕写盘失败: task={}, type={}", taskId, e.getClass().getSimpleName());
                throw new TaskStorageException("字幕保存失败，请稍后重试", e);
            }
            removeOldArtifact(dir, previousSrt, srt);
            removeOldArtifact(dir, previousBurn, null);
            return true;
        }
    }

    public boolean deleteTask(String taskId) {
        synchronized (lifecycleLock) {
            if (running.contains(taskId)) throw new IllegalStateException("任务正在处理中，请等待完成后再删除");
            if (store.progress(taskId) == null) return false;
            try {
                files.markForDeletion(taskId);
            } catch (IOException e) {
                throw new TaskStorageException("无法记录任务删除，请稍后重试", e);
            }
            store.remove(taskId);
            try {
                files.finishDeletion(files.getTaskDir(taskId));
            } catch (IOException e) {
                log.warn("任务文件待重新清理: {}", taskId, e);
                throw new TaskStorageException("任务已移出列表，剩余文件将重试清理", e);
            }
            return true;
        }
    }

    @Scheduled(fixedDelay = 3600_000L, initialDelay = 600_000L)
    public void cleanupExpiredTasks() {
        int retentionHours = Math.max(1, properties.getTaskRetentionHours());
        long cutoff = System.currentTimeMillis() - retentionHours * 3600_000L;
        for (String id : store.createdBefore(cutoff)) {
            try {
                if (deleteTask(id)) log.info("已清理过期任务: {}", id);
            } catch (TaskStorageException e) {
                log.warn("任务清理待重试: {}", id, e);
            } catch (IllegalStateException e) {
                log.debug("任务在清理时正在运行，跳过: {}", id);
            }
        }
        synchronized (lifecycleLock) {
            files.cleanupOrphanDirs(store.taskIds(), retentionHours);
        }
    }

    public TaskProgress progress(String taskId) { return store.progress(taskId); }
    public TaskProgress findByUrl(String url) { return store.findByUrl(url); }
    public TaskDetail detail(String taskId) { return store.detail(taskId); }
    public List<TaskSummary> listSummaries() { return store.summaries(); }
    public TaskPage listPage(int limit, String cursor) { return store.page(limit, cursor); }
    public Path artifact(String taskId, TaskArtifact kind) { return store.artifact(taskId, kind); }

    public record CreateResult(String taskId, boolean alreadyExists) {}

    public static class TaskRejectedException extends RuntimeException {
        TaskRejectedException(String message, Throwable cause) { super(message, cause); }
    }
}
