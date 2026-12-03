package com.bili.translator.service;

import com.bili.translator.model.SubtitleEntry;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

@Service
public class SubtitleGenerator {
    private static final Pattern TIME = Pattern.compile("(\\d{2}):([0-5]\\d):([0-5]\\d),(\\d{3})");

    public void generateSrt(List<SubtitleEntry> subtitles, Path outputPath, boolean bilingual) throws IOException {
        Path pending = Files.createTempFile(outputPath.getParent(), "subtitle-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(pending)) {
                writer.write('\uFEFF');
                for (var cue : subtitles) {
                    writer.write(Integer.toString(cue.getIndex()));
                    writer.newLine();
                    writer.write(cue.getStartTime() + " --> " + cue.getEndTime());
                    writer.newLine();
                    String original = bilingual ? cueText(cue.getSourceText()) : "";
                    String translated = cueText(cue.getTranslatedText());
                    if (!original.isBlank()) {
                        writer.write(original);
                        writer.newLine();
                    }
                    if (!translated.isBlank()) {
                        writer.write(translated);
                        writer.newLine();
                    }
                    writer.newLine();
                }
            }
            Files.move(pending, outputPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    public static void validateEdit(List<SubtitleEntry> cues, double duration, int configuredMaximum) {
        if (cues == null || cues.isEmpty() || cues.size() > 20_000) throw new IllegalArgumentException("字幕条数必须在 1 至 20000 之间");
        long lastStart = -1;
        int totalCharacters = 0;
        for (int i = 0; i < cues.size(); i++) {
            var cue = cues.get(i);
            if (cue == null || cue.getIndex() != i + 1 || cue.getSourceText() == null || cue.getSourceText().isBlank()
                    || cue.getTranslatedText() == null || cue.getSourceText().length() > 4000 || cue.getTranslatedText().length() > 4000) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 条字幕缺少有效编号或文本过长");
            }
            long start = parseTime(cue.getStartTime());
            long end = parseTime(cue.getEndTime());
            if (start < lastStart || end <= start || end > configuredMaximum * 1000L) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 条字幕的时间范围无效");
            }
            lastStart = start;
            totalCharacters += cue.getSourceText().length() + cue.getTranslatedText().length();
            if (totalCharacters > 1_500_000) throw new IllegalArgumentException("字幕总文本超过上限");
        }
        validateEditDuration(cues, duration, configuredMaximum);
    }

    public static void validateEditDuration(List<SubtitleEntry> cues, double duration, int configuredMaximum) {
        if (duration <= 0 || !Double.isFinite(duration) || duration + 1 >= configuredMaximum) return;
        long limitMillis = (long) Math.ceil((duration + 1) * 1000);
        for (SubtitleEntry cue : cues) {
            if (parseTime(cue.getEndTime()) > limitMillis) {
                throw new IllegalArgumentException("第 " + cue.getIndex() + " 条字幕的时间范围无效");
            }
        }
    }

    private static long parseTime(String time) {
        if (time == null) throw new IllegalArgumentException("字幕缺少时间码");
        var matcher = TIME.matcher(time);
        if (!matcher.matches()) throw new IllegalArgumentException("字幕时间码必须为 HH:mm:ss,SSS");
        return Integer.parseInt(matcher.group(1)) * 3_600_000L
                + Integer.parseInt(matcher.group(2)) * 60_000L
                + Integer.parseInt(matcher.group(3)) * 1000L
                + Integer.parseInt(matcher.group(4));
    }

    private static String cueText(String text) {
        if (text == null) return "";
        return String.join("\n", text.lines().filter(line -> !line.isBlank()).toList());
    }

    public static String secondsToSrtTime(double seconds) {
        long millis = Math.round(Math.max(0, seconds) * 1000);
        return String.format(Locale.ROOT, "%02d:%02d:%02d,%03d",
                millis / 3_600_000, millis / 60_000 % 60, millis / 1000 % 60, millis % 1000);
    }
}
