package com.bili.translator.pipeline;

import com.bili.translator.config.AppProperties;
import com.bili.translator.model.*;
import com.bili.translator.service.*;
import com.bili.translator.util.VideoUrlValidator;
import com.bili.translator.util.ProcessRunner;
import com.bili.translator.websocket.ProgressWebSocketHandler;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import java.io.BufferedWriter;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Service
public class PipelineProcessor {

    private static final Logger log = LoggerFactory.getLogger(PipelineProcessor.class);
    private static final String COMPLETED_STEPS_SEP = ",";
    private static final String META_FILE = "task_meta.json";
    private static final String META_BACKUP = "task_meta.json.bak";
    private static final Pattern BILI_VIDEO = Pattern.compile("^/video/((?i:BV)[A-Za-z0-9]{10}|(?i:av)\\d+)/?$");
    private static final Pattern YOUTUBE_ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    private static final List<String> PIPELINE_STEPS = List.of("downloading", "extracting_audio", "recognizing",
            "translating", "generating_subtitle", "burning_subtitle");

    private final ConcurrentHashMap<String, TaskStatus> tasks = new ConcurrentHashMap<>();
    /** 任务键（URL + 是否翻译 + 目标语言）-> taskId，用于原子查重 */
    private final ConcurrentHashMap<String, String> taskKeyIndex = new ConcurrentHashMap<>();
    /** 正在执行的 taskId，删除时用于拒绝 */
    private final Set<String> runningTasks = ConcurrentHashMap.newKeySet();
    private final Object lifecycleLock = new Object();
    private final ObjectMapper objectMapper = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    private final AppProperties appProperties;
    private final FileManager fileManager;
    private final VideoDownloader videoDownloader;
    private final AudioExtractor audioExtractor;
    private final SpeechRecognitionService speechRecognitionService;
    private final TranslatorService translatorService;
    private final SubtitleGenerator subtitleGenerator;
    private final SubtitleBurner subtitleBurner;
    private final ProgressWebSocketHandler webSocketHandler;
    private final Executor taskExecutor;

    public PipelineProcessor(AppProperties appProperties, FileManager fileManager,
                              VideoDownloader videoDownloader, AudioExtractor audioExtractor,
                              SpeechRecognitionService speechRecognitionService,
                              TranslatorService translatorService,
                              SubtitleGenerator subtitleGenerator,
                              SubtitleBurner subtitleBurner,
                              ProgressWebSocketHandler webSocketHandler,
                              @Qualifier("taskExecutor") Executor taskExecutor) {
        this.appProperties = appProperties;
        this.fileManager = fileManager;
        this.videoDownloader = videoDownloader;
        this.audioExtractor = audioExtractor;
        this.speechRecognitionService = speechRecognitionService;
        this.translatorService = translatorService;
        this.subtitleGenerator = subtitleGenerator;
        this.subtitleBurner = subtitleBurner;
        this.webSocketHandler = webSocketHandler;
        this.taskExecutor = taskExecutor;
    }

    @PostConstruct
    public void init() {
        loadPersistedTasks();
    }

    private void loadPersistedTasks() {
        Path tempDir = Path.of(appProperties.getTempDir()).toAbsolutePath().normalize();
        if (!Files.exists(tempDir)) return;

        try (var dirs = Files.list(tempDir)) {
            dirs.filter(fileManager::isTaskDirectory).filter(dir -> !fileManager.deletionPending(dir)).forEach(dir -> {
                Path metadata = dir.resolve(META_FILE);
                TaskStatus status = readSnapshot(metadata);
                boolean recovered = false;
                if (status == null) {
                    metadata = dir.resolve(META_BACKUP);
                    status = readSnapshot(metadata);
                    recovered = status != null;
                }
                if (status == null) return;
                try {
                    fileManager.adoptTaskDirectory(dir);
                } catch (IOException e) {
                    log.warn("无法登记历史任务目录: {}", dir.getFileName(), e);
                    return;
                }
                if (status.getCreatedAt() <= 0) {
                    long fallback = lastModifiedMillis(metadata);
                    status.setCreatedAt(fallback > 0 ? fallback : System.currentTimeMillis());
                }
                boolean completed = "completed".equals(status.getStage()) || "no_speech".equals(status.getStage());
                boolean interrupted = !completed && !"failed".equals(status.getStage()) && !"partial".equals(status.getStage());
                boolean missingMedia = completed && hasMissingPublishedMedia(status.getResult(), dir);
                if (interrupted || missingMedia) {
                    status.setStage("failed");
                    status.setMessage(missingMedia ? "任务产物缺失，请重试" : "服务重启，任务中断");
                }
                boolean repairedResult = !missingMedia && restoreLegacyPartialResult(status);
                registerTask(status);
                if (interrupted || missingMedia || recovered || repairedResult) {
                    try {
                        persistTask(status, !recovered);
                    } catch (TaskStorageException e) {
                        log.warn("恢复任务元数据后无法写回: {}", status.getTaskId(), e);
                    }
                }
            });
        } catch (Exception e) {
            log.warn("扫描任务目录失败", e);
        }
    }

