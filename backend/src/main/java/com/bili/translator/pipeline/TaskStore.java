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
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static com.bili.translator.model.TaskStage.*;
import static com.bili.translator.pipeline.TaskFiles.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.WRITE;

@Component
public class TaskStore {
    private static final Logger log = LoggerFactory.getLogger(TaskStore.class);
    private static final String META_FILE = "task_meta.json";
    private static final String META_BACKUP = "task_meta.json.bak";
    private static final int SCHEMA_VERSION = 1;
    private static final Comparator<HistoryKey> NEWEST_FIRST = Comparator.comparingLong(HistoryKey::createdAt)
            .reversed().thenComparing(HistoryKey::taskId);

    private final FileManager files;
    private final Path root;
    private final ObjectMapper mapper = new ObjectMapper().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();
    private final Map<TaskKey, String> byRequest = new HashMap<>();
    private final NavigableSet<HistoryKey> history = new TreeSet<>(NEWEST_FIRST);

    public TaskStore(AppProperties properties, FileManager files) {
        this.files = files;
        root = Path.of(properties.getTempDir()).toAbsolutePath().normalize();
    }

    @PostConstruct
    synchronized void load() {
        if (!Files.isDirectory(root)) return;
        try (var dirs = Files.list(root)) {
            dirs.filter(files::isTaskDirectory).filter(dir -> !files.deletionPending(dir)).forEach(this::loadDirectory);
        } catch (IOException | java.io.UncheckedIOException e) {
            log.warn("扫描任务目录失败", e);
        }
    }

    private void loadDirectory(Path dir) {
        try {
            restoreDirectory(dir);
        } catch (RuntimeException e) {
            log.warn("无法恢复任务目录: {}", dir.getFileName(), e);
        }
    }

    private void restoreDirectory(Path dir) {
        Path primary = dir.resolve(META_FILE);
        TaskStatus status = read(primary);
        boolean recovered = status == null;
        Path metadata = recovered ? dir.resolve(META_BACKUP) : primary;
        if (recovered) status = read(metadata);
        if (status == null) return;
        try {
            files.adoptTaskDirectory(dir);
        } catch (IOException e) {
            log.warn("无法登记历史任务目录: {}", dir.getFileName(), e);
            return;
        }

        if (status.getCreatedAt() <= 0) {
            try {
                status.setCreatedAt(Files.getLastModifiedTime(metadata).toMillis());
            } catch (IOException e) {
                status.setCreatedAt(System.currentTimeMillis());
            }
            if (status.getCreatedAt() <= 0) status.setCreatedAt(System.currentTimeMillis());
        }
        boolean interrupted = !status.getStage().isTerminal();
        boolean missingMedia = (status.getStage() == COMPLETED || status.getStage() == NO_SPEECH)
                && TaskCheckpoints.hasMissingPublishedMedia(status.getResult(), dir);
        if (interrupted || missingMedia) {
            status.setStage(FAILED);
            status.setMessage(missingMedia ? "任务产物缺失，请重试" : "服务重启，任务中断");
        }
        boolean repaired = !missingMedia && restoreLegacyPartialResult(status);
        insert(status);
        if (interrupted || missingMedia || recovered || repaired || status.getSchemaVersion() < SCHEMA_VERSION) {
            try {
                persist(Snapshot.capture(status), !recovered);
            } catch (TaskStorageException e) {
                log.warn("恢复任务元数据后无法写回: {}", status.getTaskId(), e);
            }
        }
    }

