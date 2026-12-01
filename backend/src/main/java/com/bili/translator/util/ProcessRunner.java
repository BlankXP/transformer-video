package com.bili.translator.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 子进程执行器：统一处理超时、输出采集与强制终止。
 *
 * <p>此前各服务分别使用裸 {@code process.waitFor()}，一旦 ffmpeg / yt-dlp 卡住，
 * 调用线程会被永久占用，8 个处理线程耗尽后整个服务不再接受新任务。
 *
 * <p>stdout 与 stderr 已合并，按行回调。超时后会先 {@code destroy()}，
 * 5 秒内未退出再 {@code destroyForcibly()}，并抛出 {@link ProcessTimeoutException}。
 */
public final class ProcessRunner {

    private static final Logger log = LoggerFactory.getLogger(ProcessRunner.class);

    /** 采集输出的上限，避免长任务把内存吃满 */
    private static final int MAX_CAPTURE_CHARS = 256 * 1024;

    /**
     * 共享的超时看门狗。
     *
     * <p>原先每次执行子进程都新建一个单线程调度器再 shutdown，一个视频处理下来要建几十个。
     * 这里改成全局固定的 4 个线程（与处理线程池 core 数一致）；超时是异常路径，
     * 极端情况下多个进程同时超时需要排几秒队，可以接受。
     */
    private static final ScheduledThreadPoolExecutor WATCHDOG = createWatchdog();
    private static final ScheduledThreadPoolExecutor RESOURCE_MONITOR = createWatchdog();
    private static final ThreadLocal<Runnable> RESOURCE_CHECK = new ThreadLocal<>();

    /**
     * 构造看门狗实例。
     *
     * <p>必须开启 {@code removeOnCancelPolicy}：默认策略下 {@code cancel()} 只把任务标记为取消、
     * 并不从延时队列移出，要留到延迟到期才被清理。而这里的延迟按
     * {@code max-video-duration} 推算，动辄数小时（60 分钟视频约 6.2 小时），
     * 期间任务对象会一直持有 {@link Process} 与命令行引用，队列随子进程数量持续增长。
     *
     * <p>包级可见是为了让测试直接造一个同配置的实例验证队列行为。
     */
    static ScheduledThreadPoolExecutor createWatchdog() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(4, r -> {
            Thread t = new Thread(r, "proc-watchdog");
            t.setDaemon(true);
            return t;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    /** 仅供测试：确认生产实例也开启了取消即移除策略 */
    static boolean isRemoveOnCancelEnabled() {
        return WATCHDOG.getRemoveOnCancelPolicy();
    }

    private ProcessRunner() {
    }

    public static void withinResourceBudget(Runnable check, Runnable processing) {
        RESOURCE_CHECK.set(check);
        try {
            processing.run();
        } finally {
            RESOURCE_CHECK.remove();
        }
    }

    public static ProcessResult run(List<String> command, Duration timeout) throws Exception {
        return run(command, timeout, null);
    }

    public static ProcessResult run(List<String> command, Duration timeout, Consumer<String> onLine) throws Exception {
        return execute(command, timeout, onLine, null);
    }

    public static ProcessResult runInDirectory(List<String> command, Duration timeout, Path directory) throws Exception {
        return execute(command, timeout, null, directory);
    }

    private static ProcessResult execute(List<String> command, Duration timeout, Consumer<String> onLine,
                                         Path directory) throws Exception {
        Runnable check = RESOURCE_CHECK.get();
        if (check != null) check.run();
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        if (directory != null) builder.directory(directory.toFile());
        Process process = builder.start();
        long deadline = System.nanoTime() + timeout.toNanos();

        StringBuilder captured = new StringBuilder();
        AtomicBoolean killed = new AtomicBoolean(false);
        AtomicReference<RuntimeException> resourceFailure = new AtomicReference<>();

        ScheduledFuture<?> killer = WATCHDOG.schedule(() -> {
            killed.set(true);
            log.warn("子进程超时（{}s），强制终止: {}", timeout.toSeconds(), command.get(0));
            killTree(process);
        }, timeout.toMillis(), TimeUnit.MILLISECONDS);
        ScheduledFuture<?> monitor = check == null ? null : RESOURCE_MONITOR.scheduleWithFixedDelay(() -> {
            if (!process.isAlive() || resourceFailure.get() != null) return;
            try {
                check.run();
            } catch (RuntimeException e) {
                resourceFailure.set(e);
                killTree(process);
            }
        }, 1, 1, TimeUnit.SECONDS);

        try {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                collectOutput(reader, captured, onLine);
            } catch (java.io.IOException e) {
                if (resourceFailure.get() != null) throw resourceFailure.get();
                if (!killed.get()) throw e;
            }

            long remainMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            boolean finished = remainMs > 0 && process.waitFor(remainMs, TimeUnit.MILLISECONDS);

            if (resourceFailure.get() != null) throw resourceFailure.get();
            if (!finished || killed.get()) {
                killTree(process);
                throw new ProcessTimeoutException(
                        "子进程超时（" + timeout.toSeconds() + "s）: " + command.get(0));
            }

            if (check != null) check.run();
            return new ProcessResult(process.exitValue(), captured.toString());
        } finally {
            killer.cancel(false);
            if (monitor != null) monitor.cancel(false);
            if (process.isAlive()) {
                killTree(process);
            }
        }
    }

    private static void collectOutput(BufferedReader reader, StringBuilder captured, Consumer<String> onLine)
            throws java.io.IOException {
        char[] buffer = new char[8192];
        StringBuilder line = new StringBuilder();
        int count;
        while ((count = reader.read(buffer)) >= 0) {
            for (int i = 0; i < count; i++) {
                char c = buffer[i];
                if (c == '\n' || c == '\r') {
                    emitLine(line, captured, onLine);
                    line.setLength(0);
                } else if (line.length() < 16_384) {
                    line.append(c);
                }
            }
        }
        emitLine(line, captured, onLine);
    }

    private static void emitLine(StringBuilder line, StringBuilder captured, Consumer<String> onLine) {
        if (line.isEmpty()) return;
        int available = MAX_CAPTURE_CHARS - captured.length();
        if (available > 0) {
            captured.append(line, 0, Math.min(available - 1, line.length())).append('\n');
        }
        if (onLine != null) onLine.accept(line.toString());
    }

    /**
     * 强制终止整棵进程树。
     *
     * <p>只 destroy 父进程不足以释放输出管道——例如 yt-dlp 会派生 ffmpeg 合并音视频，
     * 父进程被杀死后子进程仍持有 stdout，读取线程会一直阻塞到子进程自然结束。
     */
    private static void killTree(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception e) {
            log.debug("终止子进程失败: {}", e.getMessage());
        }
        process.destroyForcibly();
        try {
            process.waitFor(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public record ProcessResult(int exitCode, String output) {

        public boolean isSuccess() {
            return exitCode == 0;
        }
    }
}
