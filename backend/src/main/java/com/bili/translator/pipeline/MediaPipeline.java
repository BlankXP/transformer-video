package com.bili.translator.pipeline;

import com.bili.translator.model.TaskIssue;
import com.bili.translator.model.TaskProgress;
import com.bili.translator.model.TaskResult;
import com.bili.translator.model.TaskStage;
import com.bili.translator.model.TaskStatus;
import com.bili.translator.model.SubtitleEntry;
import com.bili.translator.service.AudioExtractor;
import com.bili.translator.service.FileManager;
import com.bili.translator.service.SpeechRecognitionService;
import com.bili.translator.service.SpeechRecognitionService.RecognizedItem;
import com.bili.translator.service.SubtitleBurner;
import com.bili.translator.service.SubtitleGenerator;
import com.bili.translator.service.TranslatorService;
import com.bili.translator.service.VideoDownloader;
import com.bili.translator.util.ProcessRunner;
import com.bili.translator.websocket.ProgressWebSocketHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

import static com.bili.translator.model.TaskStage.*;
import static com.bili.translator.pipeline.TaskFiles.*;

@Component
public class MediaPipeline {
    private static final Logger log = LoggerFactory.getLogger(MediaPipeline.class);

    private final TaskStore store;
    private final FileManager files;
    private final VideoDownloader downloader;
    private final AudioExtractor audio;
    private final SpeechRecognitionService speech;
    private final TranslatorService translator;
    private final SubtitleGenerator subtitles;
    private final SubtitleBurner burner;
    private final ProgressWebSocketHandler progressEvents;

    public MediaPipeline(TaskStore store, FileManager files, VideoDownloader downloader, AudioExtractor audio,
                         SpeechRecognitionService speech, TranslatorService translator, SubtitleGenerator subtitles,
                         SubtitleBurner burner, ProgressWebSocketHandler progressEvents) {
        this.store = store;
        this.files = files;
        this.downloader = downloader;
        this.audio = audio;
        this.speech = speech;
        this.translator = translator;
        this.subtitles = subtitles;
        this.burner = burner;
        this.progressEvents = progressEvents;
    }

    void run(TaskStatus task) {
        ProcessRunner.withinResourceBudget(() -> files.checkDiskBudget(task.getTaskId()), () -> runStages(task));
    }

    private void runStages(TaskStatus task) {
        try {
            Path dir = files.createTaskDir(task.getTaskId());
            files.checkDiskBudget(task.getTaskId());
            if (task.getResult() == null) task.setResult(new TaskResult());
            var execution = new Execution(task, dir);
            var recorded = TaskCheckpoints.recorded(execution.result());
            var completed = TaskCheckpoints.verify(execution.result(), dir);
            if (!completed.equals(recorded)) store.save(task);

            if (!completed.contains(DOWNLOADING)) download(execution);
            if (!task.getRequest().isTranslateSubtitles()) {
                finish(task, COMPLETED, "视频下载完成");
                return;
            }
            if (!completed.contains(EXTRACTING_AUDIO)) extractAudio(execution);

            List<TaskIssue> issues = new ArrayList<>();
            List<RecognizedItem> recognized = null;
            if (!completed.contains(RECOGNIZING)) {
                var report = recognize(execution, issues);
                if (report.allSegmentsFailed()) {
                    fail(task, "所有语音片段均识别失败，可重试");
                    return;
                }
                recognized = report.items();
                if (recognized.stream().noneMatch(item -> hasValue(item.getText()))) {
                    finish(task, issues.isEmpty() ? NO_SPEECH : PARTIAL, issues.isEmpty()
                            ? "未识别到可用语音，原视频可下载" : "语音识别未完成，可重试缺失时段");
                    return;
                }
            }

            if (!completed.contains(TRANSLATING)) {
                if (recognized == null) recognized = TaskCheckpoints.readTranscript(TaskCheckpoints.transcript(execution.result(), dir));
                translate(execution, recognized, issues);
            }

            if (!completed.contains(GENERATING_SUBTITLE)) {
                var entries = execution.result().getSubtitles();
                if (entries == null || entries.isEmpty()) {
                    finish(task, issues.isEmpty() ? NO_SPEECH : PARTIAL, issues.isEmpty()
                            ? "未识别到可用语音，原视频可下载" : "部分识别或翻译未完成，可重试缺失内容");
                    return;
                }
                generateSubtitles(execution, issues.isEmpty());
            }
            if (!issues.isEmpty()) {
                finish(task, PARTIAL, "部分识别或翻译未完成，可重试缺失内容");
                return;
            }

            if (!completed.contains(BURNING_SUBTITLE) && !burn(execution)) {
                finish(task, PARTIAL, "字幕已生成，烧录未完成");
                return;
            }
            finish(task, COMPLETED, "处理完成");
        } catch (Exception e) {
            log.error("任务处理失败: task={}, stage={}, type={}", task.getTaskId(), task.getStage(), e.getClass().getSimpleName());
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            String message = e instanceof TaskStorageException || e instanceof FileManager.DiskBudgetExceeded
                    ? e.getMessage() : "任务在当前阶段处理失败，可稍后重试";
            fail(task, message, TaskIssue.atStage(task.getStage(), "stage_failed", message));
        }
    }

