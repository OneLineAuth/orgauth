package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orgauth.authz.infra.ToolExecutionRow;
import com.orgauth.common.time.ClockProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 工具网关四步编排（契约 §9.1）——测试 1–8。
 *
 * <p>重点不在"能执行"，而在**不该执行的时候一次都不执行**：
 * DENY / REQUIRE_APPROVAL / consume 失败 / 已成功重放 / 已失败 —— 这五种情况
 * 都必须用 {@code never()} 断言 handler 与 reserve 没被调用，否则"少执行一步"
 * 这类缺陷在功能测试里完全看不出来。</p>
 */
class GuardedToolInvokerTest {

    private static final String TENANT = "T-ASOF-DEMO";
    private static final String TOOL = "mail.send";
    private static final String REQ = "req-1";
    private static final Instant NOW = Instant.parse("2026-12-08T10:00:00Z");

    private AuthorizationAppService authz;
    private QuotaConsumeService quota;
    private ToolExecutionStore store;
    private CountingHandler handler;
    private GuardedToolInvoker invoker;

    /** 计数器：证明"执行了几次"（E3 的单测版）。 */
    static class CountingHandler implements ToolHandler {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public String toolName() {
            return TOOL;
        }

        @Override
        public Object invoke(InvocationContext ctx) {
            calls.incrementAndGet();
            return Map.of("sent", true);
        }
    }

    @BeforeEach
    void setUp() {
        authz = mock(AuthorizationAppService.class);
        quota = mock(QuotaConsumeService.class);
        store = mock(ToolExecutionStore.class);
        handler = new CountingHandler();
        ToolHandlerRegistry registry = new ToolHandlerRegistry(List.of(handler));
        ClockProvider clock = mock(ClockProvider.class);
        when(clock.now()).thenReturn(NOW);
        when(store.toolIsActive(TENANT, TOOL)).thenReturn(true);
        invoker = new GuardedToolInvoker(authz, quota, store, registry,
                new ObjectMapper().registerModule(new JavaTimeModule()), clock);
    }

    private GuardedToolInvoker.Command cmd() {
        return new GuardedToolInvoker.Command(TENANT, TOOL, REQ, "P-ASOF2", null, "tool:call",
                Map.of("to", "alice@company.com"));
    }

