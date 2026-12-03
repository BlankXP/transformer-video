package com.bili.translator.controller;

import com.bili.translator.config.AppProperties;
import com.bili.translator.config.JwtAuthInterceptor.AllowWithoutJwt;
import com.bili.translator.util.JwtUtil;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AppProperties properties;
    private final LoginAttempts attempts = new LoginAttempts(4096);

    public AuthController(AppProperties properties) {
        this.properties = properties;
    }

    @PostMapping("/login")
    @AllowWithoutJwt
    public ResponseEntity<?> login(@RequestBody Map<String, String> body, HttpServletRequest request) {
        String username = body.get("username");
        String password = body.get("password");
        if (username == null || password == null || username.length() > 256 || password.length() > 1024) {
            return ResponseEntity.badRequest().body(Map.of("error", "请输入有效的用户名和密码", "code", "invalid_credentials_input"));
        }

        boolean usernameMatches = safeEquals(username, properties.getAuthUsername());
        boolean passwordMatches = safeEquals(password, properties.getAuthPassword());
        boolean valid = usernameMatches && passwordMatches;
        long retryAfter = attempts.record(clientIp(request), System.currentTimeMillis(), valid);
        if (retryAfter > 0) {
            return ResponseEntity.status(429).header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter))
                    .body(Map.of("error", "尝试过于频繁，请 " + retryAfter + " 秒后再试", "code", "login_rate_limited"));
        }
        if (!valid) {
            return ResponseEntity.status(401).body(Map.of("error", "用户名或密码错误", "code", "invalid_credentials"));
        }

        String token = JwtUtil.generateToken(username, properties.getJwtSecret(), properties.getJwtExpiration());
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(Map.of("token", token, "username", username));
    }

    private static boolean safeEquals(String a, String b) {
        return b != null && MessageDigest.isEqual(b.getBytes(StandardCharsets.UTF_8), a.getBytes(StandardCharsets.UTF_8));
    }

    private String clientIp(HttpServletRequest request) {
        if (properties.isTrustProxyHeaders()) {
            String realIp = request.getHeader("X-Real-IP");
            if (realIp != null && realIp.length() <= 64 && realIp.matches("[0-9a-fA-F:.]+")) return realIp;
        }
        return request.getRemoteAddr();
    }

    static final class LoginAttempts {
        private static final long LOCK_MS = 300_000;
        private static final long TTL_MS = 3_600_000;
        private final int capacity;
        private final Map<String, Attempt> entries = new HashMap<>();
        private long nextPurge;

        LoginAttempts(int capacity) {
            this.capacity = capacity;
        }

        synchronized long record(String ip, long now, boolean authenticated) {
            if (now >= nextPurge) {
                entries.values().removeIf(entry -> entry.expired(now));
                nextPurge = now + 60_000;
            }
            Attempt previous = entries.get(ip);
            if (previous != null && previous.expired(now)) {
                entries.remove(ip);
                previous = null;
            }
            if (previous != null && previous.lockedUntil > now) return (previous.lockedUntil - now + 999) / 1000;
            if (authenticated) {
                entries.remove(ip);
                return 0;
            }
            if (previous == null && entries.size() >= capacity) return 60;
            int count = previous == null ? 1 : previous.failures + 1;
            entries.put(ip, count >= 5 ? new Attempt(0, now + LOCK_MS, now) : new Attempt(count, 0, now));
            return 0;
        }

        private record Attempt(int failures, long lockedUntil, long lastFailure) {
            boolean expired(long now) {
                return lockedUntil <= now && now - lastFailure >= TTL_MS;
            }
        }
    }
}