    private void download(Execution work) throws Exception {
        var task = work.task();
        Path video = work.video();
        float end = task.getRequest().isTranslateSubtitles() ? 0.25f : 0.95f;
        progress(task, DOWNLOADING, 0, "开始下载视频");
        if (Files.isRegularFile(video) && Files.size(video) == 0) Files.delete(video);
        Path downloaded = downloader.download(task.getRequest().getUrl(), work.dir(),
                (value, message) -> progress(task, DOWNLOADING, value * end, message));
        if (!downloaded.equals(video)) Files.move(downloaded, video, StandardCopyOption.REPLACE_EXISTING);
        if (!isNonempty(video)) throw new IOException("下载结果缺失或为空");
        progress(task, DOWNLOADING, end, "视频下载完成");
        work.result().setVideoPath(video.getFileName().toString());
        checkpoint(task, DOWNLOADING);
    }

    private void extractAudio(Execution work) throws Exception {
        var task = work.task();
        progress(task, EXTRACTING_AUDIO, 0.25f, "开始提取音频");
        try (var artifacts = Files.list(work.dir())) {
            for (Path cache : artifacts.filter(path -> path.getFileName().toString().matches("asr-0x.*\\.json")).toList()) {
                Files.deleteIfExists(cache);
            }
        }
        audio.extract(work.video(), work.audio());
        if (!isNonempty(work.audio())) throw new IOException("提取的音频缺失或为空");
        progress(task, EXTRACTING_AUDIO, 0.30f, "音频提取完成");
        work.result().setAudioPath(work.audio().getFileName().toString());
        try {
            work.result().setDuration(audio.getDuration(work.audio()));
        } catch (FileManager.DiskBudgetExceeded | InterruptedException e) {
            throw e;
        } catch (Exception e) {
            log.warn("获取音频时长失败: task={}, type={}", task.getTaskId(), e.getClass().getSimpleName());
        }
        checkpoint(task, EXTRACTING_AUDIO);
    }

    private SpeechRecognitionService.RecognitionReport recognize(Execution work, List<TaskIssue> issues) throws Exception {
        var task = work.task();
        var result = work.result();
        progress(task, RECOGNIZING, 0.30f, "开始语音识别");
        if (result.getDuration() <= 0) result.setDuration(audio.getDuration(work.audio()));
        var report = speech.recognize(work.audio(), result.getDuration(),
                (value, message) -> progress(task, RECOGNIZING, 0.30f + value * 0.35f, message));
        issues.addAll(report.issues());
        if (!hasValue(result.getSrtPath()) || report.allSegmentsFailed()) result.setIssues(List.copyOf(issues));

        if (report.allSegmentsFailed()) {
            store.save(task);
            return report;
        }
        Path transcript = null;
        Path text = null;
        try {
            if (issues.isEmpty()) {
                transcript = Files.createTempFile(work.dir(), "recognized-v", ".json");
                TaskCheckpoints.writeTranscript(transcript, report.items());
            }
            var lines = report.items().stream().map(RecognizedItem::getText).filter(TaskFiles::hasValue).toList();
            if (!lines.isEmpty()) {
                text = Files.createTempFile(work.dir(), "recognized-v", ".txt");
                Files.write(text, lines);
            } else if (issues.isEmpty()) {
                result.setIssues(List.of());
                result.setSrtPath(null);
                result.setBurnedVideoPath(null);
                result.setSubtitles(List.of());
            }
            files.checkDiskBudget(task.getTaskId());
            if (text != null || issues.isEmpty()) result.setRecognizedTextPath(text == null ? null : text.getFileName().toString());
            result.setTranscriptPath(transcript == null ? null : transcript.getFileName().toString());
            if (issues.isEmpty()) checkpoint(task, RECOGNIZING);
            else store.save(task);
            return report;
        } catch (Exception e) {
            deleteTemporary(text);
            deleteTemporary(transcript);
            throw e;
        }
    }

