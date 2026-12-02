package com.bili.translator.service;

import com.bili.translator.config.AppProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class SpeechRecognitionDeadlineTest {
    @Test
    void closesTheConnectionAndReturnsWhenTheSdkStopDoesNotComplete() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            SpeechRecognitionService service = new SpeechRecognitionService(new AppProperties());
            var stopped = new CountDownLatch(1);
            var disconnected = new CompletableFuture<Void>();
            var enteredStop = new AtomicBoolean();
            try {
                assertThatThrownBy(() -> service.executeRecognition(() -> {
                    enteredStop.set(true);
                    try {
                        disconnected.join();
                    } finally {
                        stopped.countDown();
                    }
                    return null;
                }, () -> disconnected.complete(null), Duration.ofMillis(400)))
                        .isInstanceOf(TimeoutException.class);
                assertThat(enteredStop.get()).isTrue();
                assertThat(disconnected).isCompleted();
                assertThat(stopped.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(service.executeRecognition(() -> "next", () -> {}, Duration.ofSeconds(1))).isEqualTo("next");
            } finally {
                disconnected.complete(null);
                service.stopRecognitionCalls();
            }
        });
    }
}
