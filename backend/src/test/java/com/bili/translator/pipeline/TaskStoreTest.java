package com.bili.translator.pipeline;

import com.bili.translator.config.AppProperties;
import com.bili.translator.model.ProcessRequest;
import com.bili.translator.model.SubtitleEntry;
import com.bili.translator.model.TaskArtifact;
import com.bili.translator.model.TaskProgress;
import com.bili.translator.model.TaskResult;
import com.bili.translator.model.TaskSummary;
import com.bili.translator.service.FileManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static com.bili.translator.model.TaskStage.*;
import static org.assertj.core.api.Assertions.*;

class TaskStoreTest {
    @TempDir Path root;
    private TaskStore store;

    @BeforeEach
    void createStore() {
        var properties = new AppProperties();
        properties.setTempDir(root.toString());
        store = new TaskStore(properties, new FileManager(properties));
    }

    @Test
    void validatesNestedDataBeforeSelectingThePrimarySnapshot() throws Exception {
        String id = fixture("00000000-0000-0000-0000-000000000011", 42);
        String another = fixture("00000000-0000-0000-0000-000000000012", 43);
        Path primary = root.resolve(id).resolve("task_meta.json");
        Files.copy(primary, primary.resolveSibling("task_meta.json.bak"));
        Files.writeString(primary, """
                {"task_id":"%s","stage":"failed","created_at":500,"result":{"issues":[null]}}
                """.formatted(id));
        store.load();
        assertThat(store.detail(id).createdAt()).isEqualTo(42);
        assertThat(store.detail(another).createdAt()).isEqualTo(43);
    }

    @Test
    void restoresAndMigratesAnAbsoluteArtifactPathFromAnotherRoot() throws Exception {
        String id = "00000000-0000-0000-0000-000000000013";
        Path task = Files.createDirectory(root.resolve(id));
        Path video = Files.writeString(task.resolve("video.mp4"), "video");
        Path primary = Files.writeString(task.resolve("task_meta.json"), """
                {"task_id":"%s","stage":"completed","result":{"video_path":"/old/root/%s/video.mp4"}}
                """.formatted(id, id));
        store.load();
        assertThat(store.detail(id).stage()).isEqualTo(COMPLETED);
        assertThat(store.detail(id).hasVideo()).isTrue();
        assertThat(store.artifact(id, TaskArtifact.VIDEO)).isEqualTo(video).exists();
        assertThat(new ObjectMapper().readTree(primary.toFile()).path("result").path("video_path").asText())
                .isEqualTo("video.mp4");
    }

    @Test
    void publishesIndependentSnapshotsAndAnAtomicProgressView() throws Exception {
        ProcessRequest request = request("BV1xx411c7mD");
        var working = store.create(java.util.UUID.randomUUID().toString(), request);
        String id = working.getTaskId();
        request.setUrl("other video");

        var result = new TaskResult();
        var entry = new SubtitleEntry();
        entry.setTranslatedText("published");
        result.setSubtitles(List.of(entry));
        working.setResult(result);
        working.setStage(TRANSLATING);
        store.save(working);

        working.getRequest().setTargetLanguage("other language");
        entry.setTranslatedText("edited without saving");
        var detail = store.detail(id);
        detail.subtitles().get(0).setTranslatedText("edited by a reader");

        var previous = store.progress(id);
        var next = new TaskProgress(id, BURNING_SUBTITLE, 0.95, "正在烧录");
        store.publishProgress(next);
        assertThat(store.progress(id)).isEqualTo(next);
        assertThat(previous.stage()).isEqualTo(TRANSLATING);
        var current = store.detail(id);
        assertThat(current.stage()).isEqualTo(BURNING_SUBTITLE);
        assertThat(current.progress()).isEqualTo(0.95);
        assertThat(current.message()).isEqualTo("正在烧录");
        assertThat(current.url()).isEqualTo("BV1xx411c7mD");
        assertThat(current.targetLanguage()).isEqualTo("en");
        assertThat(current.subtitles().get(0).getTranslatedText()).isEqualTo("published");
        assertThat(Files.readString(root.resolve(id).resolve("task_meta.json"))).contains("\"stage\":\"translating\"");
    }

