package com.bili.translator.service;

import com.bili.translator.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class FileManagerCleanupTest {
    @TempDir Path root;

    @Test
    void sweepPreservesUnownedFoldersAndKeepsPendingDeletionForRetry() throws Exception {
        AppProperties properties = new AppProperties();
        properties.setTempDir(root.toString());
        FileManager files = new FileManager(properties);
        Path unrelated = Files.createDirectory(root.resolve("user-documents"));
        Path uuidButUnowned = Files.createDirectory(root.resolve(UUID.randomUUID().toString()));
        Path userFile = Files.writeString(unrelated.resolve("keep.txt"), "user data");

        String task = UUID.randomUUID().toString();
        files.initializeTaskDir(task);
        Path owned = files.getTaskDir(task);
        Path unknownDirectory = Files.createDirectory(owned.resolve("manual"));
        for (Path dir : Set.of(unrelated, uuidButUnowned, owned)) {
            Files.setLastModifiedTime(dir, FileTime.from(Instant.now().minus(Duration.ofDays(2))));
        }
        cleanup(files);
        assertThat(userFile).exists();
        assertThat(uuidButUnowned).exists();
        assertThat(files.deletionPending(owned)).isTrue();
        assertThat(unknownDirectory).exists();

        Files.delete(unknownDirectory);
        cleanup(files);
        assertThat(owned).doesNotExist();
        assertThat(userFile).exists();
    }

    @Test
    void explicitlyMarkedDeletionDoesNotWaitForAgeCutoff() throws Exception {
        AppProperties properties = new AppProperties();
        properties.setTempDir(root.toString());
        FileManager files = new FileManager(properties);
        String task = UUID.randomUUID().toString();
        files.initializeTaskDir(task);
        Path dir = files.getTaskDir(task);
        Files.writeString(dir.resolve("video.mp4"), "stub");
        files.markForDeletion(task);
        cleanup(files);
        assertThat(dir).doesNotExist();
    }

    private static void cleanup(FileManager files) {
        long cutoff = Instant.now().minus(Duration.ofHours(24)).toEpochMilli();
        for (Path dir : files.findOrphanDirs(Set.of())) files.cleanupOrphanDir(dir, cutoff);
    }
}