    private boolean restoreLegacyPartialResult(TaskStatus status) {
        TaskResult result = status.getResult();
        if (!"completed".equals(status.getStage()) || result == null
                || result.getSubtitles() == null || result.getSubtitles().isEmpty()) return false;
        List<TaskIssue> issues = new ArrayList<>();
        for (SubtitleEntry entry : result.getSubtitles()) {
            if (entry != null && hasPath(entry.getSourceText()) && !hasPath(entry.getTranslatedText())) {
                issues.add(TaskIssue.atStage("translating", "translation_incomplete", "第 " + entry.getIndex() + " 条暂无译文"));
            }
        }
        Set<String> steps = result.getCompletedSteps() == null ? new HashSet<>()
                : new HashSet<>(Arrays.asList(result.getCompletedSteps().split(COMPLETED_STEPS_SEP)));
        if (!issues.isEmpty()) {
            steps.removeAll(List.of("translating", "generating_subtitle", "burning_subtitle"));
            result.setBurnedVideoPath(null);
        } else if (hasPath(result.getSrtPath()) && !hasPath(result.getBurnedVideoPath())) {
            issues.add(TaskIssue.atStage("burning_subtitle", "burn_failed", "字幕可下载，烧录可重试"));
            steps.remove("burning_subtitle");
        }
        if (issues.isEmpty()) return false;
        result.setIssues(List.copyOf(issues));
        result.setCompletedSteps(String.join(COMPLETED_STEPS_SEP, steps));
        status.setStage("partial");
        status.setMessage("历史任务仍有未完成阶段，可重试");
        return true;
    }

