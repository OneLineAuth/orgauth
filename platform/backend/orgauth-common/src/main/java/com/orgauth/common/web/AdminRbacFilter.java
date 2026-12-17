package com.orgauth.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 管理端 RBAC：在 dev 以外强制粗粒度角色边界。
 *
 * <ul>
 *   <li>auditor：只读，任何写操作 403；</li>
 *   <li>operator：读 + 变更工单写（提交/执行/回滚/预览），不能改人员/组织/角色；</li>
 *   <li>tenant_admin / platform_admin：本租户管理写操作；</li>
 *   <li>dev：不启用（本地开发）；</li>
 * </ul>
 *
 * <p>业务权限（org:update / role:update / change:execute）仍由 authz 另行判定；
 * 这里是管理端角色的第一道粗粒度边界。</p>
 */
public class AdminRbacFilter extends OncePerRequestFilter {

    private static final String ROLE_AUDITOR = "auditor";
    private static final String ROLE_OPERATOR = "operator";
    private static final String ROLE_TENANT_ADMIN = "tenant_admin";
    private static final String ROLE_PLATFORM_ADMIN = "platform_admin";

    private final AdminAuthProperties properties;

    public AdminRbacFilter(AdminAuthProperties properties) {
        this.properties = properties;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String mode = properties.getMode() == null ? "dev" : properties.getMode().trim().toLowerCase();
        if ("dev".equals(mode)) return true;
        String path = request.getRequestURI();
        return path.startsWith("/internal/")
                || path.startsWith("/actuator")
                || path.equals("/health")
                || path.equals("/error")
                || path.startsWith("/api/v1/auth/")
                // ADR-020：license 激活/状态是恢复通道，不能被管理端 RBAC 挡掉
                || path.startsWith("/api/v1/license/")
                || path.equals("/api/v1/check")
                || path.equals("/api/v1/check/batch");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String role = AdminAuthFilter.roleOf(request);
        String method = request.getMethod();
        boolean read = "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)
                || "OPTIONS".equalsIgnoreCase(method);

        if (read) {
            chain.doFilter(request, response);
            return;
        }

        if (ROLE_AUDITOR.equals(role)) {
            forbidden(response);
            return;
        }

        if (ROLE_OPERATOR.equals(role)) {
            // 运营角色只能碰变更工单（含预览、提交、执行、回滚、重试）
            if (request.getRequestURI().startsWith("/api/v1/org-changes")) {
                chain.doFilter(request, response);
                return;
            }
            forbidden(response);
            return;
        }

        if (ROLE_TENANT_ADMIN.equals(role) || ROLE_PLATFORM_ADMIN.equals(role)) {
            chain.doFilter(request, response);
            return;
        }

        forbidden(response);
    }

    private static void forbidden(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"TS-COM-9011\",\"message\":\"当前管理端角色无权执行该操作\",\"data\":null}");
    }
}
