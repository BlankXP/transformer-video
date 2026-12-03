package com.bili.translator.controller;

import com.bili.translator.config.JwtAuthInterceptor;
import com.bili.translator.config.JwtAuthInterceptor.AllowWithoutJwt;
import com.bili.translator.model.ProcessRequest;
import com.bili.translator.model.TaskDetail;
import com.bili.translator.model.TaskArtifact;
import com.bili.translator.model.TaskPage;
import com.bili.translator.model.TaskProgress;
import com.bili.translator.pipeline.TaskStorageException;
import com.bili.translator.model.TaskSummary;
import com.bili.translator.pipeline.PipelineProcessor;
import com.bili.translator.service.TaskAccessService;
import com.bili.translator.util.ByteRange;
import com.bili.translator.util.VideoUrlValidator;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/video")
public class VideoController {

    private static final Logger log = LoggerFactory.getLogger(VideoController.class);

    private final PipelineProcessor processor;
    private final TaskAccessService taskAccess;

    public VideoController(PipelineProcessor processor, TaskAccessService taskAccess) {
        this.processor = processor;
        this.taskAccess = taskAccess;
    }

    @PostMapping("/process")
    public ResponseEntity<?> processVideo(@RequestBody ProcessRequest request) {
        if (request.getTargetLanguage() != null && request.getTargetLanguage().length() > 100) {
            return ResponseEntity.badRequest().body(Map.of("error", "目标语言过长", "code", "invalid_target_language"));
        }
        String normalizedUrl;
        try {
            normalizedUrl = VideoUrlValidator.validateAndNormalize(request.getUrl());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
        request.setUrl(normalizedUrl);

        PipelineProcessor.CreateResult created;
        try {
            created = processor.submit(request);
        } catch (PipelineProcessor.TaskRejectedException | TaskStorageException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", e.getMessage()));
        }
        if (created.alreadyExists()) {
            return ResponseEntity.ok(Map.of("task_id", created.taskId(), "already_exists", true));
        }
        return ResponseEntity.ok(Map.of("task_id", created.taskId()));
    }

    @GetMapping("/tasks")
    public ResponseEntity<List<TaskSummary>> listTasks() {
        return ResponseEntity.ok(processor.listPage(100, null).items());
    }

    @GetMapping("/tasks/page")
    public ResponseEntity<TaskPage> listTaskPage(@RequestParam(defaultValue = "20") int limit,
                                                 @RequestParam(required = false) String cursor) {
        try {
            return ResponseEntity.ok(processor.listPage(limit, cursor));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }
    }

    @GetMapping("/find")
    public ResponseEntity<?> findByUrl(@RequestParam String url) {
        TaskProgress status = processor.findByUrl(url);
        if (status == null) {
            return ResponseEntity.ok(Map.of("exists", false));
        }
        // 只回必要字段，避免把输入 URL、服务器路径、字幕内容一并吐出
        return ResponseEntity.ok(Map.of(
                "exists", true,
                "task_id", status.taskId(),
                "stage", status.stage()));
    }

    @PostMapping("/{taskId}/retry")
    public ResponseEntity<?> retryTask(@PathVariable String taskId) {
        try {
            if (!processor.retry(taskId)) return ResponseEntity.notFound().build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
        } catch (PipelineProcessor.TaskRejectedException | TaskStorageException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", e.getMessage()));
        }

        return ResponseEntity.ok(Map.of("task_id", taskId));
    }

    @GetMapping("/{taskId}/status")
    public ResponseEntity<TaskDetail> getTaskStatus(@PathVariable String taskId) {
        return ResponseEntity.ofNullable(processor.detail(taskId));
    }

    @GetMapping("/{taskId}/progress")
    public ResponseEntity<TaskProgress> getTaskProgress(@PathVariable String taskId) {
        return ResponseEntity.ofNullable(processor.progress(taskId));
    }

    @DeleteMapping("/{taskId}")
    public ResponseEntity<?> deleteTask(@PathVariable String taskId) {
        boolean deleted;
        try {
            deleted = processor.deleteTask(taskId);
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
        } catch (TaskStorageException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", e.getMessage()));
        }
        if (!deleted) {
            return ResponseEntity.notFound().build();
        }
        taskAccess.revoke(taskId);
        return ResponseEntity.ok(Map.of("message", "任务已删除"));
    }

    @PostMapping("/{taskId}/access/{purpose}")
    public ResponseEntity<?> issueAccess(@PathVariable String taskId, @PathVariable String purpose) {
        TaskAccessService.Purpose scope = switch (purpose) {
            case "preview" -> TaskAccessService.Purpose.PREVIEW;
            case "progress" -> TaskAccessService.Purpose.PROGRESS;
            default -> null;
        };
        if (scope == null) return ResponseEntity.badRequest().body(Map.of("error", "无效的票据用途"));
        if (processor.progress(taskId) == null || scope == TaskAccessService.Purpose.PREVIEW
                && processor.artifact(taskId, TaskArtifact.VIDEO) == null) {
            return ResponseEntity.notFound().build();
        }
        TaskAccessService.Ticket ticket = taskAccess.issue(taskId, scope);
        if (ticket == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "服务器繁忙，请稍后获取媒体票据"));
        }
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(Map.of("ticket", ticket.id(), "expires_in", ticket.expiresIn()));
    }

    @GetMapping("/{taskId}/stream")
    @AllowWithoutJwt
    public ResponseEntity<StreamingResponseBody> streamVideo(@PathVariable String taskId, HttpServletRequest request,
                                                             @RequestParam(required = false) String ticket) {
        if (!Boolean.TRUE.equals(request.getAttribute(JwtAuthInterceptor.AUTHENTICATED))
                && !taskAccess.permits(ticket, taskId, TaskAccessService.Purpose.PREVIEW)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).header(HttpHeaders.CACHE_CONTROL, "no-store").build();
        }
        Path videoPath = processor.artifact(taskId, TaskArtifact.VIDEO);
        if (!ArtifactResponse.isAvailable(videoPath)) return ResponseEntity.notFound().build();

        long fileSize;
        try {
            fileSize = Files.size(videoPath);
        } catch (Exception e) {
            return ResponseEntity.internalServerError().build();
        }

        ByteRange range = ByteRange.parse(request.getHeader("Range"), fileSize);
        if (range != null && !range.satisfiable()) {
            return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                    .header(HttpHeaders.CONTENT_RANGE, "bytes */" + fileSize)
                    .build();
        }
        long start = range == null ? 0 : range.start();
        long length = range == null ? fileSize : range.length();
        var response = ResponseEntity.status(range == null ? HttpStatus.OK : HttpStatus.PARTIAL_CONTENT)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .contentType(MediaType.valueOf("video/mp4"))
                .contentLength(length)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes");
        if (range != null) response.header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + range.end() + "/" + fileSize);
        return response.body(videoBody(taskId, videoPath, start, length));
    }

    private StreamingResponseBody videoBody(String taskId, Path path, long start, long length) {
        return destination -> {
            try (RandomAccessFile input = new RandomAccessFile(path.toFile(), "r")) {
                byte[] buffer = new byte[64 * 1024];
                input.seek(start);
                long remaining = length;
                while (remaining > 0) {
                    int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (count < 0) throw new java.io.EOFException("视频产物在读取期间变短");
                    try {
                        destination.write(buffer, 0, count);
                    } catch (IOException e) {
                        log.debug("媒体连接写入中断: task={}, type={}", taskId, e.getClass().getSimpleName());
                        return;
                    }
                    remaining -= count;
                }
                try {
                    destination.flush();
                } catch (IOException e) {
                    log.debug("媒体连接写入中断: task={}, type={}", taskId, e.getClass().getSimpleName());
                }
            } catch (IOException e) {
                log.warn("读取媒体文件失败: task={}, type={}", taskId, e.getClass().getSimpleName());
                throw e;
            }
        };
    }

    @GetMapping("/{taskId}/download")
    public ResponseEntity<Resource> downloadVideo(@PathVariable String taskId) {
        return ArtifactResponse.attachment(processor.artifact(taskId, TaskArtifact.VIDEO), taskId, TaskArtifact.VIDEO);
    }

    @GetMapping("/{taskId}/burned")
    public ResponseEntity<Resource> downloadBurnedVideo(@PathVariable String taskId) {
        return ArtifactResponse.attachment(processor.artifact(taskId, TaskArtifact.BURNED), taskId, TaskArtifact.BURNED);
    }
}
