package com.bili.translator.service;

import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Service
public class TaskAccessService {
    private static final int MAX_TICKETS = 2048;
    private final Map<String, Grant> grants = new HashMap<>();
    private final Clock clock;

    public TaskAccessService() {
        this(Clock.systemUTC());
    }

    TaskAccessService(Clock clock) {
        this.clock = clock;
    }

    public enum Purpose {
        PREVIEW(Duration.ofMinutes(15)), PROGRESS(Duration.ofSeconds(30));

        private final Duration ttl;

        Purpose(Duration ttl) {
            this.ttl = ttl;
        }
    }

    public record Ticket(String id, long expiresIn) {}
    private record Grant(String taskId, Purpose purpose, Instant deadline) {}

    public synchronized Ticket issue(String taskId, Purpose purpose) {
        Instant now = clock.instant();
        grants.values().removeIf(grant -> !grant.deadline().isAfter(now));
        if (grants.size() >= MAX_TICKETS) return null;

        String id = UUID.randomUUID().toString();
        grants.put(id, new Grant(taskId, purpose, now.plus(purpose.ttl)));
        return new Ticket(id, purpose.ttl.toSeconds());
    }

    public synchronized boolean permits(String id, String taskId, Purpose purpose) {
        Grant grant = grants.get(id);
        if (grant == null) return false;
        if (!grant.deadline().isAfter(clock.instant())) {
            grants.remove(id);
            return false;
        }
        if (!grant.taskId().equals(taskId) || grant.purpose() != purpose) return false;
        if (purpose == Purpose.PROGRESS) grants.remove(id);
        return true;
    }

    public synchronized void revoke(String taskId) {
        grants.values().removeIf(grant -> grant.taskId().equals(taskId));
    }
}
