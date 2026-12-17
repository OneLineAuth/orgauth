package com.orgauth.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 单机内存限流：登录 10/min、/check 600,000/min（可配）。
 *
 * <p>计数只在单实例内有效（ADR-018 §4）。多节点部署时把
 * {@code orgauth.rate-limit.node-count} 设为实际实例数，阈值按节点数放大：
 * 集群总阈值 ≈ 每节点值 × N。选择"放大阈值"而不是"DB/Redis 共享计数"，是因为
 * 限流要防的是刷量而不是精确配额——共享计数会把 DB 抖动变成全站 429，得不偿失。</p>
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);
    private static final long WINDOW_SECONDS = 60;
    private final RateLimitProperties properties;
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    public RateLimitFilter(RateLimitProperties properties) {
        this.properties = properties;
        if (properties.getNodeCount() > 1) {
            log.info("多节点限流已按节点数放大：nodeCount={} login={}/min check={}/min（每节点）",
                    properties.getNodeCount(), properties.effectiveLoginPerMinute(),
                    properties.effectiveCheckPerMinute());
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!properties.isEnabled()) return true;
        String path = request.getRequestURI();
        return !"/api/v1/auth/login".equals(path)
                && !"/api/v1/auth/demo-login".equals(path)
                && !"/api/v1/check".equals(path)
                && !"/api/v1/check/batch".equals(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();
        boolean login = "/api/v1/auth/login".equals(path) || "/api/v1/auth/demo-login".equals(path);
        int limit = login ? properties.effectiveLoginPerMinute()
                : properties.effectiveCheckPerMinute();
        String key = (login ? "login:" : "check:") + clientKey(request);
        long now = Instant.now().getEpochSecond();
        long windowStart = now - (now % WINDOW_SECONDS);

        Window window = windows.compute(key, (k, old) -> {
            if (old == null || old.start != windowStart) return new Window(windowStart, 1);
            return new Window(old.start, old.count + 1);
        });

        if (window.count > limit) {
            response.setStatus(429);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write(
                    "{\"code\":\"TS-COM-4290\",\"message\":\"请求过于频繁，请稍后再试\",\"data\":null}");
            return;
        }
        chain.doFilter(request, response);
    }

    private String clientKey(HttpServletRequest request) {
        if (request.getRequestURI().startsWith("/api/v1/check")) {
            String apiKey = request.getHeader("X-API-Key");
            if (apiKey != null && !apiKey.isBlank()) return "key:" + apiKey;
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) return forwarded.split(",")[0].trim();
        return request.getRemoteAddr() == null ? "unknown" : request.getRemoteAddr();
    }

    private record Window(long start, int count) {
    }
}