    private TaskStatus readSnapshot(Path metadata) {
        if (!Files.isRegularFile(metadata, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            TaskStatus status = objectMapper.readValue(metadata.toFile(), TaskStatus.class);
            if (status == null || !metadata.getParent().getFileName().toString().equals(status.getTaskId())
                    || status.getStage() == null) {
                throw new IOException("任务快照缺少有效的任务 ID 或阶段");
            }
            return status;
        } catch (IOException e) {
            log.warn("加载任务元数据失败: {}", metadata, e);
            return null;
        }
    }

    private static long lastModifiedMillis(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (Exception e) {
            return 0;
        }
    }

    private void persistTask(TaskStatus status, boolean keepPrevious) {
        Path pending = null;
        Path backup = null;
        try {
            Path taskDir = fileManager.getTaskDir(status.getTaskId());
            if (!Files.isDirectory(taskDir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("任务目录不存在");
            }
            Path metaFile = taskDir.resolve(META_FILE);
            pending = Files.createTempFile(taskDir, "task_meta-", ".tmp");
            objectMapper.writeValue(pending.toFile(), status);
            if (keepPrevious && Files.isRegularFile(metaFile)) {
                backup = Files.createTempFile(taskDir, "task_backup-", ".tmp");
                Files.copy(metaFile, backup, StandardCopyOption.REPLACE_EXISTING);
                Files.move(backup, taskDir.resolve(META_BACKUP), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(pending, metaFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            throw new TaskStorageException(e);
        } finally {
            deleteTemporarySnapshot(pending);
            deleteTemporarySnapshot(backup);
        }
    }

    private void deleteTemporarySnapshot(Path pending) {
        if (pending == null) return;
        try {
            Files.deleteIfExists(pending);
        } catch (IOException e) {
            log.warn("清理临时任务快照失败: {}", pending, e);
        }
    }

    public static class TaskStorageException extends RuntimeException {
        public TaskStorageException(Throwable cause) {
            this("任务状态保存失败，请检查存储或稍后重试", cause);
        }

        private TaskStorageException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private void registerTask(TaskStatus status) {
        tasks.put(status.getTaskId(), status);
        String key = buildTaskKey(status.getRequest());
        if (key != null) {
            taskKeyIndex.put(key, status.getTaskId());
        }
    }

    private TaskStatus createTask(ProcessRequest request) {
        String taskId = UUID.randomUUID().toString();
        TaskStatus status = new TaskStatus();
        status.setTaskId(taskId);
        status.setStage("downloading");
        status.setProgress(0.0);
        status.setMessage("任务已创建");
        status.setRequest(request);
        status.setCreatedAt(System.currentTimeMillis());
        try {
            fileManager.initializeTaskDir(taskId);
        } catch (IOException e) {
            throw new TaskStorageException(e);
        }
        persistTask(status, false);
        registerTask(status);
        return status;
    }

    /**
     * 原子地「查重 + 创建」。
     *
     * <p>任务键包含是否翻译与目标语言，避免「先仅下载、后请求翻译」或换目标语言时复用旧任务；
     * 查重与创建在同一把锁内完成，并发提交不会产生重复任务。
     */
    public CreateResult submit(ProcessRequest request) {
        synchronized (lifecycleLock) {
            String key = buildTaskKey(request);
            if (key != null) {
                String existingId = taskKeyIndex.get(key);
                if (existingId != null) {
                    TaskStatus existing = tasks.get(existingId);
                    if (existing != null) {
                        return new CreateResult(existingId, true);
                    }
                    // 索引悬挂（任务已被删除），清理后重新创建
                    taskKeyIndex.remove(key, existingId);
                }
            }
            TaskStatus status = createTask(request);
            launch(status);
            return new CreateResult(status.getTaskId(), false);
        }
    }

    /**
     * 任务键：归一化 URL + 是否翻译 + 目标语言。
     */
    private String buildTaskKey(ProcessRequest request) {
        if (request == null) {
            return null;
        }
        String url = normalizeUrl(request.getUrl());
        if (url.isEmpty()) {
            return null;
        }
        if (!request.isTranslateSubtitles()) {
            return url + "|download|-";
        }
        String lang = request.getTargetLanguage();
        return url + "|translate|" + (lang == null || lang.isBlank() ? "auto" : lang.strip().toLowerCase(Locale.ROOT));
    }

    public record CreateResult(String taskId, boolean alreadyExists) {
    }

    public TaskStatus getTaskStatus(String taskId) {
        return tasks.get(taskId);
    }

    public TaskResult getTaskResult(String taskId) {
        TaskStatus status = tasks.get(taskId);
        return status != null ? status.getResult() : null;
    }

    /** 任务列表：只回摘要，不带字幕与服务器路径 */
    public List<TaskSummary> listSummaries() {
        return tasks.values().stream()
                .map(PipelineProcessor::toSummary)
                .sorted(Comparator.comparingLong(TaskSummary::createdAt).reversed())
                .toList();
    }

    /** 任务详情：摘要 + 字幕内容（前端编辑器需要） */
    public TaskDetail toDetail(TaskStatus status) {
        TaskSummary summary = toSummary(status);
        TaskResult result = status.getResult();
        List<SubtitleEntry> subtitles = result != null && result.getSubtitles() != null
                ? result.getSubtitles()
                : List.of();
        return new TaskDetail(
                summary.taskId(), summary.stage(), summary.progress(), summary.message(),
                summary.createdAt(), summary.url(), summary.targetLanguage(), summary.translateSubtitles(),
                summary.hasVideo(), summary.hasBurnedVideo(), summary.hasSrt(), summary.hasRecognizedText(),
                summary.duration(), subtitles, result == null ? 0 : result.getSubtitleRevision(),
                result == null ? List.of() : result.getIssues());
    }

    private static TaskSummary toSummary(TaskStatus status) {
        TaskResult result = status.getResult();
        ProcessRequest request = status.getRequest();
        List<SubtitleEntry> subtitles = result != null ? result.getSubtitles() : null;
        return new TaskSummary(
                status.getTaskId(),
                status.getStage(),
                status.getProgress(),
                status.getMessage(),
                status.getCreatedAt(),
                request != null ? request.getUrl() : null,
                request != null ? request.getTargetLanguage() : null,
                request != null && request.isTranslateSubtitles(),
                hasPath(result != null ? result.getVideoPath() : null),
                hasPath(result != null ? result.getBurnedVideoPath() : null),
                hasPath(result != null ? result.getSrtPath() : null),
                hasPath(result != null ? result.getRecognizedTextPath() : null),
                result != null ? result.getDuration() : 0,
                subtitles != null ? subtitles.size() : 0);
    }

    /**
     * 只判断路径是否被记录过，不 stat 磁盘——列表接口里每个任务 4 次 IO 不值得；
     * 文件若被外部删除，下载端点会自然返回 404。
     */
    private static boolean hasPath(String path) {
        return path != null && !path.isBlank();
    }

    public TaskStatus findByUrl(String url) {
        String normalized = normalizeUrl(url);
        for (TaskStatus status : tasks.values()) {
            if (status.getRequest() != null) {
                String existingNormalized = normalizeUrl(status.getRequest().getUrl());
                if (normalized.equals(existingNormalized)) {
                    return status;
                }
            }
        }
        return null;
    }

    static String normalizeUrl(String url) {
        if (url == null || url.isBlank()) return "";
        URI uri;
        try {
            uri = URI.create(VideoUrlValidator.validateAndNormalize(url));
        } catch (IllegalArgumentException e) {
            return "";
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        String path = uri.getPath();
        if ((host.equals("bilibili.com") || host.endsWith(".bilibili.com")) && uri.getPort() < 0) {
            var match = BILI_VIDEO.matcher(path);
            if (match.matches()) {
                String id = match.group(1);
                String page = queryValue(uri, "p");
                String part = page == null ? "1" : page;
                return "bilibili:" + id.substring(0, 2).toLowerCase(Locale.ROOT) + id.substring(2) + ":" + part;
            }
        }
        if (uri.getPort() < 0 && queryValue(uri, "list") == null) {
            String id = null;
            if (host.equals("youtu.be") && path.startsWith("/")) {
                id = path.substring(1).replaceFirst("/$", "");
            } else if (host.equals("youtube.com") || host.endsWith(".youtube.com")) {
                if (path.equals("/watch")) {
                    id = queryValue(uri, "v");
                } else if (path.matches("/(shorts|live|embed)/[^/]+/?")) {
                    id = path.split("/")[2];
                }
            }
            if (id != null && YOUTUBE_ID.matcher(id).matches()) {
                return "youtube:" + id;
            }
        }
        return uri.toASCIIString().split("#", 2)[0];
    }

    private static String queryValue(URI uri, String name) {
        String query = uri.getRawQuery();
        if (query == null) return null;
        for (String field : query.split("&")) {
            String[] parts = field.split("=", 2);
            if (URLDecoder.decode(parts[0], StandardCharsets.UTF_8).equals(name)) {
                return parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
            }
        }
        return null;
    }

    private void notifyProgress(String taskId, String stage, float progress, String message) {
        TaskStatus status = tasks.get(taskId);
        if (status != null) {
            status.setStage(stage);
            status.setProgress(progress);
            status.setMessage(message);
        }

        webSocketHandler.sendProgress(taskId, stage, progress, message);
    }

    private Set<String> getCompletedSteps(String taskId) {
        TaskStatus status = tasks.get(taskId);
        if (status == null || status.getResult() == null) {
            return new HashSet<>();
        }
        String steps = status.getResult().getCompletedSteps();
        return steps == null || steps.isBlank()
                ? new HashSet<>()
                : new HashSet<>(Arrays.asList(steps.split(COMPLETED_STEPS_SEP)));
    }

    private void markStepCompleted(String taskId, String step) {
        TaskStatus status = tasks.get(taskId);
        if (status == null) return;
        if (status.getResult() == null) {
            status.setResult(new TaskResult());
        }
        Set<String> steps = getCompletedSteps(taskId);
        steps.add(step);
        status.getResult().setCompletedSteps(String.join(COMPLETED_STEPS_SEP, steps));
        persistTask(status, true);
    }

    public boolean retry(String taskId) {
        synchronized (lifecycleLock) {
            TaskStatus status = tasks.get(taskId);
            if (status == null) return false;
            if (runningTasks.contains(taskId)) {
                throw new IllegalStateException("任务已在执行中");
            }
            if (!Set.of("failed", "partial").contains(status.getStage()) || status.getRequest() == null) {
                throw new IllegalArgumentException("只能重试保留了请求参数的失败任务");
            }
            status.setStage("downloading");
            status.setProgress(0.0);
            status.setMessage("正在重试任务...");
            try {
                persistTask(status, true);
            } catch (TaskStorageException e) {
                failTask(status, e.getMessage());
                throw e;
            }
            launch(status);
            return true;
        }
    }

    // 调用方持有 lifecycleLock，排队期间任务也属于在执行状态。
    private void launch(TaskStatus status) {
        String taskId = status.getTaskId();
        runningTasks.add(taskId);
        try {
            taskExecutor.execute(() -> {
                try {
                    ProcessRunner.withinResourceBudget(() -> fileManager.checkDiskBudget(taskId),
                            () -> runPipeline(taskId, status.getRequest()));
                } finally {
                    synchronized (lifecycleLock) {
                        runningTasks.remove(taskId);
                    }
                }
            });
        } catch (RuntimeException e) {
            runningTasks.remove(taskId); // 持锁，状态回滚完成前不能重试或删除
            boolean rejected = e instanceof org.springframework.core.task.TaskRejectedException
                    || e instanceof RejectedExecutionException;
            failTask(status, rejected ? "服务器繁忙，任务未能启动，请稍后重试" : "任务未能启动，请稍后重试");
            if (rejected) {
                throw new TaskRejectedException("任务队列已满，请稍后重试", e);
            }
            throw e;
        }
    }

    /**
     * 线程池拒绝接收任务（队列已满）。
     *
     * <p>抛出前任务已被回滚为 {@code failed}，因此前端可以直接重试，不会停在 downloading。
     */
    public static class TaskRejectedException extends RuntimeException {
        public TaskRejectedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private void failTask(TaskStatus status, String message) {
        notifyProgress(status.getTaskId(), "failed", 0.0f, message);
        try {
            persistTask(status, true);
        } catch (TaskStorageException e) {
            log.error("保存失败状态失败: {}", status.getTaskId(), e);
        }
    }

    /**
     * 取任务状态并确保 result 已初始化。
     *
     * <p>流水线运行期间任务可能被删除（或服务重启后未加载），此时返回 null，
     * 调用方应立即结束本次执行，避免 NPE 被外层 catch 吞成一条 error 日志。
     */
    private TaskStatus taskWithResult(String taskId) {
        TaskStatus status = tasks.get(taskId);
        if (status == null) {
            log.info("任务已不存在，终止流水线: {}", taskId);
            return null;
        }
        if (status.getResult() == null) {
            status.setResult(new TaskResult());
        }
        return status;
    }

    private void runPipeline(String taskId, ProcessRequest request) {
        TaskStatus task = tasks.get(taskId);
        try {
            Path taskDir = fileManager.createTaskDir(taskId);
            fileManager.checkDiskBudget(taskId);
            Path videoPath = taskDir.resolve("video.mp4");
            Path audioPath = taskDir.resolve("audio.wav");
            Path recognizedTextPath = taskDir.resolve("recognized.txt");
            Path recognizedJsonPath = taskDir.resolve("recognized.json");
            Set<String> completed = validateCheckpoints(task, taskDir);

            if (!completed.contains("downloading")) {
                notifyProgress(taskId, "downloading", 0.0f, "开始下载视频");
                if (Files.isRegularFile(videoPath) && Files.size(videoPath) == 0) Files.delete(videoPath);
                Path downloadedPath = videoDownloader.download(request.getUrl(), taskDir,
                    (p, m) -> notifyProgress(taskId, "downloading", p * (request.isTranslateSubtitles() ? 0.25f : 0.95f), m));
                if (!downloadedPath.equals(videoPath)) {
                    Files.move(downloadedPath, videoPath, StandardCopyOption.REPLACE_EXISTING);
                }
                if (!isNonemptyFile(videoPath)) throw new IOException("下载结果缺失或为空");
                notifyProgress(taskId, "downloading", request.isTranslateSubtitles() ? 0.25f : 0.95f, "视频下载完成");

                TaskStatus status = taskWithResult(taskId);
                if (status == null) return;
                status.getResult().setVideoPath(videoPath.toString());
                markStepCompleted(taskId, "downloading");
            }

            if (!request.isTranslateSubtitles()) {
                if (taskWithResult(taskId) == null) return;
                finishTask(task, "completed", "视频下载完成");
                return;
            }

            if (!completed.contains("extracting_audio")) {
                notifyProgress(taskId, "extracting_audio", 0.25f, "开始提取音频");
                try (var artifacts = Files.list(taskDir)) {
                    for (Path cache : artifacts.filter(path -> path.getFileName().toString().matches("asr-0x.*\\.json")).toList()) {
                        Files.deleteIfExists(cache);
                    }
                }
                audioExtractor.extract(videoPath, audioPath);
                notifyProgress(taskId, "extracting_audio", 0.30f, "音频提取完成");

                TaskStatus status = taskWithResult(taskId);
                if (status == null) return;
                status.getResult().setAudioPath(audioPath.toString());
                try {
                    status.getResult().setDuration(audioExtractor.getDuration(audioPath));
                } catch (FileManager.DiskBudgetExceeded | InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    log.warn("获取音频时长失败: task={}, type={}", taskId, e.getClass().getSimpleName());
                }
                markStepCompleted(taskId, "extracting_audio");
            }

            List<TaskIssue> issues = new ArrayList<>();
            TaskResult result = task.getResult();
            List<SpeechRecognitionService.RecognizedItem> recognized = null;

            if (!completed.contains("recognizing")) {
                notifyProgress(taskId, "recognizing", 0.30f, "开始语音识别");
                var report = speechRecognitionService.recognize(audioPath,
                        (p, m) -> notifyProgress(taskId, "recognizing", 0.30f + p * 0.35f, m));
                recognized = report.items();
                issues.addAll(report.issues());
                result.setIssues(List.copyOf(issues));

                objectMapper.writeValue(recognizedJsonPath.toFile(), recognized);
                try (BufferedWriter writer = Files.newBufferedWriter(recognizedTextPath)) {
                    for (var item : recognized) {
                        if (item.getText() == null || item.getText().isBlank()) continue;
                        writer.write(item.getText());
                        writer.newLine();
                    }
                }
                fileManager.checkDiskBudget(taskId);
                boolean hasSpeech = recognized.stream().anyMatch(item -> item.getText() != null && !item.getText().isBlank());
                result.setRecognizedTextPath(hasSpeech ? recognizedTextPath.toString() : null);
                if (issues.isEmpty()) markStepCompleted(taskId, "recognizing");
                if (!hasSpeech) {
                    finishTask(task, issues.isEmpty() ? "no_speech" : "partial",
                            issues.isEmpty() ? "未识别到可用语音，原视频可下载" : "语音识别未完成，可重试缺失时段");
                    return;
                }
            }

            if (!completed.contains("translating")) {
                if (recognized == null) recognized = loadRecognizedItems(recognizedJsonPath, recognizedTextPath, audioPath);

                notifyProgress(taskId, "translating", 0.65f, "开始翻译字幕");
                var report = translatorService.translate(recognized, request.getTargetLanguage(), result.getSubtitles(),
                        (p, m) -> notifyProgress(taskId, "translating", 0.65f + p * 0.20f, m));
                issues.addAll(report.issues());
                result.setIssues(List.copyOf(issues));
                List<SubtitleEntry> entries = new ArrayList<>();
                for (var item : report.items()) {
                    if (item.getText() == null || item.getText().isBlank()) continue;
                    SubtitleEntry entry = new SubtitleEntry();
                    entry.setIndex(entries.size() + 1);
                    entry.setStartTime(SubtitleGenerator.secondsToSrtTime(item.getStartTime()));
                    entry.setEndTime(SubtitleGenerator.secondsToSrtTime(item.getEndTime()));
                    entry.setSourceText(item.getText());
                    entry.setTranslatedText(item.getTranslatedText());
                    entries.add(entry);
                }
                result.setSubtitles(List.copyOf(entries));
                if (issues.isEmpty()) markStepCompleted(taskId, "translating");
            }

            if (!completed.contains("generating_subtitle")) {
                var subtitles = result.getSubtitles();
                if (subtitles == null || subtitles.isEmpty()) {
                    finishTask(task, "no_speech", "未识别到可用语音，原视频可下载");
                    return;
                }
                notifyProgress(taskId, "generating_subtitle", 0.85f, "生成字幕");
                long revision = result.getSubtitleRevision() + 1;
                Path srt = taskDir.resolve("subtitles-v" + revision + ".srt");
                subtitleGenerator.generateSrt(subtitles, srt, true);
                try {
                    fileManager.checkDiskBudget(taskId);
                } catch (FileManager.DiskBudgetExceeded e) {
                    deleteTemporarySnapshot(srt);
                    throw e;
                }
                String previous = result.getSrtPath();
                result.setSubtitleRevision(revision);
                result.setSrtPath(srt.toString());
                persistTask(task, true);
                removeOldArtifact(taskDir, previous, srt);
                if (issues.isEmpty()) markStepCompleted(taskId, "generating_subtitle");
            }

            if (!issues.isEmpty()) {
                finishTask(task, "partial", "部分识别或翻译未完成，可重试缺失内容");
                return;
            }

            if (!completed.contains("burning_subtitle")) {
                notifyProgress(taskId, "burning_subtitle", 0.90f, "烧录字幕");
                Path srt = resolveTaskArtifact(taskDir, result.getSrtPath());
                Path burned = taskDir.resolve("video_burned-v" + result.getSubtitleRevision() + ".mp4");
                Path pending = Files.createTempFile(taskDir, "burn-", ".mp4");
                try {
                    if (srt == null) throw new IOException("缺少字幕文件");
                    subtitleBurner.burn(videoPath, srt, pending);
                    if (!isNonemptyFile(pending)) throw new IOException("烧录产物缺失");
                    Files.move(pending, burned, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    result.setBurnedVideoPath(burned.toString());
                    result.setIssues(List.of());
                    markStepCompleted(taskId, "burning_subtitle");
                } catch (InterruptedException | TaskStorageException e) {
                    throw e;
                } catch (Exception e) {
                    log.warn("字幕烧录失败: task={}, type={}", taskId, e.getClass().getSimpleName());
                    result.setIssues(List.of(TaskIssue.atStage("burning_subtitle", "burn_failed", "字幕可下载，烧录可重试")));
                    finishTask(task, "partial", "字幕已生成，烧录未完成");
                    return;
                } finally {
                    deleteTemporarySnapshot(pending);
                }
            }
            finishTask(task, "completed", "处理完成");

        } catch (Exception e) {
            log.error("任务处理失败: task={}, stage={}, type={}", taskId, task.getStage(), e.getClass().getSimpleName());
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            String message = e instanceof TaskStorageException || e instanceof FileManager.DiskBudgetExceeded
                    ? e.getMessage() : "任务在当前阶段处理失败，可稍后重试";
            if (task.getResult() != null) {
                task.getResult().setIssues(List.of(TaskIssue.atStage(task.getStage(), "stage_failed", message)));
            }
            failTask(task, message);
        }
    }

    private void finishTask(TaskStatus task, String stage, String message) {
        TaskStatus completed = snapshot(task, task.getResult(), stage, message, 1.0);
        persistTask(completed, true);
        tasks.replace(task.getTaskId(), task, completed);
        webSocketHandler.sendProgress(completed.getTaskId(), stage, 1.0, message);
    }

    private TaskStatus snapshot(TaskStatus original, TaskResult result, String stage, String message, double progress) {
        TaskStatus status = new TaskStatus();
        status.setTaskId(original.getTaskId());
        status.setRequest(original.getRequest());
        status.setResult(result);
        status.setCreatedAt(original.getCreatedAt());
        status.setStage(stage);
        status.setProgress(progress);
        status.setMessage(message);
        return status;
    }

    private Path resolveTaskArtifact(Path directory, String value) {
        if (!hasPath(value)) return null;
        try {
            Path path = Path.of(value).toAbsolutePath().normalize();
            return directory.equals(path.getParent()) ? path : null;
        } catch (java.nio.file.InvalidPathException e) {
            return null;
        }
    }

    private void removeOldArtifact(Path dir, String value, Path replacement) {
        Path old = resolveTaskArtifact(dir, value);
        if (old != null && !old.equals(replacement)) deleteTemporarySnapshot(old);
    }

    private boolean hasMissingPublishedMedia(TaskResult result, Path dir) {
        return result == null
                || !isNonemptyFile(dir.resolve("video.mp4"))
                || hasPath(result.getSrtPath()) && !isNonemptyFile(resolveTaskArtifact(dir, result.getSrtPath()))
                || hasPath(result.getRecognizedTextPath()) && !Files.isRegularFile(dir.resolve("recognized.txt"))
                || hasPath(result.getBurnedVideoPath()) && !isNonemptyFile(resolveTaskArtifact(dir, result.getBurnedVideoPath()));
    }

    private Set<String> validateCheckpoints(TaskStatus task, Path taskDir) {
        Set<String> recorded = getCompletedSteps(task.getTaskId());
        if (recorded.isEmpty()) return recorded;

        TaskResult result = task.getResult();
        Set<String> valid = new LinkedHashSet<>();
        for (String step : PIPELINE_STEPS) {
            if (!recorded.contains(step) || !isCheckpointAvailable(step, result, taskDir)) break;
            valid.add(step);
        }
        if (valid.equals(recorded)) return valid;

        if (!valid.contains("downloading")) result.setVideoPath(null);
        if (!valid.contains("extracting_audio")) result.setAudioPath(null);
        if (!valid.contains("recognizing")) result.setRecognizedTextPath(null);
        if (!valid.contains("translating")) result.setSubtitles(null);
        if (!valid.contains("generating_subtitle")) result.setSrtPath(null);
        if (!valid.contains("burning_subtitle")) result.setBurnedVideoPath(null);
        result.setCompletedSteps(String.join(COMPLETED_STEPS_SEP, valid));
        persistTask(task, true);
        return valid;
    }

    private boolean isCheckpointAvailable(String step, TaskResult result, Path dir) {
        return switch (step) {
            case "downloading" -> isNonemptyFile(dir.resolve("video.mp4"));
            case "extracting_audio" -> isNonemptyFile(dir.resolve("audio.wav"));
            case "recognizing" -> Files.isRegularFile(dir.resolve("recognized.txt")) && hasRecognizedItems(dir.resolve("recognized.json"));
            case "translating" -> result.getSubtitles() != null;
            case "generating_subtitle" -> isNonemptyFile(resolveTaskArtifact(dir, result.getSrtPath()));
            case "burning_subtitle" -> isNonemptyFile(resolveTaskArtifact(dir, result.getBurnedVideoPath()));
            default -> throw new IllegalArgumentException("未知阶段 " + step);
        };
    }

    private boolean isNonemptyFile(Path path) {
        try {
            return path != null && Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.size(path) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private boolean hasRecognizedItems(Path path) {
        if (!Files.isRegularFile(path)) return false;
        try {
            return readRecognizedItems(path) != null;
        } catch (IOException e) {
            return false;
        }
    }

    private List<SpeechRecognitionService.RecognizedItem> readRecognizedItems(Path path) throws IOException {
        return objectMapper.readValue(path.toFile(), new TypeReference<>() {});
    }

    /**
     * 加载识别结果。
     *
     * <p>优先读取 recognized.json（含完整时间戳）；仅当历史任务缺少该文件时，才从纯文本重建，
     * 并按音频时长均分时间轴，避免所有字幕落在 00:00:00。
     */
    private List<SpeechRecognitionService.RecognizedItem> loadRecognizedItems(
            Path recognizedJsonPath, Path recognizedTextPath, Path audioPath) {
        try {
            if (Files.exists(recognizedJsonPath)) {
                List<SpeechRecognitionService.RecognizedItem> cached = readRecognizedItems(recognizedJsonPath);
                if (cached != null) {
                    log.info("从 recognized.json 恢复识别结果: {} 条", cached.size());
                    return cached;
                }
            }

            log.warn("未找到带时间戳的识别结果，回退到纯文本重建: {}", recognizedTextPath);
            List<String> lines = Files.readAllLines(recognizedTextPath).stream()
                .filter(line -> !line.isBlank())
                .map(String::trim)
                .toList();
            if (lines.isEmpty()) {
                return new ArrayList<>();
            }

            double duration = 0;
            if (Files.exists(audioPath)) {
                try {
                    duration = audioExtractor.getDuration(audioPath);
                } catch (Exception e) {
                    log.warn("获取音频时长失败，时间轴将无法均分: {}", e.getMessage());
                }
            }

            List<SpeechRecognitionService.RecognizedItem> items = new ArrayList<>(lines.size());
            for (int i = 0; i < lines.size(); i++) {
                SpeechRecognitionService.RecognizedItem item = new SpeechRecognitionService.RecognizedItem();
                item.setText(lines.get(i));
                item.setStartTime(duration * i / lines.size());
                item.setEndTime(duration * (i + 1) / lines.size());
                items.add(item);
            }
            log.info("纯文本重建完成: {} 条，按 {}s 均分", items.size(), (long) duration);
            return items;
        } catch (Exception e) {
            throw new RuntimeException("加载识别结果失败: " + e.getMessage(), e);
        }
    }

    /**
     * 覆盖任务字幕并重写 SRT 文件。
     *
     * <p>先写盘、成功后再改内存，避免写盘失败时内存字幕与磁盘 SRT 不一致。
     *
     * @return false 表示任务不存在或尚未产生结果
     * @throws IllegalStateException 字幕写盘失败
     */
    public boolean updateSubtitles(String taskId, long revision, List<SubtitleEntry> subtitles) {
        synchronized (lifecycleLock) {
            TaskStatus status = tasks.get(taskId);
            if (status == null || status.getResult() == null || status.getResult().getSubtitles() == null) return false;
            if (runningTasks.contains(taskId)) throw new IllegalStateException("任务运行期间无法修改字幕");

            TaskResult previous = status.getResult();
            if (revision != previous.getSubtitleRevision()) throw new IllegalStateException("字幕已更新，请重新载入后再保存");
            SubtitleGenerator.validateEdit(subtitles, previous.getDuration(), appProperties.getMaxVideoDuration());
            TaskResult result = new TaskResult(previous);
            Path dir = fileManager.getTaskDir(taskId);
            long nextRevision = revision + 1;
            Path srtPath = dir.resolve("subtitles-v" + nextRevision + ".srt");
            Set<String> steps = getCompletedSteps(taskId);
            steps.remove("burning_subtitle");
            result.setCompletedSteps(String.join(COMPLETED_STEPS_SEP, steps));
            result.setSubtitles(List.copyOf(subtitles));
            result.setSubtitleRevision(nextRevision);
            result.setSrtPath(srtPath.toString());
            result.setBurnedVideoPath(null);
            List<TaskIssue> issues = new ArrayList<>(previous.getIssues().stream()
                    .filter(issue -> !"burning_subtitle".equals(issue.stage())).toList());
            issues.add(TaskIssue.atStage("burning_subtitle", "burn_outdated", "字幕已修改，可重试烧录"));
            result.setIssues(List.copyOf(issues));
            TaskStatus updated = snapshot(status, result, "partial", "字幕已保存，视频待重新烧录", 1.0);
            try {
                fileManager.checkDiskBudget(taskId);
                subtitleGenerator.generateSrt(subtitles, srtPath, true);
                fileManager.checkDiskBudget(taskId);
                persistTask(updated, true);
            } catch (Exception e) {
                deleteTemporarySnapshot(srtPath);
                log.error("字幕写盘失败: task={}, type={}", taskId, e.getClass().getSimpleName());
                throw new TaskStorageException("字幕保存失败，请稍后重试", e);
            }
            tasks.replace(taskId, status, updated);
            removeOldArtifact(dir, previous.getSrtPath(), srtPath);
            removeOldArtifact(dir, previous.getBurnedVideoPath(), null);
            return true;
        }
    }

    /**
     * 删除任务及其文件。
     *
     * @throws IllegalStateException 任务正在处理中，应先等待完成
     */
    public boolean deleteTask(String taskId) {
        synchronized (lifecycleLock) {
            if (runningTasks.contains(taskId)) {
                throw new IllegalStateException("任务正在处理中，请等待完成后再删除");
            }

            TaskStatus removed = tasks.get(taskId);
            if (removed == null) return false;

            try {
                fileManager.markForDeletion(taskId);
            } catch (IOException e) {
                throw new TaskStorageException("无法记录任务删除，请稍后重试", e);
            }
            tasks.remove(taskId);
            String key = buildTaskKey(removed.getRequest());
            if (key != null) {
                taskKeyIndex.remove(key, taskId);
            }
            try {
                fileManager.finishDeletion(fileManager.getTaskDir(taskId));
            } catch (IOException e) {
                log.warn("任务文件待重新清理: {}", taskId, e);
                throw new TaskStorageException("任务已移出列表，剩余文件将重试清理", e);
            }
            return true;
        }
    }

    /**
     * 定期清理过期任务：内存条目与磁盘文件一并移除，并清理残留目录。
     */
    @Scheduled(fixedDelay = 3600_000L, initialDelay = 600_000L)
    public void cleanupExpiredTasks() {
        int retentionHours = Math.max(1, appProperties.getTaskRetentionHours());
        long cutoff = System.currentTimeMillis() - retentionHours * 3600_000L;

        List<String> expired = tasks.values().stream()
            .filter(s -> s.getCreatedAt() > 0 && s.getCreatedAt() < cutoff)
            .filter(s -> !runningTasks.contains(s.getTaskId()))
            .map(TaskStatus::getTaskId)
            .toList();

        for (String id : expired) {
            try {
                if (deleteTask(id)) {
                    log.info("已清理过期任务: {}", id);
                }
            } catch (TaskStorageException e) {
                log.warn("任务清理待重试: {}", id, e);
            } catch (IllegalStateException e) {
                log.debug("任务在清理时开始运行，跳过: {}", id);
            }
        }

        // 清理不属于任何任务的残留目录（服务中断等情况留下的）
        synchronized (lifecycleLock) {
            fileManager.cleanupOrphanDirs(tasks.keySet(), retentionHours);
        }
    }
}
