package com.bili.translator.controller;

import com.bili.translator.config.JwtAuthInterceptor.AllowWithoutJwt;
import com.bili.translator.model.DownloadTicketRequest;
import com.bili.translator.model.TaskArtifact;
import com.bili.translator.pipeline.PipelineProcessor;
import com.bili.translator.service.AccessTicketService;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api")
public class DownloadController {
    private final PipelineProcessor processor;
    private final AccessTicketService tickets;

    public DownloadController(PipelineProcessor processor, AccessTicketService tickets) {
        this.processor = processor;
        this.tickets = tickets;
    }

    @PostMapping("/download-ticket")
    public ResponseEntity<?> createTicket(@RequestBody DownloadTicketRequest request) {
        if (request.taskId() == null || request.taskId().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "task_id 不能为空"));
        }
        if (processor.progress(request.taskId()) == null) return ResponseEntity.notFound().build();

        TaskArtifact kind;
        try {
            kind = TaskArtifact.fromKey(request.kind());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
        var path = processor.artifact(request.taskId(), kind);
        if (!ArtifactResponse.isAvailable(path)) return ResponseEntity.notFound().build();

        String ticket = tickets.issue(request.taskId(), kind, path);
        if (ticket == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "服务器繁忙，请稍后获取下载票据"));
        }
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(Map.of("ticket", ticket, "expires_in", tickets.ttlSeconds()));
    }

    @GetMapping("/download/{ticket}")
    @AllowWithoutJwt
    public ResponseEntity<Resource> download(@PathVariable String ticket) {
        var target = tickets.consume(ticket);
        if (target == null) return ResponseEntity.status(HttpStatus.GONE).build();

        var current = processor.artifact(target.taskId(), target.kind());
        if (!target.path().equals(current)) return ResponseEntity.status(HttpStatus.GONE).build();
        return ArtifactResponse.attachment(current, target.taskId(), target.kind());
    }
}
