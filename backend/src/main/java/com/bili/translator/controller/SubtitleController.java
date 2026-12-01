package com.bili.translator.controller;

import com.bili.translator.model.SubtitleEntry;
import com.bili.translator.model.TaskResult;
import com.bili.translator.pipeline.PipelineProcessor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.file.Files;
import java.nio.file.Path;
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
        TaskResult result = processor.getTaskResult(taskId);
        if (result == null || result.getSrtPath() == null) {
            // 任务仍在跑（尚未生成字幕）或已跳过字幕阶段时，srt_path 为 null
            return ResponseEntity.notFound().build();
        }

        Path srtPath = Path.of(result.getSrtPath());
        if (!Files.exists(srtPath)) {
            return ResponseEntity.notFound().build();
        }

        Resource resource = new FileSystemResource(srtPath);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + taskId + "_subtitles.srt\"")
                .contentType(MediaType.TEXT_PLAIN)
                .body(resource);
    }

    @GetMapping("/{taskId}/txt")
    public ResponseEntity<Resource> downloadRecognizedText(@PathVariable String taskId) {
        TaskResult result = processor.getTaskResult(taskId);
        if (result == null || result.getRecognizedTextPath() == null) {
            return ResponseEntity.notFound().build();
        }

        Path txtPath = Path.of(result.getRecognizedTextPath());
        if (!Files.exists(txtPath)) {
            return ResponseEntity.notFound().build();
        }

        Resource resource = new FileSystemResource(txtPath);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + taskId + "_recognized.txt\"")
                .contentType(MediaType.TEXT_PLAIN)
                .body(resource);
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
        } catch (PipelineProcessor.TaskStorageException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", e.getMessage()));
        }
        if (!success) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(Map.of("message", "字幕已保存"));
    }

    public record SubtitleUpdate(Long revision, List<SubtitleEntry> subtitles) {}
}
