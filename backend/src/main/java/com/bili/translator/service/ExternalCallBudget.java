package com.bili.translator.service;

import java.time.Duration;

final class ExternalCallBudget {
    private final long deadline;
    private final int maximumCalls;
    private int calls;

    ExternalCallBudget(Duration duration, int maximumCalls) {
        this.deadline = System.nanoTime() + duration.toNanos();
        this.maximumCalls = maximumCalls;
    }

    Duration claim(Duration perCallLimit) {
        Duration timeout = timeLeft(perCallLimit);
        calls++;
        return timeout;
    }

    Duration timeLeft(Duration limit) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0 || calls >= maximumCalls) throw new Exhausted();
        return Duration.ofNanos(Math.min(remaining, limit.toNanos()));
    }

    static final class Exhausted extends RuntimeException {
        Exhausted() { super("外部服务调用预算已用完"); }
    }
}
