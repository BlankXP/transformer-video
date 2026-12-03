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
            // 历史快照可能来自另一个工作目录或操作系统。
            String portable = value.replace('\\', '/');
            int separator = portable.lastIndexOf('/');
            if (separator >= 0) {
                String parent = portable.substring(0, separator);
                boolean absolute = portable.startsWith("/") || portable.matches("^[A-Za-z]:/.*");
                if (!absolute || !parent.endsWith("/" + directory.getFileName())) return null;
            }
            String filename = portable.substring(separator + 1);
            if (filename.isEmpty() || filename.equals(".") || filename.equals("..")) return null;
            Path file = Path.of(filename);
            return file.getRoot() == null && file.getNameCount() == 1 ? directory.resolve(file) : null;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    static String artifactName(Path directory, String value) {
        Path file = resolveArtifact(directory, value);
        return file == null ? null : file.getFileName().toString();
    }

    static boolean isNonempty(Path path) {
        try {
            return path != null && Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    static void deleteTemporary(Path path) {
        if (path == null) return;
        try {
            Files.deleteIfExists(path);
        } catch (IOException | SecurityException e) {
            log.warn("任务文件待清理: {}", path.getFileName(), e);
        }
    }
}
