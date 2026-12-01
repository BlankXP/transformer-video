package com.bili.translator.pipeline;

import com.bili.translator.config.AppProperties;
import com.bili.translator.model.ProcessRequest;
import com.bili.translator.model.SubtitleEntry;
import com.bili.translator.model.TaskProgress;
import com.bili.translator.model.TaskResult;
import com.bili.translator.model.TaskSummary;
import com.bili.translator.service.FileManager;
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
    void publishesIndependentSnapshotsAndAnAtomicProgressView() throws Exception {
        ProcessRequest request = request("BV1xx411c7mD");
        var working = store.create(request);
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

        String inserted = store.create(request("av170001")).getTaskId();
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
