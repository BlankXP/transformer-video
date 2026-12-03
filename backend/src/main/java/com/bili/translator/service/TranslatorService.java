package com.bili.translator.service;

import com.bili.translator.config.AppProperties;
import com.bili.translator.model.SubtitleEntry;
import com.bili.translator.model.TaskIssue;
import com.bili.translator.model.TaskStage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import java.util.regex.Matcher;

@Service
public class TranslatorService {
    private static final Logger log = LoggerFactory.getLogger(TranslatorService.class);
    private static final int BATCH_SIZE = 50;
    private static final int MAX_BATCH_CHARS = 20_000;
    private static final int MAX_RESPONSE_BYTES = 512 * 1024;
    private static final MediaType JSON = MediaType.get("application/json");
    private final AppProperties properties;
    private final OkHttpClient httpClient = new OkHttpClient.Builder().connectTimeout(Duration.ofSeconds(15))
            .readTimeout(Duration.ofSeconds(60))
            .callTimeout(Duration.ofSeconds(60)).retryOnConnectionFailure(false).followRedirects(false).build();
    private final ObjectMapper mapper = new ObjectMapper();

    public TranslatorService(AppProperties properties) {
        this.properties = properties;
    }

    public record TranslationReport(List<TranslatedItem> items, List<TaskIssue> issues) {}
    private record Cue(String start, String end, String text) {}

    public TranslationReport translate(List<SpeechRecognitionService.RecognizedItem> items, String targetLanguage,
                                       List<SubtitleEntry> previous, BiConsumer<Float, String> progress)
            throws InterruptedException {
        Map<Cue, String> translations = new HashMap<>();
        if (previous != null) {
            for (SubtitleEntry entry : previous) {
                if (entry.getTranslatedText() != null && !entry.getTranslatedText().isBlank()) {
                    translations.put(new Cue(entry.getStartTime(), entry.getEndTime(), entry.getSourceText()), entry.getTranslatedText());
                }
            }
        }
        List<SpeechRecognitionService.RecognizedItem> pending = items.stream()
                .filter(item -> item.getText() != null && !item.getText().isBlank()
                        && item.getText().length() <= 4_000 && !translations.containsKey(cue(item)))
                .toList();
        var budget = new ExternalCallBudget(Duration.ofMinutes(20), 120);
        boolean primaryAvailable = configured(properties.getDashscopeApiKey());
        boolean fallbackAvailable = configured(properties.getOpenrouterApiKey());
        String failureCode = "translation_unavailable";

        for (int i = 0; i < pending.size() && (primaryAvailable || fallbackAvailable); ) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            int end = i;
            int characters = 0;
            while (end < pending.size() && end - i < BATCH_SIZE
                    && characters + pending.get(end).getText().length() <= MAX_BATCH_CHARS) {
                characters += pending.get(end++).getText().length();
            }
            List<SpeechRecognitionService.RecognizedItem> batch = pending.subList(i, end);
            try {
                if (primaryAvailable) {
                    try {
                        translatePrimary(batch, targetLanguage, budget, translations);
                    } catch (ProviderFailure e) {
                        if (e.kind == FailureKind.RATE_LIMITED) failureCode = "translation_rate_limited";
                        primaryAvailable = e.kind == FailureKind.INVALID_RESULT;
                        if (fallbackAvailable) {
                            List<SpeechRecognitionService.RecognizedItem> missing = batch.stream()
                                    .filter(item -> !translations.containsKey(cue(item))).toList();
                            if (!missing.isEmpty()) translateFallback(missing, targetLanguage, budget, translations);
                        }
                    }
                } else {
                    translateFallback(batch, targetLanguage, budget, translations);
                }
            } catch (ExternalCallBudget.Exhausted e) {
                failureCode = "translation_budget";
                break;
            } catch (ProviderFailure e) {
                if (e.kind == FailureKind.RATE_LIMITED) failureCode = "translation_rate_limited";
                fallbackAvailable = e.kind == FailureKind.INVALID_RESULT;
                log.warn("翻译回退失败: type={}", e.kind);
            }
            i = end;
            if (progress != null) progress.accept(i / (float) pending.size(), "字幕翻译");
        }

