package com.bili.translator.service;

import com.bili.translator.config.AppProperties;
import com.bili.translator.util.ProcessRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.*;

class MediaResourceLimitsTest {
    @TempDir Path directory;
    private static final String INPUT = "https://youtu.be/dQw4w9WgXcQ";

    @Test
    void rejectsMultipleVideosAndUnknownDurationBeforeStartingDownload() {
        for (String metadata : List.of("BILI_MEDIA:NA|NA\n", "BILI_MEDIA:20|False\nBILI_MEDIA:15|False\n", "BILI_MEDIA:20|True\n")) {
            AtomicInteger calls = new AtomicInteger();
            VideoDownloader downloader = new VideoDownloader(new AppProperties()) {
                @Override ProcessRunner.ProcessResult run(List<String> args, Duration timeout, Consumer<String> lines) {
                    calls.incrementAndGet();
                    assertThat(args).contains("--no-playlist", "--skip-download");
                    return new ProcessRunner.ProcessResult(0, metadata);
                }
            };
            assertThatThrownBy(() -> downloader.download(INPUT, directory, null)).isInstanceOf(java.io.IOException.class);
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void onlyAcceptsReportedCurrentAttemptArtifactAndVerifiesItsDurationBeforePublish() throws Exception {
        Path stale = Files.writeString(directory.resolve("video.old"), "stale");
        AtomicInteger called = new AtomicInteger();
        VideoDownloader downloader = new VideoDownloader(new AppProperties()) {
            @Override ProcessRunner.ProcessResult run(List<String> args, Duration timeout, Consumer<String> lines) throws Exception {
                return switch (called.incrementAndGet()) {
                    case 1 -> new ProcessRunner.ProcessResult(0, "BILI_MEDIA:30|False");
                    case 2 -> {
                        assertThat(args).contains("--max-filesize", "--playlist-items", "1");
                        Path actual = Path.of(args.get(args.indexOf("-o") + 1).replace("%(ext)s", "mp4"));
                        Files.writeString(actual, "current");
                        lines.accept("BILI_FILE:" + actual);
                        yield new ProcessRunner.ProcessResult(0, "x".repeat(256 * 1024));
                    }
                    default -> new ProcessRunner.ProcessResult(0,
                            "{\"streams\":[{\"codec_name\":\"h264\"}],\"format\":{\"format_name\":\"mov,mp4\",\"duration\":\"4000\"}}");
                };
            }
        };
        assertThatThrownBy(() -> downloader.download(INPUT, directory, null)).hasMessageContaining("时长");
        assertThat(directory.resolve("video.mp4")).doesNotExist();
        try (var files = Files.list(directory)) {
            assertThat(files.toList()).containsExactly(stale);
        }
    }

    @Test
    void enforcesBothTaskAndSharedStorageQuotas() throws Exception {
        AppProperties settings = new AppProperties();
        settings.setTempDir(directory.toString());
        settings.setMinFreeBytes(0);
        settings.setMaxTaskBytes(8);
        settings.setMaxTempBytes(10);
        FileManager files = new FileManager(settings);
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        files.initializeTaskDir(first);
        files.initializeTaskDir(second);
        Files.write(files.getTaskDir(first).resolve("a"), new byte[9]);
        assertThatThrownBy(() -> files.checkDiskBudget(first)).hasMessageContaining("任务临时文件");
        Files.write(files.getTaskDir(first).resolve("a"), new byte[6]);
        Files.write(files.getTaskDir(second).resolve("b"), new byte[5]);
        assertThatThrownBy(() -> files.checkDiskBudget(first)).hasMessageContaining("全局");
    }

    @Test
    void continuousSpeechIsSplitAtTheHardLimitAndCallsHaveAnExhaustibleBudget() {
        var active = SpeechRecognitionService.activeSegments(List.of(), 710);
        var segments = SpeechRecognitionService.splitSegments(active, 300);
        assertThat(segments).extracting(segment -> segment.end - segment.start).containsExactly(300.0, 300.0, 110.0);
        var budget = new ExternalCallBudget(Duration.ofMinutes(10), 2);
        assertThat(budget.claim(Duration.ofSeconds(5))).isEqualTo(Duration.ofSeconds(5));
        assertThat(budget.claim(Duration.ofSeconds(5))).isEqualTo(Duration.ofSeconds(5));
        assertThatThrownBy(() -> budget.claim(Duration.ofSeconds(5))).isInstanceOf(ExternalCallBudget.Exhausted.class);
    }

    @Test
    void longSilenceIsSkippedWithoutMovingLaterSpeech() {
        var active = SpeechRecognitionService.activeSegments(List.of(new double[]{10, 50}), 61);
        var segments = SpeechRecognitionService.splitSegments(active, 10);
        assertThat(segments).extracting(segment -> segment.start).containsExactly(0.0, 50.0, 60.0);
        assertThat(segments).extracting(segment -> segment.end).containsExactly(10.0, 60.0, 61.0);
        assertThat(SpeechRecognitionService.activeSegments(List.of(new double[]{0, 61}), 61)).isEmpty();
    }

    @Test
    void recognitionRetriesOnlyTheMissingMiddleAndOrdersCuesAcrossBoundaries() throws Exception {
        var settings = new AppProperties();
        settings.setAudioSegmentDuration(10);
        settings.setDashscopeApiKey("fixture");
        Path wav = Files.writeString(directory.resolve("audio.wav"), "fixture");
        var calls = new ArrayList<Double>();
        var initial = recognizer(settings, calls, true).recognize(wav, 30, null);
        assertThat(calls).containsExactly(0.0, 10.0, 20.0);
        assertThat(initial.allSegmentsFailed()).isFalse();
        assertThat(initial.issues()).singleElement().satisfies(issue -> {
            assertThat(issue.startSeconds()).isEqualTo(10);
            assertThat(issue.endSeconds()).isEqualTo(20);
        });

        calls.clear();
        var retry = recognizer(settings, calls, false).recognize(wav, 30, null);
        assertThat(calls).containsExactly(10.0);
        assertThat(retry.issues()).isEmpty();
        assertThat(retry.items()).extracting(SpeechRecognitionService.RecognizedItem::getStartTime)
                .containsExactly(0.0, 9.5, 10.0, 19.5, 20.0, 29.5);
        assertThat(retry.items()).extracting(SpeechRecognitionService.RecognizedItem::getEndTime)
                .containsExactly(0.5, 10.0, 10.5, 20.0, 20.5, 30.0);
    }

    private SpeechRecognitionService recognizer(AppProperties settings, List<Double> calls, boolean failMiddle) {
        return new SpeechRecognitionService(settings) {
            @Override List<double[]> detectSilence(Path audioPath, double duration) { return List.of(); }

            @Override List<RecognizedItem> recognizeSegment(Path audio, double duration, AudioSegment segment,
                                                           ExternalCallBudget budget) throws IOException {
                calls.add(segment.start);
                if (failMiddle && segment.start == 10) throw new IOException("simulated recognition failure");
                return List.of(cue(9.5, 10.4), cue(-0.1, 0.5));
            }
        };
    }

    private SpeechRecognitionService.RecognizedItem cue(double start, double end) {
        var item = new SpeechRecognitionService.RecognizedItem();
        item.setText("cross-boundary speech");
        item.setStartTime(start);
        item.setEndTime(end);
        return item;
    }
}
