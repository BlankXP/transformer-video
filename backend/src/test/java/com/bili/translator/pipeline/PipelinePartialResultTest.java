package com.bili.translator.pipeline;

import com.bili.translator.config.AppProperties;
import com.bili.translator.model.ProcessRequest;
import com.bili.translator.model.SubtitleEntry;
import com.bili.translator.model.TaskIssue;
import com.bili.translator.service.*;
import com.bili.translator.websocket.ProgressWebSocketHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import static org.assertj.core.api.Assertions.*;

class PipelinePartialResultTest {
    @TempDir Path root;
    private final AtomicInteger recognizes = new AtomicInteger();
    private final AtomicInteger translates = new AtomicInteger();
    private final AtomicInteger burns = new AtomicInteger();
    private boolean burnFails;
    private boolean silent;
    private boolean recognitionPartial;

    @Test
    void failedBurnKeepsSrtAndRetryOnlyRunsBurn() {
        burnFails = true;
        PipelineProcessor pipeline = pipeline();
        String id = start(pipeline);
        assertThat(pipeline.getTaskStatus(id).getStage()).isEqualTo("partial");
        assertThat(pipeline.getTaskResult(id).getIssues()).extracting(TaskIssue::code).containsExactly("burn_failed");
        assertThat(Path.of(pipeline.getTaskResult(id).getSrtPath())).exists();
        assertThat(pipeline.getTaskResult(id).getBurnedVideoPath()).isNull();

        burnFails = false;
        assertThat(pipeline.retry(id)).isTrue();
        assertThat(pipeline.getTaskStatus(id).getStage()).isEqualTo("completed");
        assertThat(recognizes).hasValue(1);
        assertThat(translates).hasValue(1);
        assertThat(burns).hasValue(2);
    }

    @Test
    void silenceAndIncompleteRecognitionHaveDifferentResults() {
        silent = true;
        PipelineProcessor pipeline = pipeline();
        String silentId = start(pipeline);
        assertThat(pipeline.getTaskStatus(silentId).getStage()).isEqualTo("no_speech");
        assertThat(translates).hasValue(0);
        assertThat(burns).hasValue(0);

        silent = false;
        recognitionPartial = true;
        ProcessRequest second = new ProcessRequest();
        second.setUrl("BV1xx411c7mD");
        second.setTargetLanguage("zh");
        String partial = pipeline.submit(second).taskId();
        assertThat(pipeline.getTaskStatus(partial).getStage()).isEqualTo("partial");
        assertThat(pipeline.getTaskResult(partial).getIssues()).extracting(TaskIssue::startSeconds).containsExactly(10.0);
        assertThat(pipeline.getTaskResult(partial).getSrtPath()).isNotBlank();
        assertThat(burns).hasValue(0);
    }

