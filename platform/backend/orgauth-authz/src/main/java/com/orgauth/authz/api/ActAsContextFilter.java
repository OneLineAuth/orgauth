package com.orgauth.authz.api;

import com.orgauth.authz.app.ActAsContext;
import com.orgauth.authz.app.ActAsService;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.web.AdminAuthFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Act as 的请求级生效点：把已通过管理员校验的 {@code X-Act-As} 翻译成
 * "本次请求以目标人员身份判定"。
 *
 * <p><b>只改身份，不改授权</b>：这里把 {@link ActorContext} 从管理员换成目标人员，
 * 后续 {@code /check}、{@code /auth/me}、{@code /visible-orgs} 等都会按目标人员解析
 * 任职与可见范围；不会把管理员的角色/范围叠加进来。</p>
 *
 * <p><b>非管理员 403 不在这里判</b>：由 common 的 {@code AdminAuthFilter} 统一拦截，
 * 保证 org/assign 等服务也执行同一条边界；这里再校验一次目标是否存在且落在
 * 管理员可见范围内。开关关闭时整段逻辑被跳过（完全忽略该头）。</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 16)
public class ActAsContextFilter extends OncePerRequestFilter {

    private final ActAsService service;

    public ActAsContextFilter(ActAsService service) {
        this.service = service;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        // 切换接口自身不参与代看：它要在管理员身份下写 ACT_AS_SWITCH，
        // 不能因为浏览器残留的 X-Act-As 把审计操作人写成目标人员。
        return path.startsWith("/internal/")
                || path.startsWith("/actuator")
                || path.equals("/health")
                || path.equals("/error")
                || path.startsWith("/api/v1/system/")
                || path.equals("/api/v1/auth/login")
                || path.equals("/api/v1/auth/providers")
                // ADR-020：license 恢复通道不参与代看
                || path.startsWith("/api/v1/license/")
                || path.startsWith("/api/v1/auth/act-as");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String target = request.getHeader(AdminAuthFilter.ACT_AS_HEADER);
        if (!service.enabled() || target == null || target.isBlank()) {
            chain.doFilter(request, response);
            return;
        }

        String admin = ActorContext.current();
        if (admin == null || admin.isBlank() || ActorContext.ANONYMOUS.equals(admin)) {
            writeForbidden(response, "无法确定代看发起人");
            return;
        }

        try {
            service.requireTarget(admin, target);
        } catch (BizException e) {
            writeForbidden(response, e.getDetail() == null ? e.getMessage() : e.getDetail());
            return;
        } catch (RuntimeException e) {
            // 目标校验依赖数据库；异常时 fail-closed，不能"校验失败就按管理员继续"
            writeForbidden(response, "代看目标校验失败");
            return;
        }

        ActAsContext.set(admin, target.trim());
        ActorContext.set(target.trim());
        try {
            chain.doFilter(request, response);
        } finally {
            // 线程池复用：恢复管理员身份，再由外层 TenantHeaderFilter 统一清理。
            ActorContext.set(admin);
            ActAsContext.clear();
        }
    }

    private static void writeForbidden(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"TS-AUTH-1002\",\"message\":\""
                + message.replace("\\", "\\\\").replace("\"", "\\\"")
                + "\",\"data\":null}");
    }
}