        List<TranslatedItem> results = new ArrayList<>(items.size());
        List<TaskIssue> issues = new ArrayList<>();
        for (var item : items) {
            String translated = translations.get(cue(item));
            if (translated == null && item.getText() != null && !item.getText().isBlank()) {
                issues.add(new TaskIssue(TaskStage.TRANSLATING, failureCode, "该字幕暂无译文", item.getStartTime(), item.getEndTime()));
            }
            results.add(new TranslatedItem(item.getText(), translated == null ? "" : translated, item.getStartTime(), item.getEndTime()));
        }
        return new TranslationReport(List.copyOf(results), List.copyOf(issues));
    }

    private void translatePrimary(List<SpeechRecognitionService.RecognizedItem> batch, String target,
                                  ExternalCallBudget budget, Map<Cue, String> translations) throws InterruptedException {
        try {
            putTranslations(batch, callPrimaryWithRetry(prompt(batch, target), batch.size(), budget), translations);
        } catch (ProviderFailure e) {
            if (e.kind != FailureKind.INVALID_RESULT || batch.size() == 1) throw e;
            int middle = batch.size() / 2;
            boolean missing = false;
            for (var part : List.of(batch.subList(0, middle), batch.subList(middle, batch.size()))) {
                try {
                    putTranslations(part, callPrimaryWithRetry(prompt(part, target), part.size(), budget), translations);
                } catch (ProviderFailure splitFailure) {
                    if (splitFailure.kind != FailureKind.INVALID_RESULT) throw splitFailure;
                    missing = true;
                }
            }
            if (missing) throw new ProviderFailure(FailureKind.INVALID_RESULT);
        }
    }

    private List<String> callPrimaryWithRetry(String prompt, int count, ExternalCallBudget budget)
            throws InterruptedException {
        try {
            return callModel(false, prompt, count, budget.claim(Duration.ofSeconds(60)));
        } catch (ProviderFailure e) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (e.kind == FailureKind.RATE_LIMITED) {
                long delay = e.retryAfterSeconds;
                // 优先切到回退服务，避免为供应商的长冷却时间占用工作线程。
                if (delay > 5 || budget.timeLeft(Duration.ofSeconds(10)).compareTo(Duration.ofSeconds(delay)) <= 0) {
                    throw e;
                }
                TimeUnit.SECONDS.sleep(delay);
            } else if (e.kind != FailureKind.TRANSIENT) {
                throw e;
            }
            return callModel(false, prompt, count, budget.claim(Duration.ofSeconds(60)));
        }
    }

    private void translateFallback(List<SpeechRecognitionService.RecognizedItem> batch, String target,
                                   ExternalCallBudget budget, Map<Cue, String> translations) {
        putTranslations(batch, callModel(true, prompt(batch, target), batch.size(),
                budget.claim(Duration.ofSeconds(60))), translations);
    }

    private static Cue cue(SpeechRecognitionService.RecognizedItem item) {
        return new Cue(SubtitleGenerator.secondsToSrtTime(item.getStartTime()),
                SubtitleGenerator.secondsToSrtTime(item.getEndTime()), item.getText());
    }

    private static void putTranslations(List<SpeechRecognitionService.RecognizedItem> batch, List<String> output,
                                        Map<Cue, String> translations) {
        if (output.size() != batch.size() || output.stream().anyMatch(text -> text == null || text.isBlank())) {
            throw new ProviderFailure(FailureKind.INVALID_RESULT);
        }
        for (int i = 0; i < batch.size(); i++) translations.put(cue(batch.get(i)), output.get(i));
    }

    private static String prompt(List<SpeechRecognitionService.RecognizedItem> batch, String target) {
        StringBuilder numbered = new StringBuilder("翻译为 " + target + "。自动识别源语言。每行保留 [编号]，只输出译文。\n");
        for (int i = 0; i < batch.size(); i++) {
            numbered.append('[').append(i + 1).append("] ").append(batch.get(i).getText()).append('\n');
        }
        return numbered.toString();
    }

    private static boolean configured(String apiKey) {
        return apiKey != null && !apiKey.isBlank();
    }

    List<String> callModel(boolean fallback, String prompt, int expectedCount, Duration timeLimit) {
        var body = mapper.createObjectNode().put("model", fallback ? properties.getOpenrouterModel() : properties.getTranslationModel());
        var container = fallback ? body : body.putObject("input");
        container.putArray("messages").addObject().put("role", "user").put("content", prompt);
        if (!fallback) body.putObject("parameters").put("result_format", "message");
        var request = new Request.Builder()
                .url(fallback ? "https://openrouter.ai/api/v1/chat/completions"
                        : properties.getDashscopeHttpBaseUrl().replaceFirst("/+$", "") + "/services/aigc/text-generation/generation")
                .header("Authorization", "Bearer " + (fallback ? properties.getOpenrouterApiKey() : properties.getDashscopeApiKey()))
                .post(RequestBody.create(body.toString(), JSON)).build();
        var call = httpClient.newCall(request);
        call.timeout().timeout(Math.max(1, timeLimit.toMillis()), TimeUnit.MILLISECONDS);

        try (Response response = call.execute()) {
            int code = response.code();
            if (code == 429) throw new ProviderFailure(FailureKind.RATE_LIMITED, retryAfterSeconds(response));
            if (!response.isSuccessful()) {
                throw new ProviderFailure(code == 408 || code >= 500
                        ? FailureKind.TRANSIENT : FailureKind.PERMANENT);
            }
            if (response.body() == null) throw new ProviderFailure(FailureKind.INVALID_RESULT);
            var source = response.body().source();
            if (source.request(MAX_RESPONSE_BYTES + 1L)) throw new ProviderFailure(FailureKind.INVALID_RESULT);
            JsonNode json = mapper.readTree(source.readByteArray());
            if (json == null) throw new ProviderFailure(FailureKind.INVALID_RESULT);
            if (fallback ? json.hasNonNull("error") : json.hasNonNull("code")) {
                throw new ProviderFailure(FailureKind.PERMANENT);
            }
            JsonNode choices = (fallback ? json : json.path("output")).path("choices");
            try {
                return parseTranslated(choices.path(0).path("message").path("content").asText(), expectedCount);
            } catch (IllegalStateException e) {
                throw new ProviderFailure(FailureKind.INVALID_RESULT);
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new ProviderFailure(FailureKind.INVALID_RESULT);
        } catch (IOException e) {
            throw new ProviderFailure(FailureKind.TRANSIENT);
        }
    }

    private static long retryAfterSeconds(Response response) {
        String value = response.header("Retry-After");
        if (value == null) return 1;
        try {
            return Math.max(1, Long.parseLong(value.strip()));
        } catch (NumberFormatException e) {
            try {
                var retryAt = java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME);
                return Math.max(1, Duration.between(java.time.Instant.now(), retryAt.toInstant()).toSeconds() + 1);
            } catch (java.time.format.DateTimeParseException ignored) {
                return 1;
            }
        }
    }

    enum FailureKind { PERMANENT, TRANSIENT, INVALID_RESULT, RATE_LIMITED }

    static final class ProviderFailure extends RuntimeException {
        private final FailureKind kind;
        private final long retryAfterSeconds;

        ProviderFailure(FailureKind kind) {
            this(kind, 0);
        }

        ProviderFailure(FailureKind kind, long retryAfterSeconds) {
            super("翻译服务调用失败");
            this.kind = kind;
            this.retryAfterSeconds = retryAfterSeconds;
        }
    }

    private static final Pattern NUMBERED_LINE = Pattern.compile("^\\[(\\d+)\\]\\s*(.*)$");

    static List<String> parseTranslated(String text, int expectedCount) {
        Map<Integer, String> byIndex = new TreeMap<>();
        Integer current = null;

        for (String rawLine : text.trim().split("\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            Matcher matcher = NUMBERED_LINE.matcher(line);
            if (matcher.matches()) {
                int index;
                try {
                    index = Integer.parseInt(matcher.group(1));
                } catch (NumberFormatException e) {
                    continue;
                }
                if (byIndex.containsKey(index)) {
                    log.warn("翻译结果出现重复编号 {}，保留首次出现的内容", index);
                    continue;
                }
                current = index;
                byIndex.put(index, matcher.group(2).trim());
            } else if (current != null) {
                // 模型把同一条译文折成多行，续接到上一条
                byIndex.merge(current, " " + line, String::concat);
            }
        }

        List<Integer> missing = new ArrayList<>();
        for (int i = 1; i <= expectedCount; i++) {
            String value = byIndex.get(i);
            if (value == null || value.isBlank()) {
                missing.add(i);
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(
                "翻译结果与请求不匹配：期望 " + expectedCount + " 条，缺失或为空编号 " + missing);
        }
        if (byIndex.size() > expectedCount) {
            log.warn("翻译结果含多余编号（期望 {} 条，实得 {} 条），按 1..{} 取值",
                expectedCount, byIndex.size(), expectedCount);
        }

        List<String> results = new ArrayList<>(expectedCount);
        for (int i = 1; i <= expectedCount; i++) {
            results.add(byIndex.get(i));
        }
        return results;
    }

    public static class TranslatedItem {
        private final String text;
        private final String translatedText;
        private final double startTime;
        private final double endTime;

        public TranslatedItem(String text, String translatedText, double startTime, double endTime) {
            this.text = text;
            this.translatedText = translatedText;
            this.startTime = startTime;
            this.endTime = endTime;
        }

        public String getText() { return text; }
        public String getTranslatedText() { return translatedText; }
        public double getStartTime() { return startTime; }
        public double getEndTime() { return endTime; }
    }
}
