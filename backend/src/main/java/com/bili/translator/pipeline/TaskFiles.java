package com.bili.translator.pipeline;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class TaskFiles {
    private static final Logger log = LoggerFactory.getLogger(TaskFiles.class);

    private TaskFiles() {}

    static boolean hasValue(String value) {
        return value != null && !value.isBlank();
    }

    static Path resolveArtifact(Path directory, String value) {
        if (!hasValue(value)) return null;
        try {
            Path path = Path.of(value).toAbsolutePath().normalize();
            return directory.equals(path.getParent()) ? path : null;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    static boolean isNonempty(Path path) {
        try {
            return path != null && Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    static void removeOldArtifact(Path directory, String value, Path replacement) {
        Path old = resolveArtifact(directory, value);
        if (old != null && !old.equals(replacement)) deleteTemporary(old);
    }

    static void deleteTemporary(Path path) {
        if (path == null) return;
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("任务文件待清理: {}", path.getFileName(), e);
        }
    }
}
