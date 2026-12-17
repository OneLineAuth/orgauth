package com.orgauth.common.web;

import com.orgauth.common.temporal.ActorContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * /check 的外部调用方 API Key 校验（可选，默认关闭）。
 *
 * <p>管理端沙箱已经通过 AdminAuthFilter 认证，允许无 API Key；
 * 外部业务系统必须带 X-API-Key。生产建议开启。</p>
 */
public class CheckApiKeyFilter extends OncePerRequestFilter {

    public static final String API_KEY_HEADER = "X-API-Key";

    private final AdminAuthProperties properties;

    public CheckApiKeyFilter(AdminAuthProperties properties) {
        this.properties = properties;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        boolean checkPath = "/api/v1/check".equals(path) || "/api/v1/check/batch".equals(path) || "/api/v1/org-snapshot".equals(path)
                || "/api/v1/visible-orgs".equals(path) || "/api/v1/my-context".equals(path);
        return !checkPath || !properties.isCheckRequireApiKey();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String key = request.getHeader(API_KEY_HEADER);
        if (key != null && !key.isBlank() && properties.getCheckApiKey() != null
                && !properties.getCheckApiKey().isBlank()
                && java.security.MessageDigest.isEqual(
                        key.getBytes(StandardCharsets.UTF_8),
                        properties.getCheckApiKey().getBytes(StandardCharsets.UTF_8))) {
            chain.doFilter(request, response);
            return;
        }

        // 管理端已经过 AdminAuthFilter，此处放行沙箱
        String actor = ActorContext.current();
        if (actor != null && !actor.isBlank() && !ActorContext.ANONYMOUS.equals(actor)) {
            chain.doFilter(request, response);
            return;
        }

        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"TS-COM-9010\",\"message\":\"缺少有效的 X-API-Key\",\"data\":null}");
    }
}
