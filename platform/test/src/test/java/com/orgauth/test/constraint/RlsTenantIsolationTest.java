package com.orgauth.test.constraint;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证规则：<b>RLS 多租户隔离 + FORCE ROW LEVEL SECURITY</b>
 * （UAT-7 / 架构文档 §5.4 / DDL 冻结包 §9.1 §9.2 / 生产脚本 V7__rls.sql）。
 *
 * <p>UAT-7 原文："直接使用 SQL 客户端连入数据库，查询其他租户（tenant_id != T001）的数据，
 * 必须返回空记录。" 本测试用两类断言钉死它：</p>
 * <ul>
 *   <li>{@code orgauth_app}（非表 owner）：设了 {@code app.current_tenant} 只能看到本租户，
 *       切换上下文后立刻看不到另一租户；</li>
 *   <li>未设 {@code app.current_tenant}：{@code current_setting(..., true)} 返回 NULL，
 *       策略判定 UNKNOWN → 零行（Fail-closed）；</li>
 *   <li>结构性：{@code relrowsecurity AND relforcerowsecurity} 必须为真，策略必须存在。</li>
 * </ul>
 *
 * <p><b>局限（见 TEST-STRATEGY §8）</b>：本夹具用容器超级用户执行 V1-V8，表 owner 即超级用户，
 * 而超级用户恒 BYPASSRLS；因此"表 owner 也受 FORCE 限制"只能做结构性断言，无法行为化验证。
 * 生产上 owner 是 {@code orgauth_migrator}（非超级用户），FORCE 才真正生效。</p>
 */
class RlsTenantIsolationTest extends AbstractConstraintTest {

    @Test
    @DisplayName("UAT-7：应用角色设置 app.current_tenant=T001 后，查不到其它租户的行")
    void applicationRoleSeesOnlyCurrentTenant() throws Exception {
        String orgOfT001;
        String orgOfT002;
        try (Connection superConnection = newSuperConnection()) {
            seedTenantFixed(superConnection, TENANT_T001);
            seedTenantFixed(superConnection, TENANT_T002);
            orgOfT001 = seedOrg(superConnection, TENANT_T001);
            orgOfT002 = seedOrg(superConnection, TENANT_T002);
        }

        try (Connection app = newAppConnection()) {
            assertThat(countUnderTenant(app, TENANT_T001, """
                    SELECT count(*) FROM orgauth_org.org_unit WHERE org_unit_id = ?
                    """, orgOfT001))
                    .as("本租户的行必须可见")
                    .isEqualTo(1L);

            assertThat(countUnderTenant(app, TENANT_T001, """
                    SELECT count(*) FROM orgauth_org.org_unit WHERE org_unit_id = ?
                    """, orgOfT002))
                    .as("UAT-7：跨租户行必须不可见——不是应用过滤掉，是数据库层根本返回不了")
                    .isZero();

            assertThat(countUnderTenant(app, TENANT_T001, """
                    SELECT count(*) FROM orgauth_org.org_unit WHERE tenant_id = ?
                    """, TENANT_T002))
                    .as("即使 WHERE 条件明确指向别的租户，也必须返回空")
                    .isZero();
        }
    }

    @Test
    @DisplayName("UAT-7 加强：FORCE RLS 结构性断言 + 策略真实存在")
    void forceRlsIsEnabledOnTemporalTables() throws Exception {
        String orgOfT001;
        String orgOfT002;
        try (Connection superConnection = newSuperConnection()) {
            seedTenantFixed(superConnection, TENANT_T001);
            seedTenantFixed(superConnection, TENANT_T002);
            orgOfT001 = seedOrg(superConnection, TENANT_T001);
            orgOfT002 = seedOrg(superConnection, TENANT_T002);
        }

        try (Connection app = newAppConnection()) {
            // FORCE 是结构性属性：只 ENABLE 时表 owner 会绕过策略，UAT-7 就成摆设
            assertThat(booleanValue(app, """
                    SELECT relrowsecurity AND relforcerowsecurity
                      FROM pg_class
                     WHERE oid = 'orgauth_org.org_unit'::regclass
                    """))
                    .isTrue();

            assertThat(count(app, """
                    SELECT count(*) FROM pg_policies
                     WHERE schemaname = 'orgauth_org' AND tablename = 'org_unit'
                    """))
                    .as("策略必须真实存在（V7 的 p_org_unit_tenant）")
                    .isEqualTo(1L);

            assertThat(countUnderTenant(app, TENANT_T001, """
                    SELECT count(*) FROM orgauth_org.org_unit WHERE org_unit_id = ?
                    """, orgOfT001))
                    .isEqualTo(1L);

            assertThat(countUnderTenant(app, TENANT_T001, """
                    SELECT count(*) FROM orgauth_org.org_unit WHERE org_unit_id = ?
                    """, orgOfT002))
                    .as("同一角色切换租户上下文后，必须立刻看不到另一租户的行")
                    .isZero();
        }
    }

    @Test
    @DisplayName("RLS 缺省语义：未设置 app.current_tenant → 0 行（Fail-closed），不是全表可见")
    void missingTenantContextYieldsNoRows() throws Exception {
        String orgOfT001;
        try (Connection superConnection = newSuperConnection()) {
            seedTenantFixed(superConnection, TENANT_T001);
            orgOfT001 = seedOrg(superConnection, TENANT_T001);
        }

        try (Connection app = newAppConnection()) {
            assertThat(string(app, "SELECT current_setting('app.current_tenant', true)"))
                    .as("未设置时 current_setting(..., true) 必须返回 NULL，而不是空串/异常")
                    .isNull();

            assertThat(count(app, "SELECT count(*) FROM orgauth_org.org_unit WHERE org_unit_id = ?", orgOfT001))
                    .as("没有租户上下文时必须一行都看不到：宁可全拒，不可全开")
                    .isZero();
        }
    }

    private void seedTenantFixed(Connection connection, String tenantId) throws SQLException {
        update(connection, """
                INSERT INTO orgauth_core.tenant (tenant_id, tenant_name, policy_version, license_status, is_active)
                VALUES (?, ?, 1, 'ACTIVE', TRUE)
                ON CONFLICT (tenant_id) DO NOTHING
                """, tenantId, "RLS 测试租户-" + tenantId);
        // ADR-015 / V26：固定租户同样要有 ROOT，否则 org_unit 插入被 fail-closed 拒绝。
        ensureTenantRoot(connection, tenantId);
    }

    private String seedOrg(Connection connection, String tenantId) throws SQLException {
        String orgUnitId = "OU-" + uid();
        seedOrgUnit(connection, tenantId, orgUnitId, "EMPLOYMENT", null,
                ts("2024-01-01T00:00:00Z"), "infinity");
        return orgUnitId;
    }

    /** 事务级 set_config（等价 SET LOCAL）；会话级 SET 会在连接池复用后串租户，§9.2 明令禁止。 */
    private long countUnderTenant(Connection connection, String tenantContext, String sql, Object... args)
            throws SQLException {
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            try (PreparedStatement statement =
                         connection.prepareStatement("SELECT set_config('app.current_tenant', ?, true)")) {
                statement.setString(1, tenantContext);
                statement.execute();
            }
            long value = count(connection, sql, args);
            connection.commit();
            return value;
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }
}
