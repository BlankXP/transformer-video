package com.bili.translator.service;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static com.bili.translator.service.TaskAccessService.Purpose.PREVIEW;
import static com.bili.translator.service.TaskAccessService.Purpose.PROGRESS;
import static org.assertj.core.api.Assertions.assertThat;

class TaskAccessServiceTest {
    @Test
    void progressGrantIsSingleUseAndBoundToItsTaskAndPurpose() {
        TaskAccessService service = new TaskAccessService();
        var ticket = service.issue("task-a", PROGRESS);
        assertThat(service.permits(ticket.id(), "task-b", PROGRESS)).isFalse();
        assertThat(service.permits(ticket.id(), "task-a", PREVIEW)).isFalse();
        assertThat(service.permits(ticket.id(), "task-a", PROGRESS)).isTrue();
        assertThat(service.permits(ticket.id(), "task-a", PROGRESS)).isFalse();
    }

    @Test
    void previewGrantPermitsRepeatedRangesUntilExpiryOrRevocation() {
        var clock = new TestClock();
        TaskAccessService service = new TaskAccessService(clock);
        var ticket = service.issue("task-a", PREVIEW);
        assertThat(service.permits(ticket.id(), "task-a", PREVIEW)).isTrue();
        assertThat(service.permits(ticket.id(), "task-a", PREVIEW)).isTrue();
        clock.now = clock.now.plusSeconds(ticket.expiresIn());
        assertThat(service.permits(ticket.id(), "task-a", PREVIEW)).isFalse();

        var newTicket = service.issue("task-a", PREVIEW);
        service.revoke("task-a");
        assertThat(service.permits(newTicket.id(), "task-a", PREVIEW)).isFalse();
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.EPOCH;

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
