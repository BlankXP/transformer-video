package com.bili.translator.controller;

import com.bili.translator.model.TaskArtifact;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class ArtifactResponse {
    private ArtifactResponse() {}

    static boolean isAvailable(Path path) {
        return path != null && Files.isRegularFile(path, NOFOLLOW_LINKS);
    }

    static ResponseEntity<Resource> attachment(Path path, String taskId, TaskArtifact kind) {
        if (!isAvailable(path)) return ResponseEntity.notFound().build();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(kind.filename(taskId)).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .contentType(MediaType.parseMediaType(kind.contentType()))
                .body(new FileSystemResource(path));
    }
}
