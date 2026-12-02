package com.bili.translator.controller;

import com.bili.translator.model.SubtitleEntry;
import com.bili.translator.model.TaskArtifact;
import com.bili.translator.pipeline.TaskStorageException;
import com.bili.translator.pipeline.PipelineProcessor;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/subtitle")
public class SubtitleController {

    private final PipelineProcessor processor;

    public SubtitleController(PipelineProcessor processor) {
        this.processor = processor;
    }

    @GetMapping("/{taskId}/srt")
    public ResponseEntity<Resource> downloadSrt(@PathVariable String taskId) {
        return ArtifactResponse.attachment(processor.artifact(taskId, TaskArtifact.SRT), taskId, TaskArtifact.SRT);
    }

    @GetMapping("/{taskId}/txt")
    public ResponseEntity<Resource> downloadRecognizedText(@PathVariable String taskId) {
        return ArtifactResponse.attachment(processor.artifact(taskId, TaskArtifact.TXT), taskId, TaskArtifact.TXT);
    }

    @PutMapping("/{taskId}")
    public ResponseEntity<Map<String, String>> saveSubtitle(@PathVariable String taskId, @RequestBody SubtitleUpdate update) {
        if (update.revision() == null) return ResponseEntity.badRequest().body(Map.of("error", "缺少字幕版本"));
        boolean success;
        try {
            success = processor.updateSubtitles(taskId, update.revision(), update.subtitles());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
        } catch (TaskStorageException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", e.getMessage()));
        }
        if (!success) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(Map.of("task_id", taskId, "message", "字幕已保存"));
    }

    public record SubtitleUpdate(Long revision, List<SubtitleEntry> subtitles) {}
}