    private boolean restoreLegacyPartialResult(TaskStatus status) {
        TaskResult result = status.getResult();
        if (status.getStage() != COMPLETED || result == null
                || result.getSubtitles() == null || result.getSubtitles().isEmpty()) return false;
        List<TaskIssue> issues = new ArrayList<>();
        if (status.getSchemaVersion() == 0) {
            for (SubtitleEntry entry : result.getSubtitles()) {
                if (hasValue(entry.getSourceText()) && !hasValue(entry.getTranslatedText())) {
                    issues.add(TaskIssue.atStage(TRANSLATING, "translation_incomplete", "第 " + entry.getIndex() + " 条暂无译文"));
                }
            }
        }
        var steps = TaskCheckpoints.recorded(result);
        if (!issues.isEmpty()) {
            steps.removeAll(Set.of(TRANSLATING, GENERATING_SUBTITLE, BURNING_SUBTITLE));
            result.setBurnedVideoPath(null);
        } else if (hasValue(result.getSrtPath()) && !hasValue(result.getBurnedVideoPath())) {
            issues.add(TaskIssue.atStage(BURNING_SUBTITLE, "burn_failed", "字幕可下载，烧录可重试"));
            steps.remove(BURNING_SUBTITLE);
        }
        if (issues.isEmpty()) return false;
        result.setIssues(List.copyOf(issues));
        TaskCheckpoints.writeSteps(result, steps);
        status.setStage(PARTIAL);
        status.setMessage("历史任务仍有未完成阶段，可重试");
        return true;
    }

    private TaskStatus read(Path metadata) {
        if (!Files.isRegularFile(metadata, NOFOLLOW_LINKS)) return null;
        try {
            TaskStatus task = mapper.readValue(metadata.toFile(), TaskStatus.class);
            if (task == null || !metadata.getParent().getFileName().toString().equals(task.getTaskId())
                    || task.getStage() == null) throw new IOException("任务快照缺少有效的任务 ID 或阶段");
            if (task.getSchemaVersion() < 0 || task.getSchemaVersion() > SCHEMA_VERSION) {
                throw new IOException("不支持的任务快照版本");
            }
            TaskResult result = task.getResult();
            if (result != null && (result.getIssues().stream().anyMatch(issue -> issue == null || issue.stage() == null
                    || issue.code() == null || issue.message() == null)
                    || result.getSubtitles() != null && result.getSubtitles().stream().anyMatch(java.util.Objects::isNull))) {
                throw new IOException("任务快照包含无效的字幕或问题记录");
            }
            if (result != null) normalizeArtifactPaths(metadata.getParent(), result);
            return task;
        } catch (IOException e) {
            log.warn("加载任务元数据失败: {}", metadata, e);
            return null;
        }
    }

    private static void normalizeArtifactPaths(Path dir, TaskResult result) {
        result.setVideoPath(artifactName(dir, result.getVideoPath()));
        result.setAudioPath(artifactName(dir, result.getAudioPath()));
        result.setRecognizedTextPath(artifactName(dir, result.getRecognizedTextPath()));
        result.setTranscriptPath(artifactName(dir, result.getTranscriptPath()));
        result.setSrtPath(artifactName(dir, result.getSrtPath()));
        result.setBurnedVideoPath(artifactName(dir, result.getBurnedVideoPath()));
    }

