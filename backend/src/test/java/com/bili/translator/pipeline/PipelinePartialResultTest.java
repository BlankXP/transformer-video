package com.bili.translator.pipeline;

import com.bili.translator.config.AppProperties;
import com.bili.translator.model.ProcessRequest;
import com.bili.translator.model.SubtitleEntry;
import com.bili.translator.model.TaskIssue;
import com.bili.translator.model.TaskStage;
import com.bili.translator.model.TaskArtifact;
import com.bili.translator.model.TaskStatus;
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
    private final AtomicInteger durationProbes = new AtomicInteger();
    private final AtomicInteger translates = new AtomicInteger();
    private final AtomicInteger burns = new AtomicInteger();
    private boolean burnFails;
    private boolean silent;
    private boolean recognitionPartial;
    private boolean allRecognitionFailed;
    private boolean burnCheckpointWriteFails;

    @Test
    void identicalEditsKeepThePublishedRevisionAndBurn() {
        var pipeline = pipeline();
        String id = start(pipeline);
        var original = pipeline.detail(id);
        Path burned = pipeline.artifact(id, TaskArtifact.BURNED);
        assertThat(pipeline.updateSubtitles(id, original.subtitleRevision(), original.subtitles())).isTrue();
        assertThat(pipeline.detail(id).subtitleRevision()).isEqualTo(original.subtitleRevision());
        assertThat(pipeline.progress(id).stage()).isEqualTo(TaskStage.COMPLETED);
        assertThat(pipeline.artifact(id, TaskArtifact.BURNED)).isEqualTo(burned).exists();
    }

    @Test
    void aDeliberatelyBlankTranslationKeepsItsStateAfterRestart() {
        var pipeline = pipeline();
        String id = start(pipeline);
        var original = pipeline.detail(id);
        original.subtitles().get(0).setTranslatedText("");
        assertThat(pipeline.updateSubtitles(id, original.subtitleRevision(), original.subtitles())).isTrue();
        assertThat(pipeline.retry(id)).isTrue();
        assertThat(pipeline().progress(id).stage()).isEqualTo(TaskStage.COMPLETED);
    }

    @Test
    void failedBurnKeepsSrtAndRetryOnlyRunsBurn() {
        burnFails = true;
        PipelineProcessor pipeline = pipeline();
        String id = start(pipeline);
        assertThat(pipeline.progress(id).stage().wireName()).isEqualTo("partial");
        assertThat(pipeline.detail(id).issues()).extracting(TaskIssue::code).containsExactly("burn_failed");
        assertThat(pipeline.artifact(id, TaskArtifact.SRT)).exists();
        assertThat(pipeline.artifact(id, TaskArtifact.BURNED)).isNull();

        burnFails = false;
        assertThat(pipeline.retry(id)).isTrue();
        assertThat(pipeline.progress(id).stage().wireName()).isEqualTo("completed");
        assertThat(recognizes).hasValue(1);
        assertThat(durationProbes).hasValue(1);
        assertThat(translates).hasValue(1);
        assertThat(burns).hasValue(2);
    }

    @Test
    void silenceAndIncompleteRecognitionHaveDifferentResults() {
        silent = true;
        PipelineProcessor pipeline = pipeline();
        String silentId = start(pipeline);
        assertThat(pipeline.progress(silentId).stage().wireName()).isEqualTo("no_speech");
        assertThat(translates).hasValue(0);
        assertThat(burns).hasValue(0);

        silent = false;
        recognitionPartial = true;
        ProcessRequest second = new ProcessRequest();
        second.setUrl("BV1xx411c7mD");
        second.setTargetLanguage("zh");
        String partial = pipeline.submit(second).taskId();
        assertThat(pipeline.progress(partial).stage().wireName()).isEqualTo("partial");
        assertThat(pipeline.detail(partial).issues()).extracting(TaskIssue::startSeconds).containsExactly(10.0);
        assertThat(pipeline.artifact(partial, TaskArtifact.SRT)).exists();
        assertThat(burns).hasValue(0);
    }

    @Test
    void allFailedSegmentsRemainRetryableWithTheirTimeRanges() {
        allRecognitionFailed = true;
        String id = start(pipeline());
        var restarted = pipeline();
        assertThat(restarted.progress(id).stage()).isEqualTo(TaskStage.FAILED);
        assertThat(restarted.detail(id).issues()).extracting(TaskIssue::startSeconds).containsExactly(0.0, 10.0, 20.0);
        assertThat(restarted.artifact(id, TaskArtifact.VIDEO)).exists();
        assertThat(restarted.artifact(id, TaskArtifact.SRT)).isNull();
        assertThat(translates).hasValue(0);
        assertThat(burns).hasValue(0);

        allRecognitionFailed = false;
        assertThat(restarted.retry(id)).isTrue();
        assertThat(restarted.progress(id).stage()).isEqualTo(TaskStage.COMPLETED);
    }

    @Test
    void aFailedCheckpointCannotBeConfirmedByTheFailureHandler() throws Exception {
        burnCheckpointWriteFails = true;
        var pipeline = pipeline();
        String id = start(pipeline);
        assertThat(pipeline.progress(id).stage()).isEqualTo(TaskStage.FAILED);
        assertThat(pipeline.artifact(id, TaskArtifact.SRT)).exists();
        assertThat(pipeline.artifact(id, TaskArtifact.BURNED)).isNull();
        String metadata = Files.readString(root.resolve(id).resolve("task_meta.json"));
        assertThat(metadata).contains("generating_subtitle\"").doesNotContain(",burning_subtitle");

        var restarted = pipeline();
        assertThat(restarted.retry(id)).isTrue();
        assertThat(restarted.progress(id).stage()).isEqualTo(TaskStage.COMPLETED);
        assertThat(recognizes).hasValue(1);
        assertThat(translates).hasValue(1);
        assertThat(burns).hasValue(2);
    }

    @Test
    void validRevisionPublishesNewSrtAndInvalidatesBurnWhileStaleEditConflicts() throws Exception {
        var pipeline = pipeline();
        String id = start(pipeline);
        var original = pipeline.detail(id);
        long revision = original.subtitleRevision();
        Path oldBurn = pipeline.artifact(id, TaskArtifact.BURNED);

        assertThatThrownBy(() -> pipeline.updateSubtitles(id, revision, List.of(cue("bad", "00:00:03,000"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(oldBurn).exists();
        assertThat(pipeline.updateSubtitles(id, revision, List.of(cue("00:00:01,000", "00:00:03,000")))).isTrue();
        var updated = pipeline.detail(id);
        assertThat(updated.subtitleRevision()).isEqualTo(revision + 1);
        assertThat(pipeline.artifact(id, TaskArtifact.BURNED)).isNull();
        assertThat(oldBurn).exists();
        assertThatThrownBy(() -> pipeline.updateSubtitles(id, revision, updated.subtitles()))
                .isInstanceOf(IllegalStateException.class);

        assertThat(pipeline.retry(id)).isTrue();
        assertThat(pipeline.artifact(id, TaskArtifact.BURNED).toString()).contains("v" + (revision + 1));
        assertThat(oldBurn).doesNotExist();
        assertThat(translates).hasValue(1);
    }

    @Test
    void aCorruptEditSnapshotFallsBackToThePreviousSrtAndBurn() throws Exception {
        var pipeline = pipeline();
        String id = start(pipeline);
        var original = pipeline.detail(id);
        Path oldSrt = pipeline.artifact(id, TaskArtifact.SRT);
        Path oldBurn = pipeline.artifact(id, TaskArtifact.BURNED);
        assertThat(pipeline.updateSubtitles(id, original.subtitleRevision(), List.of(cue("00:00:01,000", "00:00:03,000")))).isTrue();
        Files.writeString(root.resolve(id).resolve("task_meta.json"), "{");

        var restarted = pipeline();
        assertThat(restarted.detail(id).subtitleRevision()).isEqualTo(original.subtitleRevision());
        assertThat(restarted.progress(id).stage()).isEqualTo(TaskStage.COMPLETED);
        assertThat(restarted.artifact(id, TaskArtifact.SRT)).isEqualTo(oldSrt).exists();
        assertThat(restarted.artifact(id, TaskArtifact.BURNED)).isEqualTo(oldBurn).exists();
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
        assertThat(restarted.progress(id).stage().wireName()).isEqualTo("partial");
        assertThat(restarted.retry(id)).isTrue();
        assertThat(restarted.progress(id).stage().wireName()).isEqualTo("completed");
        assertThat(recognizes).hasValue(1);
        assertThat(translates).hasValue(1);
    }

    @Test
    void aTaskPendingFileCleanupDoesNotReappearOnRestart() throws Exception {
        var pipeline = pipeline();
        String id = start(pipeline);
        Path extraDirectory = Files.createDirectory(root.resolve(id).resolve("manual"));
        assertThatThrownBy(() -> pipeline.deleteTask(id)).isInstanceOf(TaskStorageException.class);
        var restarted = pipeline();
        assertThat(restarted.progress(id)).isNull();
        assertThat(extraDirectory).exists();
        Files.delete(extraDirectory);
        assertThat(restarted.deleteTask(id)).isTrue();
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
            @Override public double getDuration(Path wav) {
                durationProbes.incrementAndGet();
                return 30;
            }
        };
        var asr = new SpeechRecognitionService(props) {
            @Override public RecognitionReport recognize(Path audio, double duration, BiConsumer<Float, String> progress) {
                assertThat(duration).isEqualTo(30);
                recognizes.incrementAndGet();
                if (silent) return new RecognitionReport(List.of(), List.of(), false);
                if (allRecognitionFailed) {
                    var issues = java.util.stream.IntStream.range(0, 3)
                            .mapToObj(i -> new TaskIssue(TaskStage.RECOGNIZING, "asr_segment_failed", "missing", 10.0 * i, 10.0 * (i + 1)))
                            .toList();
                    return new RecognitionReport(List.of(), issues, true);
                }
                var item = new RecognizedItem();
                item.setText("speech");
                item.setStartTime(1);
                item.setEndTime(3);
                var issues = recognitionPartial
                        ? List.of(new TaskIssue(TaskStage.RECOGNIZING, "asr_segment_failed", "missing", 10.0, 20.0)) : List.<TaskIssue>of();
                return new RecognitionReport(List.of(item), issues, false);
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
        var files = new FileManager(props);
        var store = new TaskStore(props, files) {
            @Override void save(TaskStatus task) {
                if (burnCheckpointWriteFails && TaskCheckpoints.recorded(task.getResult()).contains(TaskStage.BURNING_SUBTITLE)) {
                    burnCheckpointWriteFails = false;
                    throw new TaskStorageException(new IOException("simulated checkpoint failure"));
                }
                super.save(task);
            }
        };
        store.load();
        var subtitles = new SubtitleGenerator();
        var media = new MediaPipeline(store, files, downloader, audio, asr, translator,
                subtitles, burner, new ProgressWebSocketHandler(store));
        return new PipelineProcessor(props, files, store, media, subtitles, Runnable::run);
    }
}
