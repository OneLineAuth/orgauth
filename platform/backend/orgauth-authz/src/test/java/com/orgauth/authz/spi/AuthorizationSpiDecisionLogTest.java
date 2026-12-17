package com.orgauth.authz.spi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.app.CheckDtos;
import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 验收 4：决策日志写入 {@code spi_used}（V31），内容 = 实现类 / 耗时 / 是否降级 / 降级原因。
 *
 * <p>断言到 {@code logMapper.insert(...)} 的<b>第 22 个实参</b>，而不是只看接口返回：
 * 少写一列不会让任何接口报错，只会在事后复盘时发现"这次判定到底谁参与了"永远查不到。</p>
 */
class AuthorizationSpiDecisionLogTest {

    @AfterEach
    void tearDown() {
        com.orgauth.common.tenant.TenantContext.clear();
        com.orgauth.authz.app.CallerContext.clear();
    }

    @Test
    @DisplayName("范围为空 → DENY SPI_SCOPE_EMPTY，spi_used 记实现类与耗时")
    void logsSpiParticipationWhenScopeIsEmpty() throws Exception {
        ScopeResolver demo = new DemoEmptyScope();
        SpiAppFixture fixture = new SpiAppFixture(gateway(50, List.of(demo)));
        fixture.stubAllowWithAllGrant();

        CheckDtos.Response response = fixture.check();

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("SPI_SCOPE_EMPTY:"), response.reason());
        // 收紧发生在查授权之前：扩展已经宣布空集，没有必要再读授权表
        verify(fixture.mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
        String spiUsed = fixture.captureSpiUsed();
        assertNotNull(spiUsed, "参与判定就必须留下 spi_used");
        JsonNode audit = new ObjectMapper().readTree(spiUsed).get(0);
        assertEquals("ScopeResolver", audit.get("spi").asText());
        assertEquals("demo-empty-scope", audit.get("impl").asText());
        assertTrue(audit.get("ms").asLong() >= 0);
        assertTrue(!audit.get("degraded").asBoolean());
        assertTrue(audit.has("reason"));
    }

    @Test
    @DisplayName("SPI 超时 → DENY SPI_SCOPE_DEGRADED，spi_used 的 degraded=true 且带 TIMEOUT 原因")
    void logsDegradationOnTimeout() throws Exception {
        ScopeResolver slow = new SlowScope();
        SpiAppFixture fixture = new SpiAppFixture(gateway(20, List.of(slow)));
        fixture.stubAllowWithAllGrant();

        CheckDtos.Response response = fixture.check();

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("SPI_SCOPE_DEGRADED:"), response.reason());
        JsonNode audit = new ObjectMapper().readTree(fixture.captureSpiUsed()).get(0);
        assertTrue(audit.get("degraded").asBoolean(), "降级必须可审计");
        assertTrue(audit.get("reason").asText().startsWith("TIMEOUT"), audit.toString());
        assertTrue(audit.get("ms").asLong() >= 20, "耗时必须反映预算：" + audit.get("ms").asLong());
    }

    @Test
    @DisplayName("没有外部实现 → 不调用、spi_used 为 NULL（默认部署与 v1.2 一致）")
    void noExternalImplementationWritesNullSpiUsed() {
        SpiAppFixture fixture = new SpiAppFixture(gateway(50, List.of()));
        fixture.stubAllowWithAllGrant();

        CheckDtos.Response response = fixture.check();

        assertEquals("ALLOW", response.decision());
        assertNull(fixture.captureSpiUsed(), "没有参与判定就不该有 spi_used 行");
    }

    @Test
    @DisplayName("扩展降级不得影响判定可用性：请求返回 200 DENY，而不是抛异常")
    void degradationNeverBreaksTheRequest() {
        ScopeResolver boom = request -> {
            throw new IllegalStateException("ext down");
        };
        SpiAppFixture fixture = new SpiAppFixture(gateway(50, List.of(boom)));
        fixture.stubAllowWithAllGrant();

        CheckDtos.Response response = fixture.check();

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().contains("ext down"), response.reason());
        assertNotNull(fixture.captureSpiUsed());
    }

    // ------------------------------------------------------------------

    private static SpiContributor gateway(long timeoutMs, List<ScopeResolver> scopes) {
        return new SpiContributionGateway(
                new SpiRegistry(scopes, List.of(), List.of(), List.of()),
                new SpiInvocationExecutor(timeoutMs));
    }

    private static final class DemoEmptyScope implements ScopeResolver {
        @Override
        public ScopeResult resolve(ScopeRequest request) {
            return ScopeResult.empty("DEMO_EMPTY");
        }

        @Override
        public String implementationId() {
            return "demo-empty-scope";
        }
    }

    private static final class SlowScope implements ScopeResolver {
        @Override
        public ScopeResult resolve(ScopeRequest request) {
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ScopeResult.setAll("TOO_LATE");
        }

        @Override
        public String implementationId() {
            return "demo-slow-scope";
        }
    }
}
