package com.orgauth.common.web;

import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * 租户 / 操作人 / trace_id 的唯一入口过滤器（TD-006 收口）。
 *
 * <p><b>为什么必须有一个过滤器，而不是在 Controller 里取请求头：</b>
 * TenantContext / ActorContext 都是 ThreadLocal，必须保证"请求进来先 set、请求出去一定 clear"。
 * Tomcat 线程池复用，漏一次就是跨租户数据泄露或操作人串号。
 *
 * <p><b>为什么放在 common 并由自动配置注册：</b>
 * 此前 org / assign / authz 各有一份同名实现（TD-006）。安全相关代码三份副本，
 * 意味着任何加固都要改三次且必然漏一次。common 的组件扫描不到（各服务只扫自己的包），
 * 因此必须由 {@code OrgAuthCommonAutoConfiguration} 显式注册 FilterRegistrationBean。
 *
 * <p>没有租户头时<b>不设默认租户</b>：让下游 fail-closed，而不是悄悄用某个租户兜底。
 * 骨架阶段用 {@code X-Tenant-Id} / {@code X-Actor-Id} 承载；接入 OAuth2 后改为从 token claim 解析。
 */
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class TenantHeaderFilter extends OncePerRequestFilter {

    public static final String TENANT_HEADER = "X-Tenant-Id";
    public static final String TRACE_HEADER = "X-Trace-Id";
    public static final String TRACE_MDC_KEY = "trace_id";
    public static final String ACTOR_HEADER = "X-Actor-Id";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String tenantId = request.getHeader(TENANT_HEADER);
        String traceId = request.getHeader(TRACE_HEADER);
        if (traceId == null || traceId.isBlank()) {
            traceId = UUID.randomUUID().toString().replace("-", "");
        }

        MDC.put(TRACE_MDC_KEY, traceId);
        response.setHeader(TRACE_HEADER, traceId);

        // 没有租户头时不 set，让下游 fail-closed；不提供"默认租户"兜底
        if (tenantId != null && !tenantId.isBlank()) {
            TenantContext.set(tenantId);
        }
        ActorContext.set(request.getHeader(ACTOR_HEADER));

        try {
            chain.doFilter(request, response);
        } finally {
            // 必须清理：Tomcat 线程池复用，漏一次就是跨租户数据泄露 / 操作人串号
            TenantContext.clear();
            ActorContext.clear();
            MDC.remove(TRACE_MDC_KEY);
        }
    }
}