    @Test
    void cursorSurvivesInsertionsAndDeletionAtATiedTimestamp() throws Exception {
        String first = fixture("00000000-0000-0000-0000-000000000001", 3);
        String boundary = fixture("00000000-0000-0000-0000-000000000002", 2);
        String tied = fixture("00000000-0000-0000-0000-000000000003", 2);
        String last = fixture("00000000-0000-0000-0000-000000000004", 1);
        store.load();

        var page = store.page(2, null);
        assertThat(page.items()).extracting(TaskSummary::taskId).containsExactly(first, boundary);
        assertThat(page.nextCursor()).isNotBlank();

        String inserted = store.create(java.util.UUID.randomUUID().toString(), request("av170001")).getTaskId();
        store.remove(boundary);
        var next = store.page(2, page.nextCursor());
        assertThat(next.items()).extracting(TaskSummary::taskId).containsExactly(tied, last);
        assertThat(next.nextCursor()).isNull();
        assertThat(store.page(1, null).items()).extracting(TaskSummary::taskId).containsExactly(inserted);
    }

    @Test
    void invalidPageSizesAndCursorsAreRejected() {
        assertThatThrownBy(() -> store.page(0, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.page(101, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.page(20, "invalid")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void interruptedReplacementLeavesTheLastCompleteSnapshotAndIgnoresTemporaryFiles() throws Exception {
        var task = store.create(java.util.UUID.randomUUID().toString(), request("av170001"));
        String id = task.getTaskId();
        Path dir = root.resolve(id);
        task.setStage(FAILED);
        task.setMessage("last complete");
        Path backup = dir.resolve("task_meta.json.bak");
        // Make backup rotation fail after the candidate has been written.
        Files.createDirectory(backup);
        Files.writeString(backup.resolve("unmovable"), "fixture");
        assertThatThrownBy(() -> store.save(task)).isInstanceOf(TaskStorageException.class);
        assertThat(store.progress(id).stage()).isEqualTo(DOWNLOADING);
        Files.delete(backup.resolve("unmovable"));
        Files.delete(backup);
        store.save(task);

        Files.writeString(dir.resolve("task_meta-crashed.tmp"), "{\"stage\":\"completed\"");
        createStore();
        store.load();
        assertThat(store.progress(id).stage()).isEqualTo(FAILED);
        assertThat(store.progress(id).message()).isEqualTo("last complete");
    }

    @Test
    void restoresTheLegacyBackupAndDoesNotReplaceItWithCorruptPrimary() throws Exception {
        String id = fixture("00000000-0000-0000-0000-000000000010", 42);
        Path dir = root.resolve(id);
        Path primary = dir.resolve("task_meta.json");
        Path backup = dir.resolve("task_meta.json.bak");
        String legacy = Files.readString(primary);
        Files.move(primary, backup);
        Files.writeString(primary, legacy + "{");
        store.load();
        assertThat(store.detail(id).createdAt()).isEqualTo(42);
        assertThat(Files.readString(backup)).isEqualTo(legacy);
        assertThat(new ObjectMapper().readTree(primary.toFile()).path("task_id").asText()).isEqualTo(id);
    }

    private String fixture(String id, long createdAt) throws Exception {
        Path dir = Files.createDirectory(root.resolve(id));
        Files.writeString(dir.resolve("task_meta.json"),
                "{\"task_id\":\"" + id + "\",\"stage\":\"failed\",\"created_at\":" + createdAt + "}");
        return id;
    }

    private ProcessRequest request(String url) {
        var request = new ProcessRequest();
        request.setUrl(url);
        request.setTargetLanguage("en");
        return request;
    }
}
