package com.bili.translator.config;

import com.bili.translator.controller.SubtitleController.SubtitleUpdate;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;

@ControllerAdvice(basePackages = "com.bili.translator.controller")
public class RequestBodyLimits extends RequestBodyAdviceAdapter {
    private static final int DEFAULT_BYTES = 32 * 1024;
    private static final int SUBTITLE_BYTES = 16 * 1024 * 1024;

    @Override
    public boolean supports(MethodParameter parameter, Type targetType,
                            Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage input, MethodParameter parameter, Type targetType,
                                          Class<? extends HttpMessageConverter<?>> converterType) throws IOException {
        int maximum = targetType == SubtitleUpdate.class ? SUBTITLE_BYTES : DEFAULT_BYTES;
        if (input.getHeaders().getContentLength() > maximum) throw tooLarge();
        InputStream stream = new LimitedBody(input.getBody(), maximum);
        return new HttpInputMessage() {
            @Override public InputStream getBody() { return stream; }
            @Override public HttpHeaders getHeaders() { return input.getHeaders(); }
        };
    }

    private static ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "请求体超过大小上限");
    }

    private static final class LimitedBody extends InputStream {
        private final InputStream source;
        private int remaining;

        private LimitedBody(InputStream source, int maximum) {
            this.source = source;
            remaining = maximum;
        }

        @Override
        public int read() throws IOException {
            int value = source.read();
            if (value >= 0 && --remaining < 0) throw tooLarge();
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int count = source.read(buffer, offset, Math.min(length, remaining + 1));
            if (count >= 0 && (remaining -= count) < 0) throw tooLarge();
            return count;
        }
    }
}