    @Test
    void validRevisionPublishesNewSrtAndInvalidatesBurnWhileStaleEditConflicts() throws Exception {
        var pipeline = pipeline();
        String id = start(pipeline);
        var original = pipeline.getTaskResult(id);
        long revision = original.getSubtitleRevision();
        Path oldBurn = Path.of(original.getBurnedVideoPath());

        assertThatThrownBy(() -> pipeline.updateSubtitles(id, revision, List.of(cue("bad", "00:00:03,000"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(oldBurn).exists();
        assertThat(pipeline.updateSubtitles(id, revision, List.of(cue("00:00:01,000", "00:00:03,000")))).isTrue();
        var updated = pipeline.getTaskResult(id);
        assertThat(updated.getSubtitleRevision()).isEqualTo(revision + 1);
        assertThat(updated.getBurnedVideoPath()).isNull();
        assertThat(oldBurn).doesNotExist();
        assertThatThrownBy(() -> pipeline.updateSubtitles(id, revision, updated.getSubtitles()))
                .isInstanceOf(IllegalStateException.class);

        assertThat(pipeline.retry(id)).isTrue();
        assertThat(pipeline.getTaskResult(id).getBurnedVideoPath()).contains("v" + (revision + 1));
        assertThat(translates).hasValue(1);
    }

    @Test
    void anOlderCompletedRecordWithOnlySrtBecomesRetryable() throws Exception {
        var original = pipeline();
        String id = start(original);
        Path metadata = root.resolve(id).resolve("task_meta.json");
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var snapshot = mapper.readTree(metadata.toFile());
        ((com.fasterxml.jackson.databind.node.ObjectNode) snapshot.path("result")).putNull("burned_video_path");
        mapper.writeValue(metadata.toFile(), snapshot);
        var restarted = pipeline();
        restarted.init();
        assertThat(restarted.getTaskStatus(id).getStage()).isEqualTo("partial");
        assertThat(restarted.retry(id)).isTrue();
        assertThat(restarted.getTaskStatus(id).getStage()).isEqualTo("completed");
        assertThat(recognizes).hasValue(1);
        assertThat(translates).hasValue(1);
    }

    @Test
    void aTaskPendingFileCleanupDoesNotReappearOnRestart() throws Exception {
        var pipeline = pipeline();
        String id = start(pipeline);
        Path extraDirectory = Files.createDirectory(root.resolve(id).resolve("manual"));
        assertThatThrownBy(() -> pipeline.deleteTask(id)).isInstanceOf(PipelineProcessor.TaskStorageException.class);
        var restarted = pipeline();
        restarted.init();
        assertThat(restarted.getTaskStatus(id)).isNull();
        assertThat(extraDirectory).exists();
        Files.delete(extraDirectory);
        restarted.cleanupExpiredTasks();
        assertThat(root.resolve(id)).doesNotExist();
    }

    private SubtitleEntry cue(String start, String end) {
        var cue = new SubtitleEntry();
        cue.setIndex(1);
        cue.setStartTime(start);
        cue.setEndTime(end);
        cue.setSourceText("speech");
        cue.setTranslatedText("edited translation");
        return cue;
    }

    private String start(PipelineProcessor pipeline) {
        var request = new ProcessRequest();
        request.setUrl("BV1xx411c7mD");
        request.setTargetLanguage("en");
        return pipeline.submit(request).taskId();
    }

    private PipelineProcessor pipeline() {
        var props = new AppProperties();
        props.setTempDir(root.toString());
        props.setMinFreeBytes(0);
        var downloader = new VideoDownloader(props) {
            @Override public Path download(String url, Path out, BiConsumer<Float, String> progress) throws Exception {
                return Files.writeString(out.resolve("video.mp4"), "fixture");
            }
        };
        var audio = new AudioExtractor(props) {
            @Override public void extract(Path video, Path output) throws Exception {
                Files.writeString(output, "fixture");
            }
            @Override public double getDuration(Path wav) { return 30; }
        };
        var asr = new SpeechRecognitionService(props) {
            @Override public RecognitionReport recognize(Path audio, BiConsumer<Float, String> progress) {
                recognizes.incrementAndGet();
                if (silent) return new RecognitionReport(List.of(), List.of());
                var item = new RecognizedItem();
                item.setText("speech");
                item.setStartTime(1);
                item.setEndTime(3);
                var issues = recognitionPartial
                        ? List.of(new TaskIssue("recognizing", "asr_segment_failed", "missing", 10.0, 20.0)) : List.<TaskIssue>of();
                return new RecognitionReport(List.of(item), issues);
            }
        };
        var translator = new TranslatorService(props) {
            @Override public TranslationReport translate(List<SpeechRecognitionService.RecognizedItem> items,
                    String target, List<SubtitleEntry> previous, BiConsumer<Float, String> progress) {
                translates.incrementAndGet();
                return new TranslationReport(List.of(new TranslatedItem("speech", "translation", 1, 3)), List.of());
            }
        };
        var burner = new SubtitleBurner(props) {
            @Override public void burn(Path video, Path srt, Path output) throws Exception {
                burns.incrementAndGet();
                if (burnFails) throw new IOException("simulated process failure");
                Files.writeString(output, "fixture");
            }
        };
        return new PipelineProcessor(props, new FileManager(props), downloader, audio, asr, translator,
                new SubtitleGenerator(), burner, new ProgressWebSocketHandler(null), Runnable::run);
    }
}
