package com.wce.smartbot.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Simple fixed-window rate limiter, keyed by client IP.
 * Applied to {@code /api/chat} and {@code /api/feedback}.
 */
@Component
public class RateLimitInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(RateLimitInterceptor.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_TRACKED_KEYS = 10_000;

    private final int maxRequests;
    private final long windowMillis;
    private final Map<String, Window> counters = new ConcurrentHashMap<>();

    private record Window(long start, int count) {}

    public RateLimitInterceptor(
            @Value("${app.rate-limit.max-requests:15}") int maxRequests,
            @Value("${app.rate-limit.window-seconds:60}") long windowSeconds) {
        this.maxRequests = maxRequests;
        this.windowMillis = windowSeconds * 1000;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {

        // Health and CORS preflight are never rate limited (interceptor only mapped to specific paths)
        String clientIp = resolveClientIp(request);
        final boolean[] allowed = {false};

        counters.compute(clientIp, (key, current) -> {
            long now = System.currentTimeMillis();
            if (current == null || now - current.start() >= windowMillis) {
                allowed[0] = true;
                return new Window(now, 1);
            }
            if (current.count() < maxRequests) {
                allowed[0] = true;
                return new Window(current.start(), current.count() + 1);
            }
            allowed[0] = false;
            return current;
        });

        if (counters.size() > MAX_TRACKED_KEYS) {
            purgeStale();
        }

        if (!allowed[0]) {
            Window w = counters.get(clientIp);
            long retryAfterMs = w != null ? Math.max(0, w.start() + windowMillis - System.currentTimeMillis()) : windowMillis;
            response.setStatus(429);
            response.setContentType("application/json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setHeader("Retry-After", String.valueOf(Math.max(1, retryAfterMs / 1000)));
            response.getWriter().write(MAPPER.writeValueAsString(
                    Map.of("error", "Too many requests. Please wait a moment and try again.")));
            log.warn("Rate limit exceeded for {}", clientIp);
            return false;
        }
        return true;
    }

    private String resolveClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    private void purgeStale() {
        long now = System.currentTimeMillis();
        counters.entrySet().removeIf(e -> now - e.getValue().start() >= windowMillis);
    }
}
