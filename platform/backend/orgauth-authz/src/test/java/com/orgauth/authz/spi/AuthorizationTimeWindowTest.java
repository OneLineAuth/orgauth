package com.orgauth.authz.spi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.app.CheckDtos;
import com.orgauth.authz.infra.AuthzGrantRow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * S2 时间窗授权：判定集成、spi_used 留痕、不按天展开、无时间窗回归。
 *
 * <p>主流程测试都装配真实的 {@link TimeWindowConditionEvaluator}，走
 * {@link PostIsolationGate} → {@link SpiContributionGateway} → 求值器 → 过滤授权行，
 * 而不是直接调求值器；这样"规则算对了但没接进判定"会被测试抓住。</p>
 */
class AuthorizationTimeWindowTest {

    /** 上海时区工作日 08:00-20:00。 */
    private static final String DAYTIME = """
            {"tz":"Asia/Shanghai","windows":[
              {"days":["MON","TUE","WED","THU","FRI"],"from":"08:00","to":"20:00"}
            ]}
            """;

    /** 上海时区每天 22:00-06:00（跨零点）。 */
    private static final String NIGHT = """
            {"tz":"Asia/Shanghai","windows":[{"from":"22:00","to":"06:00"}]}
            """;

    /** 2026-11-16 周一 10:00 上海。 */
    private static final Instant MON_1000 = Instant.parse("2026-11-16T02:00:00Z");

    /** 2026-11-16 周一 21:00 上海。 */
    private static final Instant MON_2100 = Instant.parse("2026-11-16T13:00:00Z");

    @AfterEach
    void tearDown() {
        com.orgauth.common.tenant.TenantContext.clear();
        com.orgauth.authz.app.CallerContext.clear();
    }

    @Test
    @DisplayName("同一人 + 两个时间窗：10:00 日班 ALLOW，21:00 两窗都不命中 DENY，23:00 夜班 ALLOW")
    void sameSubjectDifferentAsOfGetsDifferentDecision() {
        SpiAppFixture fixture = new SpiAppFixture(gateway());
        fixture.stubGrants(
                SpiAppFixture.allGrant(DAYTIME),
                SpiAppFixture.allGrant(NIGHT));

        assertEquals("ALLOW", fixture.checkAt(MON_1000).decision(), "10:00 命中日班窗口");
        assertEquals("DENY", fixture.checkAt(MON_2100).decision(), "21:00 两个窗口都不命中");
        assertEquals("ALLOW", fixture.checkAt(Instant.parse("2026-11-16T15:00:00Z")).decision(),
                "23:00 命中夜班窗口");
    }

    @Test
    @DisplayName("未命中只剔除这一条：带窗授权失效后，另一条无窗授权仍可 ALLOW")
    void missedWindowOnlyRemovesThatGrant() {
        SpiAppFixture fixture = new SpiAppFixture(gateway());
        fixture.stubGrants(
                SpiAppFixture.allGrant(DAYTIME),
                SpiAppFixture.allGrant(null));

        CheckDtos.Response night = fixture.checkAt(MON_2100);

        assertEquals("ALLOW", night.decision(), "一条授权不生效不等于整单 DENY");
        assertEquals("Role:R-ALL", night.reason());
    }

    @Test
    @DisplayName("无时间窗的授权关系行为不变：ALLOW，且不产生时间窗 spi_used")
    void grantWithoutTimeWindowKeepsLegacyBehaviour() {
        SpiAppFixture fixture = new SpiAppFixture(gateway());
        fixture.stubAllowWithAllGrant(null);

        CheckDtos.Response response = fixture.checkAt(MON_2100);

        assertEquals("ALLOW", response.decision());
        assertEquals("Role:R-ALL", response.reason());
        assertNull(fixture.captureSpiUsed(), "没有时间窗规则参与，就不该写 spi_used");
    }

    @Test
    @DisplayName("求值耗时与结果写入 spi_used：命中 WINDOW_MATCH，未命中 WINDOW_MISS")
    void timeWindowEvaluationIsAuditedWithDurationAndResult() throws Exception {
        SpiAppFixture allowFixture = new SpiAppFixture(gateway());
        allowFixture.stubAllowWithAllGrant(DAYTIME);
        allowFixture.checkAt(MON_1000);

        JsonNode allowAudit = new ObjectMapper().readTree(allowFixture.captureSpiUsed()).get(0);
        assertEquals("ConditionEvaluator", allowAudit.get("spi").asText());
        assertEquals(TimeWindowConditionEvaluator.class.getName(),
                allowAudit.get("impl").asText());
        assertTrue(allowAudit.get("ms").asLong() >= 0);
        assertFalse(allowAudit.get("degraded").asBoolean());
        assertEquals("WINDOW_MATCH", allowAudit.get("reason").asText());

        SpiAppFixture denyFixture = new SpiAppFixture(gateway());
        denyFixture.stubAllowWithAllGrant(DAYTIME);
        denyFixture.checkAt(MON_2100);

        JsonNode denyAudit = new ObjectMapper().readTree(denyFixture.captureSpiUsed()).get(0);
        assertEquals("WINDOW_MISS", denyAudit.get("reason").asText());
    }

