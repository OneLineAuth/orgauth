package com.orgauth.authz.api;

import com.orgauth.authz.app.CallerContext;
import com.orgauth.common.web.AdminAuthProperties;
import com.orgauth.common.web.AdminTokenService;
import com.orgauth.common.web.CheckApiKeyFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 判定调用方识别：在认证过滤器之后把 {@code client_id} 放进 {@link CallerContext}。
 *
 * <p><b>为什么不能放进 CheckApiKeyFilter</b>：那个过滤器只在
 * {@code check-require-api-key=true} 时才运行；默认关闭时完全跳过，
 * 而统计口径要求"控制台沙箱 / 凭据名 / NULL"三态在所有模式下都成立。</p>
 *
 * <p><b>三态判定顺序</b>：</p>
 * <ol>
 *   <li>带有效 {@code X-API-Key} 且配置了归属名 → 归属名（{@code check-api-key-name}）；</li>
 *   <li>带已验签的 Bearer（管理端控制台） → {@link CallerContext#SANDBOX}；</li>
 *   <li>其余（含有效 Key 但未配归属名） → NULL，统计时单列并告警。</li>
 * </ol>
 *
 * <p>本过滤器只读请求头，不改变任何认证/放行结果；识别失败一律降级为 NULL，
 * 绝不让"统计标识取不到"影响判定。</p>
 */
@Component
public class DecisionCallerFilter extends OncePerRequestFilter {

    private static final String CHECK_PATH = "/api/v1/check";
    private static final String BATCH_CHECK_PATH = "/api/v1/check/batch";

    private final AdminAuthProperties properties;
    private final AdminTokenService tokenService;

    public DecisionCallerFilter(AdminAuthProperties properties, AdminTokenService tokenService) {
        this.properties = properties;
        this.tokenService = tokenService;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !CHECK_PATH.equals(path) && !BATCH_CHECK_PATH.equals(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            CallerContext.set(resolve(request));
            chain.doFilter(request, response);
        } finally {
            // 与 TenantContext 同一生命周期：线程池复用，漏清就是调用方串号
            CallerContext.clear();
        }
    }

    private String resolve(HttpServletRequest request) {
        try {
            String apiKey = request.getHeader(CheckApiKeyFilter.API_KEY_HEADER);
            if (isConfiguredApiKey(apiKey)) {
                String name = properties.getCheckApiKeyName();
                return name == null || name.isBlank() ? null : name.trim();
            }
            if (isVerifiedConsoleRequest(request)) {
                return CallerContext.SANDBOX;
            }
            return null;
        } catch (RuntimeException e) {
            // 统计标识是"锦上添花"，任何解析异常都不能影响 /check 的判定可用性
            return null;
        }
    }

    private boolean isConfiguredApiKey(String presented) {
        String configured = properties.getCheckApiKey();
        if (presented == null || presented.isBlank() || configured == null || configured.isBlank()) {
            return false;
        }
        return java.security.MessageDigest.isEqual(
                presented.getBytes(StandardCharsets.UTF_8),
                configured.getBytes(StandardCharsets.UTF_8));
    }

    private boolean isVerifiedConsoleRequest(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return false;
        }
        String token = authorization.substring("Bearer ".length()).trim();
        return !token.isEmpty() && tokenService.verify(token) != null;
    }
}
