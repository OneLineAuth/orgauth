package com.orgauth.authz.spi;

import com.orgauth.authz.app.CheckDtos;
import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验收 5 的行为侧：<b>SPI 调用点必须在隔离闸门之后</b>（I5 / G7）。
 *
 * <p>ArchUnit 只能断言"入口唯一、令牌不可伪造"（见 {@code SpiArchitectureTest}），
 * 断言不了方法体里的调用顺序。因此这里用<b>调用计数</b>补上行为证据：
 * 隔离闸门拒绝时，扩展实现一次都不能被调用——包括"调用了但结果被忽略"这种半绕过。</p>
 */
class AuthorizationSpiIsolationOrderTest {

    @AfterEach
    void tearDown() {
        com.orgauth.common.tenant.TenantContext.clear();
    }

    @Test
    @DisplayName("同单元放行 → SPI 被调用 1 次（调用点在闸门之后）")
    void spiIsInvokedAfterGateAdmits() {
        CountingScope scope = new CountingScope();
        SpiAppFixture fixture = new SpiAppFixture(new SpiContributionGateway(
                new SpiRegistry(List.of(scope), List.of(), List.of(), List.of()),
                new SpiInvocationExecutor(50)));
        fixture.stubAllowWithAllGrant();

        CheckDtos.Response response = fixture.check();

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("SPI_SCOPE_EMPTY:"), response.reason());
        assertEquals(1, scope.calls.get(), "闸门放行后应恰好调用一次");
    }

    @Test
    @DisplayName("跨单元无穿透 → 就地 DENY，SPI 实现一次都不被调用")
    void spiIsNeverInvokedWhenGateDenies() {
        CountingScope scope = new CountingScope();
        SpiAppFixture fixture = new SpiAppFixture(new SpiContributionGateway(
                new SpiRegistry(List.of(scope), List.of(), List.of(), List.of()),
                new SpiInvocationExecutor(50)));
        fixture.stubCrossUnitWithoutPenetration();

        CheckDtos.Response response = fixture.check();

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("ISOLATION_CROSS_UNIT:"), response.reason());
        assertEquals(0, scope.calls.get(), "隔离闸门拒绝时不得调用任何 SPI（I5）");
        assertEquals(null, fixture.captureSpiUsed(), "未调用 SPI 就没有 spi_used");
    }

    @Test
    @DisplayName("未放行的闸门令牌调用 SPI → IllegalStateException（运行时断言）")
    void deniedGateRejectsDirectSpiCall() {
        CountingScope scope = new CountingScope();
        SpiContributor contributor = new SpiContributionGateway(
                new SpiRegistry(List.of(scope), List.of(), List.of(), List.of()),
                new SpiInvocationExecutor(50));
        PostIsolationGate denied = IsolationGate.evaluate(null, null, null);

        assertFalse(denied.admitted());
        assertThrows(IllegalStateException.class,
                () -> denied.spi(contributor, SpiTestSupport.checkContext()),
                "绕过隔离闸门调 SPI 必须是运行时错误，不能静默放行");
        assertEquals(0, scope.calls.get());
    }

    @Test
    @DisplayName("闸门判定：同单元放行 / 跨单元有穿透放行 / 跨单元无穿透拒绝")
    void gateEvaluationMatchesAdr015() {
        assertTrue(IsolationGate.evaluate("IU-A", "IU-A", null).admitted());
        assertTrue(IsolationGate.evaluate("IU-A", "IU-B", "IPG-1").admitted());
        assertFalse(IsolationGate.evaluate("IU-A", "IU-B", null).admitted());
        assertFalse(IsolationGate.evaluate("IU-A", null, "IPG-1").admitted(),
                "单元无法解析时穿透也不能放行");
        assertFalse(IsolationGate.evaluate(null, null, null).admitted());
    }

    private static final class CountingScope implements ScopeResolver {
        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public ScopeResult resolve(ScopeRequest request) {
            calls.incrementAndGet();
            return ScopeResult.empty("DEMO_EMPTY");
        }

        @Override
        public String implementationId() {
            return "counting-scope";
        }
    }
}