    @Test
    @DisplayName("跨零点窗口在判定主流程中生效：23:59/00:01 ALLOW，21:00 DENY")
    void crossMidnightWindowWorksThroughTheDecisionFlow() {
        SpiAppFixture fixture = new SpiAppFixture(gateway());
        fixture.stubAllowWithAllGrant(NIGHT);

        assertEquals("ALLOW", fixture.checkAt(Instant.parse("2026-11-16T15:59:00Z")).decision(),
                "周一 23:59");
        assertEquals("ALLOW", fixture.checkAt(Instant.parse("2026-11-16T16:01:00Z")).decision(),
                "周二 00:01");
        assertEquals("DENY", fixture.checkAt(MON_2100).decision(), "周一 21:00");
    }

    @Test
    @DisplayName("非法时间窗 = false（收紧）：合法 JSON 但非法时区 → DENY")
    void malformedTimeWindowIsFalseAtDecisionLevel() {
        String invalid = """
                {"tz":"Mars/Base","windows":[{"from":"08:00","to":"20:00"}]}
                """;
        SpiAppFixture fixture = new SpiAppFixture(gateway());
        fixture.stubAllowWithAllGrant(invalid);

        CheckDtos.Response response = fixture.checkAt(MON_1000);

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("NO_GRANT_IN_DIMENSION"), response.reason());
    }

    @Test
    @DisplayName("表行数不随时间增长：两次不同 as_of 读同一行，不按天展开授权记录")
    void authzRowCountDoesNotGrowWithTime() {
        SpiAppFixture fixture = new SpiAppFixture(gateway());
        fixture.stubAllowWithAllGrant(DAYTIME);

        fixture.checkAt(MON_1000);
        fixture.checkAt(MON_2100);

        // 判定是纯读：两次判定都只查一次授权事实，两次拿到的都是同一条 role_assignment。
        verify(fixture.mapper, times(2)).selectGrantsByAssignment(
                any(), any(), any(), any(), any(), any());
        assertEquals(1, fixture.mapper.selectGrantsByAssignment(
                SpiAppFixture.TENANT, SpiAppFixture.PARTY, SpiAppFixture.ASSIGNMENT,
                SpiAppFixture.ACTION, MON_1000, MON_1000).size(),
                "两次不同 as_of 读到同一行；时间窗不生成新行");
    }

    @Test
    @DisplayName("迁移与目录防展开：V32 只加一个 JSONB 列，没有按天/班次建表或 INSERT")
    void migrationStoresRuleNotExpandedRows() throws IOException {
        String sql = Files.readString(findMigration(), StandardCharsets.UTF_8);
        assertTrue(sql.contains("ADD COLUMN IF NOT EXISTS time_window JSONB"),
                "V32 必须只加 time_window JSONB 列");
        assertTrue(sql.contains("ck_ra_time_window_shape"));
        assertFalse(sql.toLowerCase().contains("generate_series"),
                "按天展开会用 generate_series，V32 中不得出现");
        assertFalse(sql.toLowerCase().contains("insert into orgauth_authz.role_assignment"),
                "V32 不得预生成授权行");
        assertFalse(sql.toUpperCase().contains("CREATE TABLE"),
                "V32 不得新建按天/班次展开的表");
    }

    // ------------------------------------------------------------------

    private static SpiContributor gateway() {
        return new SpiContributionGateway(
                new SpiRegistry(List.of(), List.of(), List.of(),
                        List.of(new TimeWindowConditionEvaluator())),
                new SpiInvocationExecutor(50));
    }

    private static Path findMigration() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 8 && dir != null; i++) {
            Path direct = dir.resolve("sql/V32__role_assignment_time_window.sql");
            if (Files.isRegularFile(direct)) {
                return direct;
            }
            Path nested = dir.resolve("platform/sql/V32__role_assignment_time_window.sql");
            if (Files.isRegularFile(nested)) {
                return nested;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到 V32 迁移脚本（user.dir="
                + System.getProperty("user.dir") + "）");
    }
}
