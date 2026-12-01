package com.bili.translator.config;

import com.bili.translator.service.TaskAccessService;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;

@Component
public class WsAuthInterceptor implements HandshakeInterceptor {
    public static final String TASK_ID_ATTRIBUTE = WsAuthInterceptor.class.getName() + ".taskId";
    private final TaskAccessService taskAccess;

    public WsAuthInterceptor(TaskAccessService taskAccess) {
        this.taskAccess = taskAccess;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        if (request instanceof ServletServerHttpRequest servletRequest) {
            var servlet = servletRequest.getServletRequest();
            String path = servlet.getRequestURI().substring(servlet.getContextPath().length());
            if (path.startsWith("/ws/")) {
                String taskId = path.substring("/ws/".length());
                if (taskAccess.permits(servlet.getParameter("ticket"), taskId, TaskAccessService.Purpose.PROGRESS)) {
                    attributes.put(TASK_ID_ATTRIBUTE, taskId);
                    return true;
                }
            }
        }
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        return false;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }
}
