package com.orgauth.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

/**
 * 内部接口鉴权（契约 §13 / 决策 4）：共享密钥 + HMAC。
 *
 * <p>TD-007 快照回填 从 assign 收口到 common：org/authz 也要暴露 /internal 快照接口，
 * 不能每个服务复制一份安全过滤器（TD-006 的教训）。</p>
 *
 * <p>签名内容：{@code timestamp + "\n" + tenantId + "\n" + path}，时间窗 ±5 分钟。
 * 已知局限：签名不绑定请求体，5 分钟内可换 body 重放；内网同机 V1 接受。</p>
 */
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class InternalAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(InternalAuthFilter.class);
    private static final long WINDOW_SECONDS = 300L;
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final String secret;

    public InternalAuthFilter(String secret) {
        this.secret = secret;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/internal/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        // 未配置密钥时一律拒绝：宁可本地启动就报错，也不要内部接口裸奔
        if (secret == null || secret.isBlank()) {
            reject(response, "内部接口未配置密钥（orgauth.internal.token），已拒绝请求");
            return;
        }

        String timestamp = request.getHeader("X-Internal-Timestamp");
        String token = request.getHeader("X-Internal-Token");
        if (timestamp == null || token == null) {
            reject(response, "缺少 X-Internal-Timestamp / X-Internal-Token");
            return;
        }

        long ts;
        try {
            ts = Long.parseLong(timestamp);
        } catch (NumberFormatException e) {
            reject(response, "X-Internal-Timestamp 不是合法的 Unix 秒");
            return;
        }
        long now = Instant.now().getEpochSecond();
        if (Math.abs(now - ts) > WINDOW_SECONDS) {
            reject(response, "X-Internal-Timestamp 超出 ±" + WINDOW_SECONDS + " 秒时间窗");
            return;
        }

        String tenantId = request.getHeader("X-Tenant-Id");
        String expected = sign(timestamp, tenantId, request.getRequestURI());
        if (!constantTimeEquals(expected, token)) {
            reject(response, "内部签名校验失败");
            return;
        }

        chain.doFilter(request, response);
    }

    private String sign(String timestamp, String tenantId, String path) {
        String payload = timestamp + "\n" + (tenantId == null ? "" : tenantId) + "\n" + path;
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            return Base64.getEncoder().encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC 计算失败", e);
        }
    }

    private boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    private void reject(HttpServletResponse response, String message) throws IOException {
        log.warn("内部接口拒绝：{}", message);
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"TS-COM-0401\",\"message\":\"" + message + "\"}");
    }
}
