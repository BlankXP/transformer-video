package com.bili.translator.service;

import com.bili.translator.config.AppProperties;
import com.bili.translator.util.ProcessRunner;
import com.bili.translator.util.VideoUrlValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

@Service
public class VideoDownloader {
    private static final String METADATA = "BILI_MEDIA:";
    private static final String OUTPUT = "BILI_FILE:";
    private static final Pattern PERCENT = Pattern.compile("(\\d+\\.?\\d*)%");
    private final AppProperties limits;
    private final ObjectMapper mapper = new ObjectMapper();

    public VideoDownloader(AppProperties limits) {
        this.limits = limits;
    }

    public Path download(String url, Path dir, BiConsumer<Float, String> progress) throws Exception {
        String validatedUrl = VideoUrlValidator.validateAndNormalize(url);
        validateRemoteDuration(validatedUrl);

        Path taskDir = dir.toAbsolutePath().normalize();
        String prefix = "download-" + UUID.randomUUID() + "-";
        Path finalPath = taskDir.resolve("video.mp4");
        try {
            var args = downloaderArgs();
            args.addAll(List.of("--playlist-items", "1", "--max-filesize", Long.toString(limits.getMaxVideoBytes()),
                    "--match-filters", "!is_live & duration <= " + limits.getMaxVideoDuration(),
                    "-o", taskDir.resolve(prefix + "%(ext)s").toString(),
                    "-f", "bestvideo[vcodec^=avc1][ext=mp4]+bestaudio[ext=m4a]/best[ext=mp4]/best",
                    "--merge-output-format", "mp4", "--no-simulate", "--progress", "--newline",
                    "--print", "after_move:" + OUTPUT + "%(filepath)s", "--", validatedUrl));
            var output = new ArrayList<String>(2);
            var result = run(args, Duration.ofSeconds(limits.getMaxVideoDuration() * 4L + 600), line -> {
                if (line.startsWith(OUTPUT) && output.size() < 2) {
                    output.add(line.substring(OUTPUT.length()).strip());
                }
                var matcher = PERCENT.matcher(line);
                if (progress != null && line.startsWith("[download]") && matcher.find()) {
                    progress.accept(Math.min(1.0f, Float.parseFloat(matcher.group(1)) / 100), "下载视频");
                }
            });
            Path downloaded = Path.of(uniqueValue(result, output, "下载未产生唯一的视频产物"))
                    .toAbsolutePath().normalize();
            if (!taskDir.equals(downloaded.getParent()) || !downloaded.getFileName().toString().startsWith(prefix)) {
                throw new IOException("下载产物路径无效");
            }
            MediaInfo initial = inspect(downloaded);
            if (!initial.browserCompatible()) {
                if (progress != null) progress.accept(0.95f, "正在转码为 MP4");
                Path converted = taskDir.resolve(prefix + "converted.mp4");
                var conversion = run(List.of("ffmpeg", "-nostdin", "-y", "-protocol_whitelist", "file,pipe",
                        "-i", downloaded.toString(), "-c:v", "libx264", "-preset", "fast", "-crf", "23",
                        "-c:a", "aac", "-movflags", "+faststart", converted.toString()),
                        Duration.ofSeconds(limits.getMaxVideoDuration() * 6L + 600), null);
                if (!conversion.isSuccess()) throw new IOException("视频转码失败");
                MediaInfo convertedInfo = inspect(converted);
                if (!convertedInfo.browserCompatible() || Math.abs(initial.duration() - convertedInfo.duration()) > 2) {
                    throw new IOException("转码产物不完整或格式不兼容");
                }
                downloaded = converted;
            }
            Files.move(downloaded, finalPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return finalPath;
        } finally {
            purgeAttemptFiles(taskDir, prefix);
        }
    }

    private void validateRemoteDuration(String url) throws Exception {
        var args = downloaderArgs();
        args.addAll(List.of("--playlist-items", "1:2", "--skip-download",
                "--print", METADATA + "%(duration)s|%(is_live)s", "--", url));
        var result = run(args, Duration.ofSeconds(90), null);
        String[] fields = singleOutput(result, METADATA, "无法确认链接只包含一个可下载视频").split("\\|", -1);
        if (fields.length != 2 || "True".equalsIgnoreCase(fields[1])) {
            throw new IOException("只支持非直播的单个视频");
        }
        validateDuration(fields[0]);
    }

    private List<String> downloaderArgs() {
        List<String> args = new ArrayList<>(List.of("yt-dlp", "--ignore-config", "--no-plugin-dirs",
                "--no-js-runtimes", "--js-runtimes", "node", "--no-playlist",
                "--no-warnings", "--socket-timeout", "20", "--retries", "2", "--fragment-retries", "2"));
        String proxy = limits.getMediaDownloadProxy();
        if (proxy != null && !proxy.isBlank()) args.addAll(List.of("--proxy", proxy));
        return args;
    }

    private static String singleOutput(ProcessRunner.ProcessResult result, String prefix, String message) throws IOException {
        List<String> values = result.output().lines().filter(line -> line.startsWith(prefix))
                .map(line -> line.substring(prefix.length()).strip()).toList();
        return uniqueValue(result, values, message);
    }

    private static String uniqueValue(ProcessRunner.ProcessResult result, List<String> values, String message) throws IOException {
        if (!result.isSuccess() || values.size() != 1 || values.get(0).isEmpty()) throw new IOException(message);
        return values.get(0);
    }

    private MediaInfo inspect(Path file) throws Exception {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) == 0 || Files.size(file) > limits.getMaxVideoBytes()) {
            throw new IOException("视频文件缺失、为空或超过大小上限");
        }
        var result = run(List.of("ffprobe", "-v", "error", "-protocol_whitelist", "file,pipe",
                "-select_streams", "v:0", "-show_entries", "format=format_name,duration:stream=codec_name",
                "-of", "json", file.toString()), Duration.ofSeconds(30), null);
        if (!result.isSuccess()) throw new IOException("无法验证下载视频");
        var json = mapper.readTree(result.output());
        var format = json.path("format");
        String codec = json.path("streams").path(0).path("codec_name").asText();
        if (codec.isBlank()) throw new IOException("下载产物没有可用视频轨道");
        double duration = validateDuration(format.path("duration").asText());
        return new MediaInfo(duration, codec.equals("h264") && file.getFileName().toString().endsWith(".mp4")
                && List.of(format.path("format_name").asText().split(",")).contains("mp4"));
    }

    private double validateDuration(String value) throws IOException {
        try {
            double duration = Double.parseDouble(value);
            if (Double.isFinite(duration) && duration > 0 && duration <= limits.getMaxVideoDuration()) return duration;
        } catch (NumberFormatException ignored) {
            // 同一错误也覆盖未知或缺失的时长。
        }
        throw new IOException("无法验证视频时长或视频超过允许时长");
    }

    private static void purgeAttemptFiles(Path dir, String prefix) {
        try (var files = Files.list(dir)) {
            for (Path path : files.filter(entry -> entry.getFileName().toString().startsWith(prefix)).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException e) {
            org.slf4j.LoggerFactory.getLogger(VideoDownloader.class).warn("部分下载临时文件待后续清理", e);
        }
    }

    ProcessRunner.ProcessResult run(List<String> args, Duration timeout, Consumer<String> lines) throws Exception {
        return ProcessRunner.run(args, timeout, lines);
    }

    private record MediaInfo(double duration, boolean browserCompatible) {}
}