    private void persist(Snapshot snapshot, boolean keepPrevious) {
        Path pending = null;
        Path backup = null;
        try {
            Path dir = files.getTaskDir(snapshot.progress().taskId());
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) throw new IOException("任务目录不存在");
            Path meta = dir.resolve(META_FILE);
            Path previousFile = dir.resolve(META_BACKUP);
            pending = Files.createTempFile(dir, "task_meta-", ".tmp");
            TaskStatus state = snapshot.workingCopy();
            state.setSchemaVersion(SCHEMA_VERSION);
            if (state.getResult() != null) normalizeArtifactPaths(dir, state.getResult());
            mapper.writeValue(pending.toFile(), state);
            force(pending);
            TaskStatus previous = keepPrevious ? read(meta) : null;
            TaskStatus replacedBackup = null;
            if (previous != null) {
                replacedBackup = read(previousFile);
                backup = Files.createTempFile(dir, "task_backup-", ".tmp");
                Files.copy(meta, backup, StandardCopyOption.REPLACE_EXISTING);
                force(backup);
                Files.move(backup, previousFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(pending, meta, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            if (replacedBackup != null) {
                Set<Path> obsolete = versionedArtifacts(dir, replacedBackup.getResult());
                obsolete.removeAll(versionedArtifacts(dir, previous.getResult()));
                obsolete.removeAll(versionedArtifacts(dir, snapshot.result()));
                obsolete.forEach(TaskFiles::deleteTemporary);
            }
            files.invalidateDiskUsage();
        } catch (IOException | RuntimeException e) {
            throw new TaskStorageException(e);
        } finally {
            deleteTemporary(pending);
            deleteTemporary(backup);
        }
    }

    private static void force(Path path) throws IOException {
        try (var channel = FileChannel.open(path, WRITE)) {
            channel.force(true);
        }
    }

    private static Set<Path> versionedArtifacts(Path dir, TaskResult result) {
        Set<Path> paths = new HashSet<>();
        if (result != null) {
            for (String value : new String[]{result.getSrtPath(), result.getBurnedVideoPath(),
                    result.getRecognizedTextPath(), result.getTranscriptPath()}) {
                Path path = resolveArtifact(dir, value);
                if (path != null && path.getFileName().toString().matches(
                        "subtitles-v\\d+\\.srt|video_burned-v\\d+\\.mp4|recognized-v\\d+\\.(txt|json)")) paths.add(path);
            }
        }
        return paths;
    }

    TaskStatus create(String id, ProcessRequest request) {
        var task = new TaskStatus();
        task.setTaskId(id);
        task.setRequest(new ProcessRequest(request));
        task.setStage(DOWNLOADING);
        task.setMessage("任务已创建");
        task.setCreatedAt(System.currentTimeMillis());
        try {
            files.initializeTaskDir(id);
        } catch (IOException e) {
            throw new TaskStorageException(e);
        }
        persist(Snapshot.capture(task), false);
        insert(task);
        return task;
    }

    private synchronized void insert(TaskStatus task) {
        snapshots.put(task.getTaskId(), Snapshot.capture(task));
        history.add(new HistoryKey(task.getCreatedAt(), task.getTaskId()));
        TaskKey key = TaskKey.of(task.getRequest());
        if (key != null) byRequest.put(key, task.getTaskId());
    }

    synchronized String findDuplicate(ProcessRequest request) {
        return byRequest.get(TaskKey.of(request));
    }

    synchronized void remove(String id) {
        Snapshot removed = snapshots.remove(id);
        if (removed == null) return;
        history.remove(new HistoryKey(removed.createdAt(), id));
        byRequest.remove(TaskKey.of(removed.request()), id);
    }

    Set<String> taskIds() {
        return snapshots.keySet();
    }

    List<String> createdBefore(long cutoff) {
        return snapshots.values().stream().filter(snapshot -> snapshot.createdAt() > 0 && snapshot.createdAt() < cutoff)
                .map(snapshot -> snapshot.progress().taskId()).toList();
    }

    TaskStatus workingCopy(String id) {
        Snapshot snapshot = snapshots.get(id);
        return snapshot == null ? null : snapshot.workingCopy();
    }

    void save(TaskStatus task) {
        Snapshot snapshot = Snapshot.capture(task);
        persist(snapshot, true);
        snapshots.replace(task.getTaskId(), snapshot);
    }

    void publishProgress(TaskProgress progress) {
        snapshots.computeIfPresent(progress.taskId(), (id, previous) ->
                new Snapshot(progress, previous.createdAt(), previous.request(), previous.result(), previous.videoKey()));
    }

    public TaskProgress progress(String id) {
        Snapshot snapshot = snapshots.get(id);
        return snapshot == null ? null : snapshot.progress();
    }

    TaskProgress findByUrl(String url) {
        String video = TaskKey.normalizeUrl(url);
        if (video.isEmpty()) return null;
        return snapshots.values().stream().filter(snapshot -> video.equals(snapshot.videoKey()))
                .map(Snapshot::progress).findFirst().orElse(null);
    }

    synchronized TaskPage page(int limit, String cursor) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("每页须包含 1 到 100 项");
        var remaining = cursor == null ? history : history.tailSet(HistoryKey.parse(cursor), false);
        var keys = remaining.stream().limit(limit + 1L).toList();
        var page = keys.stream().limit(limit).map(key -> snapshots.get(key.taskId()).summary()).toList();
        return new TaskPage(page, keys.size() > limit ? keys.get(limit - 1).cursor() : null);
    }

    TaskDetail detail(String id) {
        Snapshot snapshot = snapshots.get(id);
        if (snapshot == null) return null;
        TaskSummary summary = snapshot.summary();
        TaskResult result = snapshot.result();
        List<SubtitleEntry> subtitles = result == null || result.getSubtitles() == null
                ? List.of() : result.getSubtitles().stream().map(entry -> entry == null ? null : new SubtitleEntry(entry)).toList();
        return new TaskDetail(summary.taskId(), summary.stage(), summary.progress(), summary.message(),
                summary.createdAt(), summary.url(), summary.targetLanguage(), summary.translateSubtitles(),
                summary.hasVideo(), summary.hasBurnedVideo(), summary.hasSrt(), summary.hasRecognizedText(),
                summary.duration(), subtitles, result == null ? 0 : result.getSubtitleRevision(),
                result == null ? List.of() : result.getIssues(), List.copyOf(TaskCheckpoints.recorded(result)));
    }

    Path artifact(String id, TaskArtifact kind) {
        Snapshot snapshot = snapshots.get(id);
        return snapshot == null ? null : resolveArtifact(files.getTaskDir(id), kind.recordedPath(snapshot.result()));
    }

    private record HistoryKey(long createdAt, String taskId) {
        String cursor() {
            return createdAt + ":" + taskId;
        }

        static HistoryKey parse(String cursor) {
            try {
                if (cursor.length() > 60) throw new IllegalArgumentException();
                String[] fields = cursor.split(":", 2);
                if (fields.length != 2 || !UUID.fromString(fields[1]).toString().equals(fields[1])) {
                    throw new IllegalArgumentException();
                }
                long createdAt = Long.parseLong(fields[0]);
                if (createdAt <= 0) throw new IllegalArgumentException();
                return new HistoryKey(createdAt, fields[1]);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("无效的历史任务分页游标");
            }
        }
    }

    // 请求和产物只在发布时复制。进度更新复用这些字段，读取方只能获得 DTO 或独立副本。
    private record Snapshot(TaskProgress progress, long createdAt, ProcessRequest request, TaskResult result, String videoKey) {
        static Snapshot capture(TaskStatus task) {
            ProcessRequest request = task.getRequest();
            return new Snapshot(new TaskProgress(task.getTaskId(), task.getStage(), task.getProgress(), task.getMessage()),
                    task.getCreatedAt(), request == null ? null : new ProcessRequest(request),
                    task.getResult() == null ? null : new TaskResult(task.getResult()),
                    request == null ? "" : TaskKey.normalizeUrl(request.getUrl()));
        }

        TaskStatus workingCopy() {
            var task = new TaskStatus();
            task.setTaskId(progress.taskId());
            task.setStage(progress.stage());
            task.setProgress(progress.progress());
            task.setMessage(progress.message());
            task.setCreatedAt(createdAt);
            task.setRequest(request == null ? null : new ProcessRequest(request));
            task.setResult(result == null ? null : new TaskResult(result));
            return task;
        }

        TaskSummary summary() {
            return new TaskSummary(progress.taskId(), progress.stage(), progress.progress(), progress.message(),
                    createdAt, request == null ? null : request.getUrl(), request == null ? null : request.getTargetLanguage(),
                    request != null && request.isTranslateSubtitles(), hasValue(TaskArtifact.VIDEO.recordedPath(result)),
                    hasValue(TaskArtifact.BURNED.recordedPath(result)), hasValue(TaskArtifact.SRT.recordedPath(result)),
                    hasValue(TaskArtifact.TXT.recordedPath(result)), result == null ? 0 : result.getDuration(),
                    result == null || result.getSubtitles() == null ? 0 : result.getSubtitles().size());
        }
    }
}