    @Test
    @DisplayName("#1 DENY → 不 consume、不执行、不落账；reason 原样")
    void denyStopsEverything() {
        when(authz.check(any())).thenReturn(response("DENY", "NO_GRANT_IN_DIMENSION: x"));

        GuardedToolInvoker.Result r = invoker.invoke(cmd());

        assertEquals(GuardedToolInvoker.Outcome.DENIED, r.outcome());
        assertEquals(200, r.httpStatus());
        assertEquals("NO_GRANT_IN_DIMENSION: x", r.reason());
        assertEquals(0, handler.calls.get());
        verify(quota, never()).consume(any(), any(), any(), any(), any(), any(), anyLong());
        verify(store, never()).reserve(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("#2 REQUIRE_APPROVAL → 不 consume、不执行、不落账；回 ticket")
    void approvalRequiredStopsEverything() {
        CheckDtos.Response approval = new CheckDtos.Response("REQUIRE_APPROVAL", List.of(),
                "APPROVAL_REQUIRED: HIGH / TKT-1", null, false, null, null, false, true, null,
                null, null, null, null, null, null, null, null, "TKT-1", NOW, null);
        when(authz.check(any())).thenReturn(approval);

        GuardedToolInvoker.Result r = invoker.invoke(cmd());

        assertEquals(GuardedToolInvoker.Outcome.APPROVAL_REQUIRED, r.outcome());
        assertEquals(200, r.httpStatus());
        assertEquals(0, handler.calls.get());
        verify(quota, never()).consume(any(), any(), any(), any(), any(), any(), anyLong());
    }

    @Test
    @DisplayName("#3 ALLOW 但 consume 超限 → 不执行、不落账；409 + QUOTA_EXCEEDED")
    void quotaRejectedStopsExecution() {
        when(authz.check(any())).thenReturn(response("ALLOW", "Role:R"));
        when(quota.consume(any(), any(), any(), any(), any(), any(), anyLong()))
                .thenReturn(new QuotaConsumeService.Result(
                        QuotaConsumeService.Outcome.EXCEEDED, 5, 0, "QUOTA_EXCEEDED: x 5/5"));

        GuardedToolInvoker.Result r = invoker.invoke(cmd());

        assertEquals(GuardedToolInvoker.Outcome.QUOTA_REJECTED, r.outcome());
        assertEquals(409, r.httpStatus());
        assertEquals(0, handler.calls.get());
        verify(store, never()).reserve(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("#4 ALLOW + consume 成功 + 执行成功 → 落账 SUCCEEDED，回 used/remaining")
    void happyPathWritesLedger() {
        when(authz.check(any())).thenReturn(response("ALLOW", "Role:R"));
        when(quota.consume(any(), any(), any(), any(), any(), any(), anyLong()))
                .thenReturn(new QuotaConsumeService.Result(
                        QuotaConsumeService.Outcome.CONSUMED, 1, 4, null));
        when(store.reserve(any(), any(), any(), any(), any(), any(), anyLong()))
                .thenReturn(new ToolExecutionStore.Reservation(true, null));

        GuardedToolInvoker.Result r = invoker.invoke(cmd());

        assertEquals(GuardedToolInvoker.Outcome.EXECUTED, r.outcome());
        assertEquals(1, handler.calls.get());
        assertEquals(1L, r.usedAfter());
        assertEquals(4L, r.remainingAfter());
        verify(store).markSucceeded(eq(TENANT), eq(REQ), any());
    }

    @Test
    @DisplayName("#5 同 request_id 已 SUCCEEDED → 200 replayed=true，**不执行**")
    void replayedDoesNotExecute() {
        when(store.find(TENANT, REQ)).thenReturn(row(ToolExecutionRow.SUCCEEDED));

        GuardedToolInvoker.Result r = invoker.invoke(cmd());

        assertEquals(GuardedToolInvoker.Outcome.REPLAYED, r.outcome());
        assertTrue(r.replayed());
        assertEquals(200, r.httpStatus());
        assertEquals(0, handler.calls.get());
        verify(authz, never()).check(any());
    }

    @Test
    @DisplayName("#5b 重放回包 used/remaining 取**首次流水**（契约 §5.4.6：两次回包逐字段相同）")
    void replayCarriesFirstRemainingAfter() {
        // 台账只记了 used_after=1；remaining 只能从首次 quota_consume 流水取（=4），
        // 不能用"当前桶 remaining"现算——并发下它已经变了。
        when(store.find(TENANT, REQ)).thenReturn(row(ToolExecutionRow.SUCCEEDED));
        when(quota.findConsumed(TENANT, REQ)).thenReturn(new QuotaConsumeService.Result(
                QuotaConsumeService.Outcome.CONSUMED, 1, 4, null));

        GuardedToolInvoker.Result r = invoker.invoke(cmd());

        assertEquals(GuardedToolInvoker.Outcome.REPLAYED, r.outcome());
        assertEquals(1L, r.usedAfter(), "used_after 必须取首次值");
        assertEquals(4L, r.remainingAfter(), "remaining_after 必须取首次流水，不能是 0/-1/当前值");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) r.payload();
        assertEquals(4L, payload.get("remaining_after"));
        assertEquals(1L, payload.get("used_after"));
        assertEquals(0, handler.calls.get());
        // 重放绝不重新扣减、不重新执行
        verify(quota, never()).consume(any(), any(), any(), any(), any(), any(), anyLong());
    }

    @Test
    @DisplayName("#6 同 request_id 已 FAILED → 409 ALREADY_FAILED，不执行")
    void failedRowDoesNotExecute() {
        when(store.find(TENANT, REQ)).thenReturn(row(ToolExecutionRow.FAILED));

        GuardedToolInvoker.Result r = invoker.invoke(cmd());

        assertEquals(GuardedToolInvoker.Outcome.ALREADY_FAILED, r.outcome());
        assertEquals(409, r.httpStatus());
        assertTrue(r.reason().startsWith("TOOL_EXECUTION_ALREADY_FAILED: "), r.reason());
        assertEquals(0, handler.calls.get());
    }

    @Test
    @DisplayName("#7 工具未登记 / 无 handler → 404，且**不调 /check**（先查目录再判定）")
    void unknownToolIsRejectedBeforeCheck() {
        GuardedToolInvoker.Result r = invoker.invoke(new GuardedToolInvoker.Command(
                TENANT, "nope.tool", REQ, "P-ASOF2", null, "tool:call", Map.of()));

        assertEquals(GuardedToolInvoker.Outcome.NOT_REGISTERED, r.outcome());
        assertEquals(404, r.httpStatus());
        assertTrue(r.reason().startsWith("TOOL_NOT_REGISTERED: "), r.reason());
        verify(authz, never()).check(any());
    }

    @Test
    @DisplayName("#8 未知 decision（PENDING）→ 按 DENY，不执行")
    void unknownDecisionTreatedAsDeny() {
        when(authz.check(any())).thenReturn(response("PENDING", "weird"));

        GuardedToolInvoker.Result r = invoker.invoke(cmd());

        assertEquals(GuardedToolInvoker.Outcome.DENIED, r.outcome());
        assertTrue(r.reason().startsWith("UNKNOWN_DECISION: "), r.reason());
        assertEquals(0, handler.calls.get());
        assertFalse(r.replayed());
    }

    private static CheckDtos.Response response(String decision, String reason) {
        // 7 参兼容构造器：避免与 21 参主构造器的位置参数对齐出错
        return new CheckDtos.Response(decision, List.of(), reason, null, false, null, null);
    }

    private static ToolExecutionRow row(String status) {
        ToolExecutionRow row = new ToolExecutionRow();
        row.setTenantId(TENANT);
        row.setRequestId(REQ);
        row.setToolName(TOOL);
        row.setStatus(status);
        row.setQuotaUsedAfter(1L);
        row.setCreatedAt(NOW);
        return row;
    }
}
