package com.bili.translator.controller;

import com.bili.translator.config.AppProperties;
import com.bili.translator.config.JwtAuthFilter;
import com.bili.translator.config.WsAuthInterceptor;
import com.bili.translator.model.ProcessRequest;
import com.bili.translator.pipeline.PipelineProcessor;
import com.bili.translator.service.FileManager;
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
        authorization = "Bearer " + JwtUtil.generateToken("tester", properties.getJwtSecret(), 60000);
        taskAccess = new TaskAccessService();
        var downloader = new VideoDownloader(properties) {
            @Override
            public Path download(String url, Path dir, BiConsumer<Float, String> progress) throws Exception {
                return Files.writeString(dir.resolve("video.mp4"), "0123456789");
            }
        };
        var processor = new PipelineProcessor(properties, new FileManager(properties), downloader,
                null, null, null, null, null, new ProgressWebSocketHandler(null), Runnable::run);
        var request = new ProcessRequest();
        request.setUrl("BV1xx411c7mD");
        request.setTranslateSubtitles(false);
        id = processor.submit(request).taskId();
        mvc = MockMvcBuilders.standaloneSetup(new VideoController(processor, taskAccess))
                .addFilters(new JwtAuthFilter(properties)).build();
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
