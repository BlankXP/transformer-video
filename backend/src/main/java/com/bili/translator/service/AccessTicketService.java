package com.bili.translator.service;

import com.bili.translator.model.TaskArtifact;
import org.springframework.stereotype.Service;

import java.nio.file.Path;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 一次性下载票据。
 *
 * <p>浏览器用 {@code <a href>} 直链下载时无法携带 Authorization 头，把长期 JWT 拼进 URL
 * 又会落进访问日志。这里换成「先用登录态申请一张短时票据，再用票据换文件」：
 * 票据是 122 bit UUID，不可枚举、只活 120 秒、用过一次立即失效。
 *
 * <p>票据里存的是服务端路径与文件名，不下发到浏览器。
 */
@Service
public class AccessTicketService {


    /** 票据有效期：只够浏览器发起一次下载 */
    private static final long TTL_SECONDS = 120;
    private static final long TTL_NANOS = TimeUnit.SECONDS.toNanos(TTL_SECONDS);

    private static final int MAX_TICKETS = 2048;

    private final Map<String, Ticket> tickets = new LinkedHashMap<>();

    public record Ticket(String taskId, TaskArtifact kind, Path path, long deadline) {
    }

    /** 申请票据，返回不可枚举的票据 ID */
    public synchronized String issue(String taskId, TaskArtifact kind, Path path) {
        long now = System.nanoTime();
        var pending = tickets.values().iterator();
        while (pending.hasNext() && now - pending.next().deadline() >= 0) pending.remove();
        if (tickets.size() >= MAX_TICKETS) return null;
        String id = UUID.randomUUID().toString();
        tickets.put(id, new Ticket(taskId, kind, path, now + TTL_NANOS));
        return id;
    }

    /**
     * 消费票据：取出即删除，保证「一个票据只能换一次文件」。
     *
     * @return null 表示票据不存在、已被使用或已过期
     */
    public synchronized Ticket consume(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        Ticket ticket = tickets.remove(id);
        if (ticket == null) {
            return null;
        }
        if (System.nanoTime() - ticket.deadline() >= 0) {
            return null;
        }
        return ticket;
    }

    public long ttlSeconds() {
        return TTL_SECONDS;
    }

}
