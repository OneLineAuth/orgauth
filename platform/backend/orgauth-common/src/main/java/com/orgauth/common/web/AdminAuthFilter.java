package com.orgauth.common.web;

import com.orgauth.common.error.ActAsErrorCode;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 管理端认证过滤器。
 *
 * <ul>
 *   <li>dev：沿用 X-Tenant-Id / X-Actor-Id（仅本地）；</li>
 *   <li>gateway：只接受受信网关注入的请求头 + 共享密钥；</li>
 *   <li>local：本地管理员 Bearer Token（HMAC）；默认关闭。</li>
 * </ul>
 */
public class AdminAuthFilter extends OncePerRequestFilter {

    public static final String GATEWAY_SECRET_HEADER = "X-Admin-Gateway-Secret";
    public static final String ROLE_HEADER = "X-Admin-Role";
    public static final String ROLE_ATTR = "orgauth.admin.role";

    /** 管理员代看（Act as）身份头；只允许管理端角色使用。 */
    public static final String ACT_AS_HEADER = "X-Act-As";

    /**
     * 允许使用 Act as 的管理端角色。
     *
     * <p>只认认证层角色，不认业务角色：{@code GROUP_ADMIN} 是演示环境的 authz 角色，
     * 预留给网关把 IdP 组映射成同名管理端角色的部署；{@code platform_admin} /
     * {@code tenant_admin} 是本地/gateway 认证既有的管理员角色。</p>
     */
    private static final java.util.Set<String> ACT_AS_ADMIN_ROLES =
            java.util.Set.of("platform_admin", "tenant_admin", "GROUP_ADMIN");

    /** 代看态只允许的业务只读路径（方法 + 精确路径）。 */
    private static final java.util.Set<String> ACT_AS_ALLOWED = java.util.Set.of(
            "GET /api/v1/org-tree",
            "GET /api/v1/org-views",
            "POST /api/v1/check",
            "GET /api/v1/auth/me",
            "GET /api/v1/auth/act-as",
            "POST /api/v1/auth/act-as",
            "DELETE /api/v1/auth/act-as",
            "GET /api/v1/visible-orgs");

    private final AdminAuthProperties properties;
    private final AdminTokenService tokenService;

    public AdminAuthFilter(AdminAuthProperties properties, AdminTokenService tokenService) {
        this.properties = properties;
        this.tokenService = tokenService;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/internal/")
                || path.startsWith("/actuator")
                || path.equals("/health")
                || path.equals("/error")
                || path.equals("/api/v1/auth/login")
                // 演示环境一键登录：未登录时调用（默认关闭，仅公开体验站开启）
                || path.equals("/api/v1/auth/demo-login")
                || path.equals("/api/v1/auth/providers")
                // ADR-020：license 状态/申请码/激活必须在登录页可用（含过期/缺失时）
                || path.startsWith("/api/v1/license/")
                // v1.5 P2/P3：白标与前端配置包必须在登录页就能读（纯展示元数据）
                || path.equals("/api/v1/system/branding")
                || path.equals("/api/v1/system/ui-config")
                // v1.6：认证模式必须在渲染登录页之前拿到；受鉴权会导致未登录读不到，
                // 前端只能猜模式（原 VITE_AUTH_MODE 缺陷的根因）。
                || path.equals("/api/v1/system/auth-config");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String mode = properties.getMode() == null ? "dev" : properties.getMode().trim().toLowerCase();

        // /check 是服务间入口：管理端沙箱可带 Bearer，外部调用方带 API Key。
        // 这里只做“有 Token 就解析”，是否放行交给 CheckApiKeyFilter。
        String checkPath = request.getRequestURI();
        if ("/api/v1/check".equals(checkPath) || "/api/v1/check/batch".equals(checkPath) || "/api/v1/org-snapshot".equals(checkPath)
                || "/api/v1/visible-orgs".equals(checkPath) || "/api/v1/my-context".equals(checkPath)) {
            AdminTokenService.Claims claims = tokenService.verify(bearer(request));
            if (claims != null) {
                TenantContext.set(claims.tenantId());
                ActorContext.set(claims.partyId());
                request.setAttribute(ROLE_ATTR, claims.role());
            }
            if (!guardActAs(request, claims == null ? null : claims.role(), response)) {
                return;
            }
            chain.doFilter(request, response);
            return;
        }

        if ("dev".equals(mode)) {
            // dev 模式没有可信角色，带 Act as 头一律按非管理员拒绝；
            // 该能力只在有真实管理端身份的 local/gateway 模式下可用。
            if (!guardActAs(request, null, response)) {
                return;
            }
            chain.doFilter(request, response);
            return;
        }

        if ("gateway".equals(mode)) {
            String secret = request.getHeader(GATEWAY_SECRET_HEADER);
            if (properties.getGatewaySecret() == null || properties.getGatewaySecret().isBlank()
                    || secret == null || !constantTimeEquals(secret, properties.getGatewaySecret())) {
                unauthorized(response);
                return;
            }
            String tenant = request.getHeader(TenantHeaderFilter.TENANT_HEADER);
            String actor = request.getHeader(TenantHeaderFilter.ACTOR_HEADER);
            if (tenant == null || tenant.isBlank() || actor == null || actor.isBlank()) {
                unauthorized(response);
                return;
            }
            String role = defaultIfBlank(request.getHeader(ROLE_HEADER), "tenant_admin");
            request.setAttribute(ROLE_ATTR, role);
            if (!guardActAs(request, role, response)) {
                return;
            }
            chain.doFilter(request, response);
            return;
        }

        if ("local".equals(mode)) {
            String token = bearer(request);
            AdminTokenService.Claims claims = tokenService.verify(token);
            if (claims == null) {
                unauthorized(response);
                return;
            }
            TenantContext.set(claims.tenantId());
            ActorContext.set(claims.partyId());
            request.setAttribute(ROLE_ATTR, claims.role());
            if (!guardActAs(request, claims.role(), response)) {
                return;
            }
            chain.doFilter(request, response);
            return;
        }

        unauthorized(response);
    }

