package com.orgauth.test.web;

import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.web.TenantHeaderFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TD-006：三份 TenantHeaderFilter 收口到 common 后的行为契约。
 *
 * <p>重点不是"能 set"，而是"请求结束后一定 clear"——
 * Tomcat 线程池复用，漏一次就是跨租户数据泄露 / 操作人串号。</p>
 */
class TenantHeaderFilterTest {

    private final TenantHeaderFilter filter = new TenantHeaderFilter();

    @AfterEach
    void cleanup() {
        TenantContext.clear();
        ActorContext.clear();
        MDC.clear();
    }

    @Test
    @DisplayName("租户/操作人/trace 在请求内生效，请求结束后全部清理")
    void setsAndClearsContexts() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(TenantHeaderFilter.TENANT_HEADER, "T-TD006");
        request.addHeader(TenantHeaderFilter.ACTOR_HEADER, "P-TD006");
        request.addHeader(TenantHeaderFilter.TRACE_HEADER, "trace-td006");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<String> tenantInside = new AtomicReference<>();
        AtomicReference<String> actorInside = new AtomicReference<>();
        AtomicReference<String> traceInside = new AtomicReference<>();
        filter.doFilter(request, response, (req, res) -> {
            tenantInside.set(TenantContext.peek());
            actorInside.set(ActorContext.current());
            traceInside.set(MDC.get(TenantHeaderFilter.TRACE_MDC_KEY));
        });

        assertThat(tenantInside.get()).isEqualTo("T-TD006");
        assertThat(actorInside.get()).isEqualTo("P-TD006");
        assertThat(traceInside.get()).isEqualTo("trace-td006");
        assertThat(response.getHeader(TenantHeaderFilter.TRACE_HEADER)).isEqualTo("trace-td006");

        assertThat(TenantContext.peek()).as("请求结束必须清租户").isNull();
        assertThat(ActorContext.current()).isEqualTo(ActorContext.ANONYMOUS);
        assertThat(MDC.get(TenantHeaderFilter.TRACE_MDC_KEY)).isNull();
    }

    @Test
    @DisplayName("没有租户头：不设默认租户，让下游 fail-closed")
    void noTenantHeaderDoesNotSetDefault() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<String> tenantInside = new AtomicReference<>();
        filter.doFilter(request, response, (req, res) -> tenantInside.set(TenantContext.peek()));

        assertThat(tenantInside.get()).isNull();
        assertThat(TenantContext.peek()).isNull();
    }

    @Test
    @DisplayName("没有 trace 头：生成一个并写回响应头")
    void generatesTraceIdWhenMissing() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<String> traceInside = new AtomicReference<>();
        filter.doFilter(request, response, (req, res) ->
                traceInside.set(MDC.get(TenantHeaderFilter.TRACE_MDC_KEY)));

        assertThat(traceInside.get()).isNotBlank();
        assertThat(response.getHeader(TenantHeaderFilter.TRACE_HEADER))
                .isEqualTo(traceInside.get());
    }
}
