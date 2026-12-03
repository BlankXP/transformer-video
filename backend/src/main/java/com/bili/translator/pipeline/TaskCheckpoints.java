package com.bili.translator.pipeline;

import com.bili.translator.model.TaskResult;
import com.bili.translator.model.TaskStage;
import com.bili.translator.service.SpeechRecognitionService.RecognizedItem;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.bili.translator.model.TaskStage.*;
import static com.bili.translator.pipeline.TaskFiles.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class TaskCheckpoints {
    private static final List<TaskStage> ORDER = List.of(DOWNLOADING, EXTRACTING_AUDIO,
            RECOGNIZING, TRANSLATING, GENERATING_SUBTITLE, BURNING_SUBTITLE);
    private static final ObjectMapper TRANSCRIPT_MAPPER = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    private TaskCheckpoints() {}

    static EnumSet<TaskStage> recorded(TaskResult result) {
        var steps = EnumSet.noneOf(TaskStage.class);
        String raw = result == null ? null : result.getCompletedSteps();
        if (raw == null) return steps;
        var tokens = new HashSet<>(Arrays.asList(raw.split(",")));
        for (TaskStage stage : ORDER) if (tokens.contains(stage.wireName())) steps.add(stage);
        return steps;
    }

    static void writeSteps(TaskResult result, Set<TaskStage> steps) {
        result.setCompletedSteps(ORDER.stream().filter(steps::contains).map(TaskStage::wireName)
                .collect(Collectors.joining(",")));
    }

    static Set<TaskStage> verify(TaskResult result, Path dir) {
        var recorded = recorded(result);
        var valid = EnumSet.noneOf(TaskStage.class);
        for (TaskStage stage : ORDER) {
            if (!recorded.contains(stage) || !artifactAvailable(stage, result, dir)) break;
            valid.add(stage);
        }
        if (!valid.equals(recorded)) {
            if (!valid.contains(DOWNLOADING)) result.setVideoPath(null);
            if (!valid.contains(EXTRACTING_AUDIO)) {
                result.setAudioPath(null);
                result.setDuration(0);
            }
            if (!valid.contains(RECOGNIZING)) {
                result.setRecognizedTextPath(null);
                result.setTranscriptPath(null);
            }
            if (!valid.contains(TRANSLATING)) result.setSubtitles(null);
            if (!valid.contains(GENERATING_SUBTITLE)) result.setSrtPath(null);
            if (!valid.contains(BURNING_SUBTITLE)) result.setBurnedVideoPath(null);
            writeSteps(result, valid);
        }
        return valid;
    }

    static boolean hasMissingPublishedMedia(TaskResult result, Path dir) {
        return result == null
                || !isNonempty(resolveArtifact(dir, result.getVideoPath()))
                || hasValue(result.getSrtPath()) && !isNonempty(resolveArtifact(dir, result.getSrtPath()))
                || hasValue(result.getRecognizedTextPath()) && !isNonempty(resolveArtifact(dir, result.getRecognizedTextPath()))
                || hasValue(result.getBurnedVideoPath()) && !isNonempty(resolveArtifact(dir, result.getBurnedVideoPath()));
    }

    private static boolean artifactAvailable(TaskStage stage, TaskResult result, Path dir) {
        return switch (stage) {
            case DOWNLOADING -> isNonempty(dir.resolve("video.mp4"));
            case EXTRACTING_AUDIO -> isNonempty(dir.resolve("audio.wav"));
            case RECOGNIZING -> (!hasValue(result.getRecognizedTextPath())
                    || isNonempty(resolveArtifact(dir, result.getRecognizedTextPath()))) && hasTranscript(transcript(result, dir));
            case TRANSLATING -> result.getSubtitles() != null;
            case GENERATING_SUBTITLE -> isNonempty(resolveArtifact(dir, result.getSrtPath()));
            case BURNING_SUBTITLE -> isNonempty(resolveArtifact(dir, result.getBurnedVideoPath()));
            default -> false;
        };
    }

    private static boolean hasTranscript(Path path) {
        if (path == null || !Files.isRegularFile(path, NOFOLLOW_LINKS)) return false;
        try {
            return readTranscript(path) != null;
        } catch (IOException e) {
            return false;
        }
    }

    static Path transcript(TaskResult result, Path dir) {
        return hasValue(result.getTranscriptPath()) ? resolveArtifact(dir, result.getTranscriptPath()) : dir.resolve("recognized.json");
    }

    static List<RecognizedItem> readTranscript(Path path) throws IOException {
        return TRANSCRIPT_MAPPER.readValue(path.toFile(), new TypeReference<>() {});
    }

    static void writeTranscript(Path path, List<RecognizedItem> items) throws IOException {
        TRANSCRIPT_MAPPER.writeValue(path.toFile(), items);
    }
}
