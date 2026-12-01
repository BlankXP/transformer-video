package com.bili.translator.pipeline;

import org.junit.jupiter.api.Test;

import static com.bili.translator.pipeline.PipelineProcessor.normalizeUrl;
import static org.assertj.core.api.Assertions.assertThat;

class PipelineProcessorNormalizeUrlTest {
    @Test
    void keepsYoutubeVideoIdentityAcrossEquivalentLinks() {
        String first = normalizeUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ");
        assertThat(first).isEqualTo(normalizeUrl("https://youtu.be/dQw4w9WgXcQ?t=40"));
        assertThat(first).isEqualTo(normalizeUrl("https://www.youtube.com/shorts/dQw4w9WgXcQ"));
        assertThat(first).isNotEqualTo(normalizeUrl("https://www.youtube.com/watch?v=9bZkp7q19f0"));
        assertThat(first).isNotEqualTo(normalizeUrl("https://www.youtube.com/watch?v=dqw4w9wgxcq"));
        assertThat(first).isNotEqualTo(normalizeUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PLExample"));
    }

    @Test
    void preservesBilibiliPartAndCaseSensitiveId() {
        String withoutPart = normalizeUrl("BV1xx411c7mD");
        assertThat(withoutPart).isEqualTo(normalizeUrl("https://www.bilibili.com/video/BV1xx411c7mD?p=1"));
        assertThat(withoutPart).isNotEqualTo(normalizeUrl("https://www.bilibili.com/video/BV1xx411c7mD?p=2"));
        assertThat(withoutPart).isNotEqualTo(normalizeUrl("https://www.bilibili.com/video/BV1xx411c7md"));
        assertThat(normalizeUrl("av170001")).isEqualTo(normalizeUrl("https://www.bilibili.com/video/AV170001/"));
    }

    @Test
    void preservesUnrecognizedQueryParametersWithoutUnsafeCanonicalization() {
        assertThat(normalizeUrl("https://b23.tv/shortCode?p=1"))
                .isNotEqualTo(normalizeUrl("https://b23.tv/shortCode?p=2"));
        assertThat(normalizeUrl("https://www.youtube.com/watch?v=abc"))
                .isNotEqualTo(normalizeUrl("https://www.youtube.com/watch?v=xyz"));
    }

    @Test
    void blankOrInvalidInputHasNoKey() {
        assertThat(normalizeUrl(null)).isEmpty();
        assertThat(normalizeUrl("   ")).isEmpty();
        assertThat(normalizeUrl("invalid")).isEmpty();
    }
}
