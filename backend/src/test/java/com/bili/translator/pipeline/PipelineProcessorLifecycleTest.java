package com.bili.translator.pipeline;

import com.bili.translator.config.AppProperties;
import com.bili.translator.model.ProcessRequest;
import com.bili.translator.service.AudioExtractor;
import com.bili.translator.service.FileManager;
import com.bili.translator.service.VideoDownloader;
import com.bili.translator.websocket.ProgressWebSocketHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PipelineProcessorLifecycleTest {
    @TempDir
    Path root;

    private final Queue<Runnable> queued = new ArrayDeque<>();
    private final AtomicBoolean reject = new AtomicBoolean();
    private final AtomicBoolean preparationFails = new AtomicBoolean();
    private final AtomicBoolean extractionFails = new AtomicBoolean();
    private final AtomicInteger downloads = new AtomicInteger();

    @Test
    void onlyEquivalentSubmissionsReuseAScheduledTask() {
        PipelineProcessor processor = processor();
        var first = processor.submit(request("https://www.youtube.com/watch?v=dQw4w9WgXcQ", false));
        var second = processor.submit(request("https://www.youtube.com/watch?v=9bZkp7q19f0", false));
        var equivalent = processor.submit(request("https://youtu.be/dQw4w9WgXcQ?t=30", false));
        var translated = processor.submit(request("https://youtu.be/dQw4w9WgXcQ", true));

        assertThat(first.alreadyExists()).isFalse();
        assertThat(second.taskId()).isNotEqualTo(first.taskId());
        assertThat(equivalent).isEqualTo(new PipelineProcessor.CreateResult(first.taskId(), true));
        assertThat(translated.taskId()).isNotEqualTo(first.taskId());
        assertThat(queued).hasSize(3);
    }

    @Test
    void directoryFailureBecomesRetryableAndQueuedRetryOwnsTask() {
        PipelineProcessor processor = processor();
        String id = processor.submit(request("BV1xx411c7mD", false)).taskId();
        preparationFails.set(true);
        queued.remove().run();
        assertThat(processor.progress(id).stage().wireName()).isEqualTo("failed");

        preparationFails.set(false);
        assertThat(processor.retry(id)).isTrue();
        assertThatThrownBy(() -> processor.deleteTask(id)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> processor.retry(id)).isInstanceOf(IllegalStateException.class);
        assertThat(queued).hasSize(1);

        queued.remove().run();
        assertThat(processor.progress(id).stage().wireName()).isEqualTo("completed");
        assertThat(processor.deleteTask(id)).isTrue();
        assertThat(processor.retry(id)).isFalse();
    }

    @Test
    void queueRejectionLeavesAFailedTaskAndReleasesReservation() {
        PipelineProcessor processor = processor();
        reject.set(true);

        ProcessRequest request = request("BV1xx411c7mD", false);
        assertThatThrownBy(() -> processor.submit(request)).isInstanceOf(PipelineProcessor.TaskRejectedException.class);
        var existing = processor.submit(request);
        assertThat(existing.alreadyExists()).isTrue();
        assertThat(processor.progress(existing.taskId()).stage().wireName()).isEqualTo("failed");

        reject.set(false);
        assertThat(processor.retry(existing.taskId())).isTrue();
        queued.remove().run();
        assertThat(processor.progress(existing.taskId()).stage().wireName()).isEqualTo("completed");
    }

    @Test
    void recoversFromThePreviousSnapshotWhenPrimaryMetadataIsCorrupt() throws Exception {
        PipelineProcessor processor = processor();
        ProcessRequest request = request("BV1xx411c7mD", false);
        String id = processor.submit(request).taskId();
        preparationFails.set(true);
        queued.remove().run();
        Files.writeString(root.resolve(id).resolve("task_meta.json"), "{");

        PipelineProcessor restarted = processor();
        assertThat(restarted.progress(id).stage().wireName()).isEqualTo("failed");
        assertThat(restarted.submit(request)).isEqualTo(new PipelineProcessor.CreateResult(id, true));
        preparationFails.set(false);
        assertThat(restarted.retry(id)).isTrue();
        queued.remove().run();
        assertThat(restarted.progress(id).stage().wireName()).isEqualTo("completed");
    }

    @Test
    void aCompletedTaskWithMissingMediaIsRetryableAfterRestart() throws Exception {
        PipelineProcessor processor = processor();
        String id = processor.submit(request("BV1xx411c7mD", false)).taskId();
        queued.remove().run();
        assertThat(processor.progress(id).stage().wireName()).isEqualTo("completed");
        Files.delete(root.resolve(id).resolve("video.mp4"));

        PipelineProcessor restarted = processor();
        assertThat(restarted.progress(id).stage().wireName()).isEqualTo("failed");
        assertThat(restarted.retry(id)).isTrue();
        queued.remove().run();
        assertThat(restarted.progress(id).stage().wireName()).isEqualTo("completed");
        assertThat(downloads.get()).isEqualTo(2);
    }

    @Test
    void retryAfterRestartRepeatsEarliestStepWithAMissingArtifact() throws Exception {
        PipelineProcessor processor = processor();
        extractionFails.set(true);
        String id = processor.submit(request("BV1xx411c7mD", true)).taskId();
        queued.remove().run();
        assertThat(processor.progress(id).stage().wireName()).isEqualTo("failed");
        assertThat(downloads.get()).isEqualTo(1);
        Files.delete(root.resolve(id).resolve("video.mp4"));

        PipelineProcessor restarted = processor();
        assertThat(restarted.retry(id)).isTrue();
        queued.remove().run();

        assertThat(downloads.get()).isEqualTo(2);
        assertThat(Files.readString(root.resolve(id).resolve("video.mp4"))).isEqualTo("download 2");
    }

    private PipelineProcessor processor() {
        AppProperties properties = new AppProperties();
        properties.setTempDir(root.toString());
        Executor executor = job -> {
            if (reject.get()) throw new RejectedExecutionException();
            queued.add(job);
        };
        FileManager files = new FileManager(properties) {
            @Override
            public Path createTaskDir(String taskId) {
                if (preparationFails.get()) throw new IllegalStateException("test directory failure");
                return super.createTaskDir(taskId);
            }
        };
        VideoDownloader downloader = new VideoDownloader(properties) {
            @Override
            public Path download(String url, Path dir, BiConsumer<Float, String> progress) throws Exception {
                return Files.writeString(dir.resolve("video.mp4"), "download " + downloads.incrementAndGet());
            }
        };
        AudioExtractor extractor = new AudioExtractor(properties) {
            @Override
            public void extract(Path video, Path output) {
                if (extractionFails.get()) throw new IllegalStateException("test audio failure");
            }
        };
        TaskStore store = new TaskStore(properties, files);
        store.load();
        var media = new MediaPipeline(store, files, downloader, extractor, null, null, null, null,
                new ProgressWebSocketHandler(store));
        return new PipelineProcessor(properties, files, store, media, null, executor);
    }

    private ProcessRequest request(String url, boolean translate) {
        ProcessRequest request = new ProcessRequest();
        request.setUrl(url);
        request.setTargetLanguage("en");
        request.setTranslateSubtitles(translate);
        return request;
    }
}
