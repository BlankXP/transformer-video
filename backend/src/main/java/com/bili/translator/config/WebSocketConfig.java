package com.bili.translator.config;

import com.bili.translator.websocket.ProgressWebSocketHandler;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final ProgressWebSocketHandler progressWebSocketHandler;
    private final WsAuthInterceptor wsAuthInterceptor;
    private final AppProperties appProperties;

    public WebSocketConfig(ProgressWebSocketHandler progressWebSocketHandler,
                           WsAuthInterceptor wsAuthInterceptor, AppProperties appProperties) {
        this.progressWebSocketHandler = progressWebSocketHandler;
        this.wsAuthInterceptor = wsAuthInterceptor;
        this.appProperties = appProperties;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(progressWebSocketHandler, "/ws/{taskId}")
                .setAllowedOriginPatterns(WebConfig.parseOrigins(appProperties.getAllowedOrigins()).toArray(String[]::new))
                .addInterceptors(wsAuthInterceptor);
    }
}
