package com.bili.translator.service;

import com.bili.translator.config.AppProperties;
import com.bili.translator.util.ProcessRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

@Service
public class SubtitleBurner {

    private static final Logger log = LoggerFactory.getLogger(SubtitleBurner.class);

    private final AppProperties appProperties;

    public SubtitleBurner(AppProperties appProperties) {
        this.appProperties = appProperties;
    }

    public void burn(Path videoPath, Path srtPath, Path outputPath) throws Exception {
        String filename = srtPath.getFileName().toString();
        if (!filename.matches("subtitles(?:-v[0-9]+)?\\.srt")) {
            throw new IllegalArgumentException("无效的任务字幕文件名");
        }

        String filter = "subtitles=" + filename
            + ":force_style='FontName=Noto Sans CJK SC,FontSize=24,PrimaryColour=&H00FFFFFF,OutlineColour=&H00000000,Outline=2,MarginV=30'";

        ProcessRunner.ProcessResult result = ProcessRunner.runInDirectory(
            List.of("ffmpeg", "-nostdin", "-y", "-protocol_whitelist", "file,pipe",
                "-i", videoPath.toAbsolutePath().toString(),
                "-vf", filter,
                "-c:v", "libx264",
                "-preset", "fast",
                "-crf", "23",
                "-c:a", "copy",
                "-movflags", "+faststart",
                outputPath.toAbsolutePath().toString()),
            burnTimeout(), srtPath.toAbsolutePath().getParent());

        if (!result.isSuccess()) {
            log.warn("ffmpeg 字幕烧录失败，退出码: {}", result.exitCode());
            throw new RuntimeException("ffmpeg 字幕烧录失败，退出码: " + result.exitCode());
        }
    }

    /** 重编码整条视频，预留 6 倍视频上限 + 10 分钟余量 */
    private Duration burnTimeout() {
        return Duration.ofSeconds((long) appProperties.getMaxVideoDuration() * 6 + 600);
    }

}
