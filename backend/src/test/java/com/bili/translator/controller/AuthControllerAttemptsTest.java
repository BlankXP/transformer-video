package com.bili.translator.controller;

import org.junit.jupiter.api.Test;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import static org.assertj.core.api.Assertions.assertThat;

class AuthControllerAttemptsTest {
    private static final long NOW = 1_700_000_000_000L;

    @Test
    void concurrentFailuresShareOneLockout() throws Exception {
        var attempts = new AuthController.LoginAttempts(8);
        var workers = Executors.newFixedThreadPool(8);
        try {
            var requests = IntStream.range(0, 20)
                    .<Callable<Long>>mapToObj(index -> () -> attempts.record("same", NOW, false)).toList();
            int allowed = 0;
            for (var result : workers.invokeAll(requests)) if (result.get() == 0) allowed++;
            assertThat(allowed).isEqualTo(5);
            assertThat(attempts.record("same", NOW + 1000, true)).isEqualTo(299);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void capacityAndTtlDoNotDiscardAnActiveLock() {
        var attempts = new AuthController.LoginAttempts(2);
        attempts.record("old", NOW, false);
        for (int i = 0; i < 5; i++) attempts.record("locked", NOW + 3_590_000, false);
        assertThat(attempts.record("new", NOW + 3_595_000, false)).isPositive();
        assertThat(attempts.record("new", NOW + 3_660_000, false)).isZero();
        assertThat(attempts.record("locked", NOW + 3_660_000, true)).isPositive();
    }
}
