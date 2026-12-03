package com.bili.translator.config;

import com.bili.translator.util.JwtUtil;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Component
public class JwtAuthInterceptor implements HandlerInterceptor {
    public static final String AUTHENTICATED = JwtAuthInterceptor.class.getName() + ".authenticated";

    private final AppProperties properties;

    public JwtAuthInterceptor(AppProperties properties) {
        this.properties = properties;
    }

    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    public @interface AllowWithoutJwt {}

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        if (!(handler instanceof HandlerMethod method)
                || !AnnotatedElementUtils.hasAnnotation(method.getBeanType(), RestController.class)) return true;

        if (Boolean.TRUE.equals(request.getAttribute(AUTHENTICATED))) return true;
        String authorization = request.getHeader("Authorization");
        if (authorization != null && authorization.startsWith("Bearer ")
                && JwtUtil.validateToken(authorization.substring(7), properties.getJwtSecret())) {
            request.setAttribute(AUTHENTICATED, true);
            return true;
        }
        if (method.hasMethodAnnotation(AllowWithoutJwt.class)) return true;

        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.getWriter().write("{\"error\":\"未登录或登录已过期\"}");
        return false;
    }
}
