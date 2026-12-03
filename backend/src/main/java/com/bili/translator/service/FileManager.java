package com.bili.translator.service;

import com.bili.translator.config.AppProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

@Service
public class FileManager {
    private static final Logger log = LoggerFactory.getLogger(FileManager.class);
    private static final String OWNER = ".bili-task";
    private static final String DELETING = ".bili-delete";
    private final Path root;
    private final AppProperties properties;
    private final Object usageLock = new Object();
    private volatile DiskUsage sampledUsage;

    public FileManager(AppProperties properties) {
        this.properties = properties;
        root = Path.of(properties.getTempDir()).toAbsolutePath().normalize();
    }

    public void checkDiskBudget(String taskId) {
        try {
            Path dir = getTaskDir(taskId);
            if (!isOwned(dir)) throw new IOException("无法访问任务工作目录");
            if (Files.getFileStore(root).getUsableSpace() < properties.getMinFreeBytes()) {
                throw new DiskBudgetExceeded("磁盘剩余空间不足");
            }
            long taskSize = sizeOfTask(dir);
            if (taskSize > properties.getMaxTaskBytes()) throw new DiskBudgetExceeded("任务临时文件超过配额");
            DiskUsage usage = diskUsage(dir, taskSize);
            if (usage.total() - usage.byTask().getOrDefault(dir, 0L) + taskSize > properties.getMaxTempBytes()) {
                throw new DiskBudgetExceeded("临时存储超过全局配额");
            }
        } catch (IOException e) {
            throw new DiskBudgetExceeded("无法检查临时存储配额", e);
        }
    }

    private DiskUsage diskUsage(Path currentTask, long currentSize) throws IOException {
        DiskUsage sample = sampledUsage;
        if (fresh(sample)) return sample;
        synchronized (usageLock) {
            sample = sampledUsage;
            if (fresh(sample)) return sample;
            Map<Path, Long> byTask = new HashMap<>();
            long total = 0;
            try (var dirs = Files.list(root)) {
                for (Path task : dirs.filter(this::isOwned).toList()) {
                    long size = task.equals(currentTask) ? currentSize : sizeOfTask(task);
                    byTask.put(task, size);
                    total += size;
                }
            }
            sample = new DiskUsage(System.nanoTime(), total, Map.copyOf(byTask));
            sampledUsage = sample;
            return sample;
        }
    }

    private static boolean fresh(DiskUsage sample) {
        return sample != null && System.nanoTime() - sample.sampledAt() < TimeUnit.SECONDS.toNanos(1);
    }

    public void invalidateDiskUsage() {
        synchronized (usageLock) {
            sampledUsage = null;
        }
    }

    private record DiskUsage(long sampledAt, long total, Map<Path, Long> byTask) {}

    private long sizeOfTask(Path dir) throws IOException {
        long bytes = 0;
        try (var entries = Files.list(dir)) {
            for (Path path : entries.toList()) {
                try {
                    var attrs = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
                    if (attrs.isRegularFile()) bytes += attrs.size();
                } catch (java.nio.file.NoSuchFileException ignored) {
                    // 另一个任务可能刚刚移动或清理了这个文件。
                }
            }
        } catch (java.nio.file.NoSuchFileException ignored) {
            // 已删除的目录不再占用空间。
        }
        return bytes;
    }

    public static class DiskBudgetExceeded extends RuntimeException {
        public DiskBudgetExceeded(String message) { super(message); }
        public DiskBudgetExceeded(String message, Throwable cause) { super(message, cause); }
    }

    @PostConstruct
    public void init() throws IOException {
        verifyRoot();
        Files.delete(Files.createTempFile(root, ".startup-write-", ".tmp"));
    }

    private void verifyRoot() throws IOException {
        if (root.getParent() == null) throw new IOException("任务存储必须使用专用子目录");
        Files.createDirectories(root);
        if (!root.toRealPath().equals(root)) throw new IOException("任务存储目录不能通过链接访问");
    }

    public Path getTaskDir(String taskId) {
        if (!validId(taskId)) throw new IllegalArgumentException("无效的任务 ID");
        return root.resolve(taskId);
    }

