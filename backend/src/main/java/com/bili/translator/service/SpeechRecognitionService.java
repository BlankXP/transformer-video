package com.bili.translator.service;

import com.alibaba.dashscope.audio.asr.recognition.Recognition;
import com.alibaba.dashscope.audio.asr.recognition.RecognitionParam;
import com.alibaba.dashscope.audio.asr.recognition.RecognitionResult;
import com.alibaba.dashscope.common.ResultCallback;
import com.bili.translator.config.AppProperties;
import com.bili.translator.model.TaskIssue;
import com.fasterxml.jackson.core.type.TypeReference;
import java.io.IOException;
import java.nio.file.StandardCopyOption;
import com.bili.translator.util.ProcessRunner;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class SpeechRecognitionService {

    private static final Logger log = LoggerFactory.getLogger(SpeechRecognitionService.class);

    private final AppProperties appProperties;
    private final ObjectMapper objectMapper;
    private final ExecutorService recognitionCalls = new ThreadPoolExecutor(0, 8, 60, TimeUnit.SECONDS,
            new SynchronousQueue<>(), runnable -> {
                Thread thread = new Thread(runnable, "speech-recognition");
                thread.setDaemon(true);
                return thread;
            });

    public SpeechRecognitionService(AppProperties appProperties) {
        this.appProperties = appProperties;
        this.objectMapper = new ObjectMapper();
    }

    @PreDestroy
    void stopRecognitionCalls() {
        recognitionCalls.shutdownNow();
    }

    public record RecognitionReport(List<RecognizedItem> items, List<TaskIssue> issues) {}

    public RecognitionReport recognize(Path audioPath, BiConsumer<Float, String> progress) throws Exception {
        double duration = getAudioDuration(audioPath);
        if (!Double.isFinite(duration) || duration <= 0 || duration > appProperties.getMaxVideoDuration() + 1) {
            throw new IOException("音频时长无效");
        }
        int segmentSeconds = appProperties.getAudioSegmentDuration();
        List<AudioSegment> segments = splitSegments(detectActiveSegments(audioPath, duration), segmentSeconds);
        if (segments.isEmpty()) return new RecognitionReport(List.of(), List.of());
        if (appProperties.getDashscopeApiKey() == null || appProperties.getDashscopeApiKey().isBlank()) {
            throw new IllegalStateException("语音识别服务未配置");
        }

        var budget = new ExternalCallBudget(Duration.ofMinutes(45), 120);
        List<RecognizedItem> items = new ArrayList<>();
        List<TaskIssue> issues = new ArrayList<>();
        for (int i = 0; i < segments.size(); i++) {
            AudioSegment segment = segments.get(i);
            Path cache = audioPath.resolveSibling("asr-" + Double.toHexString(segment.start) + "-" + Double.toHexString(segment.end) + ".json");
            try {
                List<RecognizedItem> result = readSegment(cache);
                if (result == null) {
                    budget.timeLeft(Duration.ofSeconds(1));
                    result = recognizeSegment(audioPath, duration, segment, budget);
                    writeSegment(cache, result);
                }
                items.addAll(result);
            } catch (InterruptedException | FileManager.DiskBudgetExceeded e) {
                throw e;
            } catch (Exception e) {
                log.warn("语音片段处理失败: segment={}, error={}", i + 1, e.getClass().getSimpleName());
                String code = e instanceof ExternalCallBudget.Exhausted ? "asr_budget" : "asr_segment_failed";
                issues.add(new TaskIssue("recognizing", code, "该时段未完成语音识别", segment.start, segment.end));
            }
            if (progress != null) progress.accept((i + 1f) / segments.size(), "语音识别 " + (i + 1) + "/" + segments.size());
        }
        return new RecognitionReport(List.copyOf(items), List.copyOf(issues));
    }

    static List<AudioSegment> splitSegments(List<AudioSegment> segments, int maximumSeconds) {
        if (maximumSeconds <= 0) throw new IllegalArgumentException("分段时长必须为正数");
        var bounded = new ArrayList<AudioSegment>();
        for (AudioSegment segment : segments) {
            for (double start = segment.start; start < segment.end; start += maximumSeconds) {
                bounded.add(new AudioSegment(start, Math.min(start + maximumSeconds, segment.end)));
            }
        }
        return bounded;
    }

    private List<RecognizedItem> recognizeSegment(Path audio, double duration, AudioSegment segment,
                                                    ExternalCallBudget budget) throws Exception {
        boolean complete = segment.start == 0 && segment.end == duration;
        Path input = complete ? audio : Files.createTempFile(audio.getParent(), "asr-cut-", ".wav");
        try {
            if (!complete) {
                var cut = ProcessRunner.run(List.of("ffmpeg", "-nostdin", "-y", "-protocol_whitelist", "file,pipe",
                        "-ss", Double.toString(segment.start), "-i", audio.toString(),
                        "-t", Double.toString(segment.end - segment.start), "-ar", "16000", "-ac", "1", input.toString()),
                        budget.timeLeft(Duration.ofSeconds(120)));
                if (!cut.isSuccess() || Files.size(input) == 0) throw new IOException("音频分段失败");
            }
            List<RecognizedItem> result;
            try {
                result = callRecognitionApi(input, budget);
            } catch (IOException e) {
                result = callRecognitionApi(input, budget);
            }
            for (RecognizedItem item : result) {
                item.setStartTime(item.getStartTime() + segment.start);
                item.setEndTime(item.getEndTime() + segment.start);
            }
            return result;
        } finally {
            if (!complete) {
                try {
                    Files.deleteIfExists(input);
                } catch (IOException e) {
                    log.warn("音频片段临时文件待清理", e);
                }
            }
        }
    }

    private List<RecognizedItem> readSegment(Path path) {
        if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            return objectMapper.readValue(path.toFile(), new TypeReference<>() {});
        } catch (IOException e) {
            return null;
        }
    }

    private void writeSegment(Path path, List<RecognizedItem> items) throws IOException {
        Path temp = Files.createTempFile(path.getParent(), "asr-cache-", ".tmp");
        try {
            objectMapper.writeValue(temp.toFile(), items);
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private List<AudioSegment> detectActiveSegments(Path audioPath, double totalDuration) {
        List<double[]> silenceRanges = detectSilence(audioPath, totalDuration);
        if (silenceRanges.isEmpty()) {
            List<AudioSegment> segments = new ArrayList<>();
            segments.add(new AudioSegment(0, totalDuration));
            return segments;
        }

        List<AudioSegment> activeSegments = new ArrayList<>();
        double prevEnd = 0;

        for (double[] silence : silenceRanges) {
            double silenceStart = silence[0];
            double silenceEnd = silence[1];

            if (silenceStart > prevEnd + 0.05) {
                activeSegments.add(new AudioSegment(prevEnd, silenceStart));
            }
            prevEnd = silenceEnd;
        }

        if (prevEnd < totalDuration - 0.05) {
            activeSegments.add(new AudioSegment(prevEnd, totalDuration));
        }

        for (AudioSegment seg : activeSegments) {
            log.info("有声音片段: start={}s, end={}s, duration={}s",
                String.format("%.2f", seg.start),
                String.format("%.2f", seg.end),
                String.format("%.2f", seg.end - seg.start));
        }

        return activeSegments;
    }

    private List<double[]> detectSilence(Path audioPath, double totalDuration) {
        List<double[]> silenceRanges = new ArrayList<>();
        double silenceDuration = Math.min(30, Math.max(0.05, totalDuration - 0.05));
        double noiseDb = -50;

        try {
            List<Double> silenceStarts = new ArrayList<>();
            List<Double> silenceEnds = new ArrayList<>();

            Pattern startPattern = Pattern.compile("silence_start:\\s*(\\d+\\.?\\d*)");
            Pattern endPattern = Pattern.compile("silence_end:\\s*(\\d+\\.?\\d*)");

            var probe = ProcessRunner.run(
                List.of("ffmpeg", "-nostdin", "-protocol_whitelist", "file,pipe", "-i", audioPath.toString(),
                    "-af", "silencedetect=noise=" + noiseDb + "dB:d=" + silenceDuration,
                    "-f", "null", "-"),
                Duration.ofSeconds((long) appProperties.getMaxVideoDuration() * 2 + 600),
                line -> {
                    Matcher startMatcher = startPattern.matcher(line);
                    if (startMatcher.find()) {
                        silenceStarts.add(Double.parseDouble(startMatcher.group(1)));
                    }
                    Matcher endMatcher = endPattern.matcher(line);
                    if (endMatcher.find()) {
                        silenceEnds.add(Double.parseDouble(endMatcher.group(1)));
                    }
                });

            if (!probe.isSuccess()) return List.of();
            for (int i = 0; i < silenceStarts.size(); i++) {
                double start = Math.min(totalDuration, silenceStarts.get(i));
                double end = (i < silenceEnds.size()) ? Math.min(totalDuration, silenceEnds.get(i)) : totalDuration;
                silenceRanges.add(new double[]{start, end});
                log.debug("静音区间: start={}s, end={}s", String.format("%.2f", start), String.format("%.2f", end));
            }

            log.info("检测到{}个静音区间", silenceRanges.size());
        } catch (FileManager.DiskBudgetExceeded e) {
            throw e;
        } catch (Exception e) {
            log.warn("静音检测失败，将按完整音频处理: {}", e.getClass().getSimpleName());
            return Collections.emptyList();
        }

        return silenceRanges;
    }

    private List<RecognizedItem> callRecognitionApi(Path audioPath, ExternalCallBudget budget) throws Exception {
        long bytes = Files.size(audioPath);
        int pushIntervalMs = Math.max(0, appProperties.getAsrPushIntervalMs());
        long frameCount = (bytes + 3199) / 3200;
        Duration deadline = Duration.ofSeconds(Math.max(300, bytes / 32000 + 120))
                .plusMillis(frameCount * pushIntervalMs);
        Recognition recognizer = new Recognition();
        return executeRecognition(() -> recognizeUntilComplete(recognizer, audioPath, pushIntervalMs),
                () -> cancelRecognition(recognizer), budget.claim(deadline));
    }

    <T> T executeRecognition(Callable<T> recognition, Runnable cancelConnection, Duration deadline) throws Exception {
        Future<T> call = recognitionCalls.submit(recognition);
        try {
            return call.get(deadline.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            cancelConnection.run();
            throw new TimeoutException("语音识别超时（" + deadline.toSeconds() + " 秒）");
        } catch (InterruptedException e) {
            call.cancel(true);
            cancelConnection.run();
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception exception) throw exception;
            throw e;
        }
    }

    private void cancelRecognition(Recognition recognizer) {
        try {
            var duplex = recognizer.getDuplexApi();
            if (duplex != null) duplex.cancel();
        } catch (Exception e) {
            log.debug("取消语音识别连接失败", e);
        }
    }

    private List<RecognizedItem> recognizeUntilComplete(Recognition recognizer, Path audioPath, int pushIntervalMs) throws Exception {
        List<RecognizedItem> results = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Exception> errorRef = new AtomicReference<>();

        RecognitionParam param = RecognitionParam.builder()
            .apiKey(appProperties.getDashscopeApiKey())
            .model(appProperties.getAsrModel())
            .format("wav")
            .sampleRate(16000)
            .build();

        log.debug("调用语音识别API(流式回调, 自动检测语言): model={}, file={}", appProperties.getAsrModel(), audioPath);

        ResultCallback<RecognitionResult> callback = new ResultCallback<RecognitionResult>() {
            @Override
            public void onEvent(RecognitionResult result) {
                if (result.isSentenceEnd()) {
                    RecognizedItem item = new RecognizedItem();
                    item.setText(result.getSentence().getText());
                    item.setStartTime(result.getSentence().getBeginTime() / 1000.0);
                    item.setEndTime(result.getSentence().getEndTime() / 1000.0);
                    results.add(item);
                }
            }

            @Override
            public void onComplete() {
                log.debug("语音识别回调完成");
                latch.countDown();
            }

            @Override
            public void onError(Exception e) {
                log.warn("语音识别回调出错: {}", e.getClass().getSimpleName());
                errorRef.set(e);
                latch.countDown();
            }
        };

        try {
            recognizer.call(param, callback);

            try (FileInputStream fis = new FileInputStream(audioPath.toFile())) {
                byte[] buffer = new byte[3200];
                int bytesRead;
                while ((bytesRead = fis.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    if (errorRef.get() != null) throw new IllegalStateException("语音识别失败", errorRef.get());
                    ByteBuffer byteBuffer = bytesRead < buffer.length
                        ? ByteBuffer.wrap(buffer, 0, bytesRead)
                        : ByteBuffer.wrap(buffer);
                    recognizer.sendAudioFrame(byteBuffer);
                    buffer = new byte[3200];
                    if (pushIntervalMs > 0) {
                        Thread.sleep(pushIntervalMs);
                    }
                }
            }

            recognizer.stop();

            latch.await();

            if (errorRef.get() != null) {
                throw new RuntimeException("语音识别失败", errorRef.get());
            }

            log.info("语音识别完成, 共{}条句子", results.size());
            return List.copyOf(results);
        } finally {
            // call() 失败时 duplexApi 可能为 null，直接调 close 会把原始异常覆盖成 NPE，
            // 排查时只看到空指针、看不到真实原因（比如 apiKey 无效或网络不可达）
            try {
                var duplexApi = recognizer.getDuplexApi();
                if (duplexApi != null) {
                    duplexApi.close(1000, "bye");
                }
            } catch (Exception e) {
                log.debug("关闭语音识别连接失败: {}", e.getMessage());
            }
        }
    }

    private double getAudioDuration(Path audioPath) throws Exception {
        ProcessRunner.ProcessResult result = ProcessRunner.run(
            List.of("ffprobe", "-v", "quiet", "-protocol_whitelist", "file,pipe", "-print_format", "json", "-show_format", audioPath.toString()),
            Duration.ofSeconds(30));

        if (!result.isSuccess()) throw new IOException("无法验证音频时长");
        JsonNode root = objectMapper.readTree(result.output());
        double duration = root.path("format").path("duration").asDouble();
        log.debug("获取音频时长: path={}, duration={}s", audioPath, duration);
        return duration;
    }

    static class AudioSegment {
        final double start;
        final double end;

        AudioSegment(double start, double end) {
            this.start = start;
            this.end = end;
        }
    }

    public static class RecognizedItem {
        private String text;
        private double startTime;
        private double endTime;

        public String getText() {
            return text;
        }

        public void setText(String text) {
            this.text = text;
        }

        public double getStartTime() {
            return startTime;
        }

        public void setStartTime(double startTime) {
            this.startTime = startTime;
        }

        public double getEndTime() {
            return endTime;
        }

        public void setEndTime(double endTime) {
            this.endTime = endTime;
        }
    }
}