    /**
     * Act as 头的第一道（也是所有服务共用的）安全边界：<b>只有管理员能带它</b>。
     *
     * <p>这里只做"调用方是否有资格使用该头"的拒绝，不解析/切换目标身份——
     * 目标是否在管理员的可见范围内、切换后的判定主体如何生效，由 authz 的
     * {@code ActAsContextFilter} 负责。这样 org/assign 等不关心代看的服务也会
     * 对非管理员携带该头返回 403，而不是静默忽略。</p>
     *
     * <p>关闭开关时完全不看该头（既不拒绝也不切换），满足"后端忽略"的语义。</p>
     *
     * @return true=可以继续；false=已写出 403，调用方必须立即返回
     */
    private boolean guardActAs(HttpServletRequest request, String role, HttpServletResponse response)
            throws IOException {
        if (!properties.isActAsEnabled()) {
            return true;
        }
        String target = request.getHeader(ACT_AS_HEADER);
        if (target == null || target.isBlank()) {
            return true;
        }
        if (role == null || !ACT_AS_ADMIN_ROLES.contains(role)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write(
                    "{\"code\":\"TS-AUTH-1002\",\"message\":\"X-Act-As 只允许管理员角色使用\",\"data\":null}");
            return false;
        }
        String methodPath = request.getMethod() + " " + request.getRequestURI();
        if (!ACT_AS_ALLOWED.contains(methodPath)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write(
                    "{\"code\":\"" + ActAsErrorCode.MANAGEMENT_FORBIDDEN.code()
                            + "\",\"message\":\"代看态下不允许访问管理接口："
                            + request.getRequestURI() + "\",\"data\":{\"path\":\""
                            + request.getRequestURI() + "\"}}");
            return false;
        }
        return true;
    }

    public static String roleOf(HttpServletRequest request) {
        Object v = request.getAttribute(ROLE_ATTR);
        return v == null ? "operator" : String.valueOf(v);
    }

    /** 是否为允许使用 Act as 的管理端角色（供切换接口自身再校验一次）。 */
    public static boolean isActAsAdminRole(String role) {
        return role != null && ACT_AS_ADMIN_ROLES.contains(role);
    }

    private static String bearer(HttpServletRequest request) {
        String auth = request.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) return null;
        return auth.substring("Bearer ".length()).trim();
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return java.security.MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String defaultIfBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static void unauthorized(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"TS-COM-9010\",\"message\":\"未认证或登录已过期\",\"data\":null}");
    }
}