    public void initializeTaskDir(String taskId) throws IOException {
        verifyRoot();
        Path dir = getTaskDir(taskId);
        Files.createDirectory(dir);
        Files.createFile(dir.resolve(OWNER));
    }

    public Path createTaskDir(String taskId) {
        Path dir = getTaskDir(taskId);
        // 新任务入口已经建立归属标记。目录若在任务运行前丢失，交给失败处理。
        if (!isOwned(dir)) throw new IllegalStateException("任务目录不存在或未经登记");
        return dir;
    }

    public boolean isTaskDirectory(Path dir) {
        try {
            return root.equals(dir.getParent()) && validId(dir.getFileName().toString())
                    && Files.isDirectory(dir, NOFOLLOW_LINKS) && dir.toRealPath().equals(dir);
        } catch (IOException e) {
            return false;
        }
    }

    public void adoptTaskDirectory(Path dir) throws IOException {
        if (!isTaskDirectory(dir)) throw new IOException("任务目录路径无效");
        if (!Files.exists(dir.resolve(OWNER), NOFOLLOW_LINKS)) Files.createFile(dir.resolve(OWNER));
        if (!isOwned(dir)) throw new IOException("任务目录归属标记无效");
    }

    public boolean deletionPending(Path dir) {
        return isOwned(dir) && Files.isRegularFile(dir.resolve(DELETING), NOFOLLOW_LINKS);
    }

    public boolean isDeletionPending(String taskId) {
        return validId(taskId) && deletionPending(root.resolve(taskId));
    }

    public void markForDeletion(String taskId) throws IOException {
        Path dir = getTaskDir(taskId);
        if (!Files.exists(dir, NOFOLLOW_LINKS)) return;
        if (!isOwned(dir)) throw new IOException("任务目录未经登记");
        if (!deletionPending(dir)) Files.createFile(dir.resolve(DELETING));
    }

    public void finishDeletion(Path dir) throws IOException {
        if (!deletionPending(dir)) {
            if (Files.exists(dir, NOFOLLOW_LINKS)) throw new IOException("任务未标记删除");
            return;
        }
        Path pending = dir.resolve(DELETING);
        Path owner = dir.resolve(OWNER);
        try (var entries = Files.list(dir)) {
            List<Path> artifacts = entries.filter(path -> !path.equals(pending) && !path.equals(owner)).toList();
            // 应用产物全是平铺文件。遇到未知子目录时保留目录和删除记录，等待检查。
            if (artifacts.stream().anyMatch(path -> Files.isDirectory(path, NOFOLLOW_LINKS))) {
                throw new IOException("任务目录包含未知子目录");
            }
            for (Path artifact : artifacts) Files.deleteIfExists(artifact);
        }
        Files.delete(pending);
        try {
            Files.delete(owner);
            Files.delete(dir);
            invalidateDiskUsage();
        } catch (IOException e) {
            if (isTaskDirectory(dir)) {
                adoptTaskDirectory(dir);
                if (!Files.exists(pending, NOFOLLOW_LINKS)) Files.createFile(pending);
            }
            throw e;
        }
    }

    public List<Path> findOrphanDirs(Set<String> known) {
        try (var dirs = Files.list(root)) {
            return dirs.filter(this::isOwned)
                    .filter(dir -> !known.contains(dir.getFileName().toString())).toList();
        } catch (IOException e) {
            log.warn("扫描待清理任务失败", e);
            return List.of();
        }
    }

    public void cleanupOrphanDir(Path dir, long cutoff) {
        try {
            if (!isOwned(dir)) return;
            if (!deletionPending(dir)) {
                if (Files.getLastModifiedTime(dir, NOFOLLOW_LINKS).toMillis() >= cutoff) return;
                markForDeletion(dir.getFileName().toString());
            }
            finishDeletion(dir);
        } catch (IOException e) {
            log.warn("任务目录待重新清理: {}", dir.getFileName(), e);
        }
    }

    private boolean isOwned(Path dir) {
        return isTaskDirectory(dir) && Files.isRegularFile(dir.resolve(OWNER), NOFOLLOW_LINKS);
    }

    private static boolean validId(String id) {
        try {
            return UUID.fromString(id).toString().equals(id);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
