package com.bili.translator.websocket;

import com.bili.translator.config.WsAuthInterceptor;
import com.bili.translator.pipeline.PipelineProcessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import jakarta.websocket.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.standard.StandardWebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Component
public class ProgressWebSocketHandler extends TextWebSocketHandler {
    private static final Logger log = LoggerFactory.getLogger(ProgressWebSocketHandler.class);
    private final Semaphore connections = new Semaphore(128);
    private final Map<String, List<Delivery>> active = new ConcurrentHashMap<>();
    private final ObjectMapper mapper = new ObjectMapper();
    private final PipelineProcessor processor;
    private final ThreadPoolExecutor senders = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), action -> {
                Thread thread = new Thread(action, "progress-ws");
                thread.setDaemon(true);
                return thread;
            });

    public ProgressWebSocketHandler(@Lazy PipelineProcessor processor) {
        this.processor = processor;
    }

    @PreDestroy
    void shutdown() {
        senders.shutdownNow();
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws IOException {
        String taskId = taskId(session);
        if (taskId == null || !connections.tryAcquire()) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        if (session instanceof StandardWebSocketSession standard) {
            Session nativeSession = standard.getNativeSession(Session.class);
            if (nativeSession != null) nativeSession.getUserProperties().put("org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT", 5_000L);
        }
        var delivery = new Delivery(session);
        active.compute(taskId, (id, current) -> {
            var task = processor.getTaskStatus(id);
            if (task == null) return current;
            List<Delivery> list = current == null ? new ArrayList<>() : current;
            list.add(delivery);
            delivery.offer(message(id, task.getStage(), task.getProgress(), task.getMessage()));
            return list;
        });
        if (!delivery.registered) {
            connections.release();
            session.close(CloseStatus.POLICY_VIOLATION);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        String taskId = taskId(session);
        if (taskId == null) return;
        active.computeIfPresent(taskId, (id, list) -> {
            if (list.removeIf(delivery -> delivery.session == session)) connections.release();
            return list.isEmpty() ? null : list;
        });
    }

    public void sendProgress(String taskId, String stage, double progress, String text) {
        active.computeIfPresent(taskId, (id, list) -> {
            TextMessage update = message(id, stage, progress, text);
            for (Delivery delivery : list) delivery.offer(update);
            return list;
        });
    }

    private TextMessage message(String id, String stage, double progress, String text) {
        try {
            return new TextMessage(mapper.writeValueAsString(Map.of(
                    "task_id", id, "stage", stage, "progress", progress, "message", text)));
        } catch (IOException e) {
            log.warn("无法序列化任务进度");
            return null;
        }
    }

    private String taskId(WebSocketSession session) {
        return (String) session.getAttributes().get(WsAuthInterceptor.TASK_ID_ATTRIBUTE);
    }

    private final class Delivery {
        private final WebSocketSession session;
        private TextMessage pending;
        private boolean writing;
        private boolean registered;

        private Delivery(WebSocketSession session) {
            this.session = session;
        }

        private synchronized void offer(TextMessage update) {
            registered = true;
            if (update == null) return;
            pending = update;
            if (writing) return;
            writing = true;
            try {
                senders.execute(this::flush);
            } catch (RejectedExecutionException e) {
                writing = false;
            }
        }

        private void flush() {
            try {
                while (true) {
                    TextMessage message;
                    synchronized (this) {
                        message = pending;
                        pending = null;
                        if (message == null) {
                            writing = false;
                            return;
                        }
                    }
                    if (!session.isOpen()) return;
                    session.sendMessage(message);
                }
            } catch (IOException | RuntimeException e) {
                log.debug("进度连接中断: type={}", e.getClass().getSimpleName());
                try {
                    session.close(CloseStatus.SERVER_ERROR);
                } catch (IOException ignored) {
                    // 连接已断开。
                }
            }
        }
    }
}
