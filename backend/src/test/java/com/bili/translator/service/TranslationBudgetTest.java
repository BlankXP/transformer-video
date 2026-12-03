package com.bili.translator.service;

import com.bili.translator.config.AppProperties;
import com.bili.translator.model.SubtitleEntry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;

class TranslationBudgetTest {
    @Test
    void longProviderCooldownImmediatelyUsesTheFallback() throws Exception {
        var props = configured();
        props.setOpenrouterApiKey("fixture");
        var calls = new java.util.ArrayList<Boolean>();
        var service = new TranslatorService(props) {
            @Override List<String> callModel(boolean fallback, String prompt, int count, Duration timeout) {
                calls.add(fallback);
                if (!fallback) throw new ProviderFailure(FailureKind.RATE_LIMITED, 120);
                return Collections.nCopies(count, "fallback translation");
            }
        };
        var report = service.translate(List.of(source(0)), "en", null, null);
        assertThat(calls).containsExactly(false, true);
        assertThat(report.issues()).isEmpty();
        assertThat(report.items().get(0).getTranslatedText()).isEqualTo("fallback translation");
    }

    @Test
    void credentialRejectionStopsTheProviderWithoutSplittingOrRetrying() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        var service = new TranslatorService(configured()) {
            @Override List<String> callModel(boolean fallback, String prompt, int count, Duration timeout) {
                calls.incrementAndGet();
                throw new ProviderFailure(FailureKind.PERMANENT);
            }
        };
        var report = service.translate(IntStream.range(0, 130).mapToObj(this::source).toList(), "en", null, null);
        assertThat(calls).hasValue(1);
        assertThat(report.issues()).hasSize(130);
    }

    @Test
    void retriesOnlyMissingCuesAndBoundsSplitsForMalformedOutput() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        var service = new TranslatorService(configured()) {
            @Override List<String> callModel(boolean fallback, String prompt, int count, Duration timeout) {
                calls.incrementAndGet();
                assertThat(prompt).doesNotContain("source 0\n");
                if (count > 1) throw new ProviderFailure(FailureKind.INVALID_RESULT);
                return Collections.nCopies(count, "new translation");
            }
        };
        var previous = new SubtitleEntry();
        previous.setSourceText("source 0");
        previous.setStartTime("00:00:00,000");
        previous.setEndTime("00:00:01,000");
        previous.setTranslatedText("preserved");
        var report = service.translate(List.of(source(0), source(1), source(2)), "en", List.of(previous), null);
        assertThat(calls).hasValue(3);
        assertThat(report.issues()).isEmpty();
        assertThat(report.items()).extracting(TranslatorService.TranslatedItem::getTranslatedText)
                .containsExactly("preserved", "new translation", "new translation");
    }

    private AppProperties configured() {
        var props = new AppProperties();
        props.setDashscopeApiKey("test-fixture");
        return props;
    }

    private SpeechRecognitionService.RecognizedItem source(int index) {
        var cue = new SpeechRecognitionService.RecognizedItem();
        cue.setText("source " + index);
        cue.setStartTime(index);
        cue.setEndTime(index + 1);
        return cue;
    }
}