    private void translate(Execution work, List<RecognizedItem> recognized, List<TaskIssue> issues) throws InterruptedException {
        var task = work.task();
        var result = work.result();
        progress(task, TRANSLATING, 0.65f, "开始翻译字幕");
        var report = translator.translate(recognized, task.getRequest().getTargetLanguage(), result.getSubtitles(),
                (value, message) -> progress(task, TRANSLATING, 0.65f + value * 0.20f, message));
        issues.addAll(report.issues());
        result.setIssues(List.copyOf(issues));

        List<SubtitleEntry> entries = new ArrayList<>();
        for (var item : report.items()) {
            if (!hasValue(item.getText())) continue;
            var entry = new SubtitleEntry();
            entry.setIndex(entries.size() + 1);
            entry.setStartTime(SubtitleGenerator.secondsToSrtTime(item.getStartTime()));
            entry.setEndTime(SubtitleGenerator.secondsToSrtTime(item.getEndTime()));
            entry.setSourceText(item.getText());
            entry.setTranslatedText(item.getTranslatedText());
            entries.add(entry);
        }
        result.setSubtitles(List.copyOf(entries));
        // 已发布 SRT 的字幕要与下载内容一致，等新版 SRT 写成后再一起发布。
        if (issues.isEmpty() && !hasValue(result.getSrtPath())) checkpoint(task, TRANSLATING);
    }

    private void generateSubtitles(Execution work, boolean complete) throws IOException {
        var task = work.task();
        var result = work.result();
        progress(task, GENERATING_SUBTITLE, 0.85f, "生成字幕");
        long revision = result.getSubtitleRevision() + 1;
        Path srt = work.dir().resolve("subtitles-v" + revision + ".srt");
        try {
            subtitles.generateSrt(result.getSubtitles(), srt, true);
            if (!isNonempty(srt)) throw new IOException("字幕文件缺失或为空");
            files.checkDiskBudget(task.getTaskId());
            result.setSubtitleRevision(revision);
            result.setSrtPath(srt.getFileName().toString());
            if (complete) checkpoint(task, TRANSLATING, GENERATING_SUBTITLE);
            else store.save(task);
        } catch (IOException | RuntimeException e) {
            deleteTemporary(srt);
            throw e;
        }
    }

    private boolean burn(Execution work) throws IOException, InterruptedException {
        var task = work.task();
        var result = work.result();
        progress(task, BURNING_SUBTITLE, 0.90f, "烧录字幕");
        Path srt = resolveArtifact(work.dir(), result.getSrtPath());
        Path burned = work.dir().resolve("video_burned-v" + result.getSubtitleRevision() + ".mp4");
        Path pending = null;
        try {
            if (srt == null) throw new IOException("缺少字幕文件");
            pending = Files.createTempFile(work.dir(), "burn-", ".mp4");
            burner.burn(work.video(), srt, pending);
            if (!isNonempty(pending)) throw new IOException("烧录产物缺失");
            files.checkDiskBudget(task.getTaskId());
            Files.move(pending, burned, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            log.warn("字幕烧录失败: task={}, type={}", task.getTaskId(), e.getClass().getSimpleName());
            result.setIssues(List.of(TaskIssue.atStage(BURNING_SUBTITLE, "burn_failed", "字幕可下载，烧录可重试")));
            return false;
        } finally {
            deleteTemporary(pending);
        }
        result.setBurnedVideoPath(burned.getFileName().toString());
        result.setIssues(List.of());
        try {
            checkpoint(task, BURNING_SUBTITLE);
        } catch (TaskStorageException e) {
            deleteTemporary(burned);
            throw e;
        }
        return true;
    }

    private void checkpoint(TaskStatus task, TaskStage... stages) {
        var steps = TaskCheckpoints.recorded(task.getResult());
        steps.addAll(List.of(stages));
        TaskCheckpoints.writeSteps(task.getResult(), steps);
        store.save(task);
    }

    private void progress(TaskStatus task, TaskStage stage, double value, String message) {
        var update = transition(task, stage, value, message);
        store.publishProgress(update);
        progressEvents.sendProgress(update);
    }

    private void finish(TaskStatus task, TaskStage stage, String message) {
        var update = transition(task, stage, 1.0, message);
        store.save(task);
        progressEvents.sendProgress(update);
    }

    void fail(TaskStatus task, String message) {
        fail(task, message, null);
    }

    private void fail(TaskStatus task, String message, TaskIssue issue) {
        var committed = store.workingCopy(task.getTaskId());
        if (committed == null) return;
        var update = transition(committed, FAILED, 0, message);
        if (issue != null && committed.getResult() != null) {
            var issues = new ArrayList<>(committed.getResult().getIssues());
            issues.removeIf(existing -> "stage_failed".equals(existing.code()));
            issues.add(issue);
            committed.getResult().setIssues(List.copyOf(issues));
        }
        try {
            store.save(committed);
        } catch (TaskStorageException e) {
            store.publishProgress(update);
            log.error("保存失败状态失败: {}", task.getTaskId(), e);
        }
        progressEvents.sendProgress(update);
    }

    private TaskProgress transition(TaskStatus task, TaskStage stage, double value, String message) {
        task.setStage(stage);
        task.setProgress(value);
        task.setMessage(message);
        return new TaskProgress(task.getTaskId(), stage, value, message);
    }

    private record Execution(TaskStatus task, Path dir) {
        TaskResult result() { return task.getResult(); }
        Path video() { return dir.resolve("video.mp4"); }
        Path audio() { return dir.resolve("audio.wav"); }
    }
}
