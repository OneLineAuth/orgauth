package com.orgauth.authz.spi;

import com.orgauth.authz.app.CheckDtos;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验收 6：<b>默认实现下判定结果与 v1.2 完全一致</b>（回归）。
 *
 * <p>v1.3 引入扩展框架最大的风险不是"扩展写错"，而是"没扩展时行为悄悄变了"。
 * 这里用 v1.2 的基线语义逐项断言：
 * <ul>
 *   <li>ALL 授权 + 单隔离单元 → ALLOW，row_filters=[{@code "*"/ALL/null}]，reason={@code Role:R-ALL}；</li>
 *   <li>无授权 → DENY，reason 前缀 {@code NO_GRANT_IN_DIMENSION}；</li>
 *   <li>两种情况都<b>不写</b> {@code spi_used}（没有扩展参与）。</li>
 * </ul>
 *
 * <p>另外对照两个入口：v1.2 兼容构造器（disabled contributor）与
 * "只装了默认实现"的网关（registry.defaults）必须产出完全相同的响应。</p>
 */
class AuthorizationSpiDefaultRegressionTest {

    @AfterEach
    void tearDown() {
        com.orgauth.common.tenant.TenantContext.clear();
    }

    @Test
    @DisplayName("ALL 授权 + 单单元：ALLOW 与 v1.2 基线一致，无 spi_used")
    void allowPathIsIdenticalToV12() {
        SpiAppFixture fixture = defaultsOnlyFixture();
        fixture.stubAllowWithAllGrant();

        CheckDtos.Response response = fixture.check();

        assertEquals("ALLOW", response.decision());
        assertEquals(1, response.rowFilters().size());
        assertEquals("*", response.rowFilters().get(0).field());
        assertEquals("ALL", response.rowFilters().get(0).op());
        assertNull(response.rowFilters().get(0).value());
        assertEquals("Role:R-ALL", response.reason());
        assertNull(fixture.captureSpiUsed(), "默认实现 = 无扩展，不得产生 spi_used");
    }

    @Test
    @DisplayName("无授权：DENY NO_GRANT_IN_DIMENSION（v1.2 语义保持不变）")
    void denyPathIsIdenticalToV12() {
        SpiAppFixture fixture = defaultsOnlyFixture();
        fixture.stubNoGrant();

        CheckDtos.Response response = fixture.check();

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("NO_GRANT_IN_DIMENSION:"), response.reason());
        assertNull(fixture.captureSpiUsed());
    }

    @Test
    @DisplayName("v1.2 构造器 与「仅默认实现」网关：响应逐字段等价")
    void disabledContributorAndDefaultRegistryProduceSameResponse() {
        SpiAppFixture legacy = new SpiAppFixture(SpiContributor.disabled());
        legacy.stubAllowWithAllGrant();
        CheckDtos.Response legacyResponse = legacy.check();

        SpiAppFixture defaults = defaultsOnlyFixture();
        defaults.stubAllowWithAllGrant();
        CheckDtos.Response defaultsResponse = defaults.check();

        assertEquals(legacyResponse.decision(), defaultsResponse.decision());
        assertEquals(legacyResponse.reason(), defaultsResponse.reason());
        assertEquals(legacyResponse.rowFilters(), defaultsResponse.rowFilters());
        assertEquals(legacyResponse.scopePolicyHash(), defaultsResponse.scopePolicyHash());
        assertEquals(legacyResponse.policyVersion(), defaultsResponse.policyVersion());
        assertNull(legacy.captureSpiUsed());
        assertNull(defaults.captureSpiUsed());
    }

    private static SpiAppFixture defaultsOnlyFixture() {
        return new SpiAppFixture(new SpiContributionGateway(SpiRegistry.defaults(),
                new SpiInvocationExecutor(50)));
    }
}
