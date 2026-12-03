package com.bili.translator.controller;

import com.bili.translator.config.AppProperties;
import com.bili.translator.config.JwtAuthInterceptor;
import com.bili.translator.config.RequestBodyLimits;
import com.bili.translator.config.WsAuthInterceptor;
import com.bili.translator.model.ProcessRequest;
import com.bili.translator.model.DownloadTicketRequest;
import com.bili.translator.pipeline.PipelineProcessor;
import com.bili.translator.pipeline.TaskStore;
import com.bili.translator.pipeline.MediaPipeline;
import com.bili.translator.service.FileManager;
import com.bili.translator.service.AccessTicketService;
import com.bili.translator.service.TaskAccessService;
import com.bili.translator.service.VideoDownloader;
import com.bili.translator.util.JwtUtil;
import com.bili.translator.websocket.ProgressWebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class VideoAccessTest {
    @TempDir
    Path root;
    private MockMvc mvc;
    private String id;
    private String authorization;
    private TaskAccessService taskAccess;

    @BeforeEach
    void setUp() {
        AppProperties properties = new AppProperties();
        properties.setTempDir(root.toString());
        properties.setJwtSecret("test-signing-value-only-for-local-test-run");
        properties.setAuthPassword("fixture-password");
        authorization = "Bearer " + JwtUtil.generateToken("tester", properties.getJwtSecret(), 60000);
        taskAccess = new TaskAccessService();
        var downloader = new VideoDownloader(properties) {
            @Override
            public Path download(String url, Path dir, BiConsumer<Float, String> progress) throws Exception {
                return Files.writeString(dir.resolve("video.mp4"), "0123456789");
            }
        };
        var files = new FileManager(properties);
        var store = new TaskStore(properties, files);
        var media = new MediaPipeline(store, files, downloader, null, null, null, null, null,
                new ProgressWebSocketHandler(store));
        var processor = new PipelineProcessor(properties, files, store, media, null, Runnable::run);
        var request = new ProcessRequest();
        request.setUrl("BV1xx411c7mD");
        request.setTranslateSubtitles(false);
        id = processor.submit(request).taskId();
        mvc = MockMvcBuilders.standaloneSetup(new VideoController(processor, taskAccess),
                        new DownloadController(processor, new AccessTicketService()),
                        new SubtitleController(processor), new AuthController(properties))
                .setControllerAdvice(new RequestBodyLimits())
                .addInterceptors(new JwtAuthInterceptor(properties)).build();
    }

    @Test
    void protectedHandlersRequireJwtBeforeReadingTheirBodies() throws Exception {
        mvc.perform(post("/api/video/process").contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(put("/api/subtitle/" + id).contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/login").contentType("application/json")
                        .content("{\"username\":\"admin\",\"password\":\"fixture-password\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.token").isNotEmpty());
    }

    @Test
    void rejectsAnOversizedJsonBodyAtTheControllerBoundary() throws Exception {
        mvc.perform(post("/api/auth/login").contentType("application/json")
                        .content("{\"username\":\"" + "x".repeat(32 * 1024) + "\"}"))
                .andExpect(status().is(413));
    }

    @Test
    void progressIsLightweightAndHistoryKeepsTheLegacyList() throws Exception {
        String progress = "/api/video/" + id + "/progress";
        mvc.perform(get(progress)).andExpect(status().isUnauthorized());
        mvc.perform(get(progress).header("Authorization", authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stage").value("completed"))
                .andExpect(jsonPath("$.progress").value(1.0))
                .andExpect(jsonPath("$.subtitles").doesNotExist())
                .andExpect(jsonPath("$.issues").doesNotExist())
                .andExpect(jsonPath("$.url").doesNotExist());
        mvc.perform(get("/api/video/tasks/page").param("limit", "1").header("Authorization", authorization))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].stage").value("completed"))
                .andExpect(jsonPath("$.items[0].subtitles").doesNotExist());
        mvc.perform(get("/api/video/tasks/page").param("cursor", "invalid").header("Authorization", authorization))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/video/tasks").header("Authorization", authorization))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].stage").value("completed"));
    }

    @Test
    void directAndTicketDownloadsServeTheSameArtifact() throws Exception {
        String direct = "/api/video/" + id + "/download";
        var mapper = new ObjectMapper();
        String response = mvc.perform(post("/api/download-ticket").header("Authorization", authorization)
                        .contentType("application/json")
                        .content(mapper.writeValueAsString(new DownloadTicketRequest(id, "video"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String ticket = mapper.readTree(response).path("ticket").asText();
        String filename = "attachment; filename=\"" + id + "_video.mp4\"";
        mvc.perform(get(direct).header("Authorization", authorization))
                .andExpect(status().isOk()).andExpect(header().string("Content-Disposition", filename))
                .andExpect(content().string("0123456789"));
        mvc.perform(get("/api/download/" + ticket))
                .andExpect(status().isOk()).andExpect(header().string("Content-Disposition", filename))
                .andExpect(content().string("0123456789"));
        mvc.perform(get("/api/download/" + ticket)).andExpect(status().isGone());
    }

    @Test
    void authorizedPreviewSupportsRepeatedRangeRequestsAndIsNotCached() throws Exception {
        String stream = "/api/video/" + id + "/stream";
        mvc.perform(get(stream)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/video/" + id + "/access/preview")).andExpect(status().isUnauthorized());
        String ticket = issue("preview");
        for (String bytes : new String[]{"bytes=0-1", "bytes=5-6"}) {
            var result = mvc.perform(get(stream).param("ticket", ticket).header("Range", bytes))
                    .andExpect(request().asyncStarted()).andReturn();
            mvc.perform(asyncDispatch(result))
                    .andExpect(status().isPartialContent())
                    .andExpect(header().string("Cache-Control", "private, no-store"))
                    .andExpect(header().string("Content-Length", "2"));
        }
    }

    @Test
    void websocketHandshakeConsumesOnlyItsScopedTicket() throws Exception {
        String progress = issue("progress");
        var interceptor = new WsAuthInterceptor(taskAccess);
        var servlet = new MockHttpServletRequest("GET", "/ws/" + id);
        servlet.setParameter("ticket", progress);
        var request = new ServletServerHttpRequest(servlet);
        var response = new ServletServerHttpResponse(new MockHttpServletResponse());
        var attributes = new HashMap<String, Object>();

        assertThat(interceptor.beforeHandshake(request, response, null, attributes)).isTrue();
        assertThat(attributes).containsEntry(WsAuthInterceptor.TASK_ID_ATTRIBUTE, id);
        assertThat(interceptor.beforeHandshake(request, response, null, new HashMap<>())).isFalse();
    }

    private String issue(String purpose) throws Exception {
        var response = mvc.perform(post("/api/video/" + id + "/access/" + purpose).header("Authorization", authorization))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse();
        return new ObjectMapper().readTree(response.getContentAsString()).get("ticket").asText();
    }
}
