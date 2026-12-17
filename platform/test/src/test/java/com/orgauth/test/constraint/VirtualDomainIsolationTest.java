package com.orgauth.test.constraint;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证规则：<b>虚拟域隔离</b>（UAT-2 / 架构文档 §9.2 第 2 条 / DDL 冻结包 §3.1）。
 *
 * <p><b>Gate 1 Q4 裁决</b>：本规则已下沉为数据库触发器（G-1），并随
 * {@code V9__guards.sql} 进入正式迁移（2026-11-06 落地）。规则为一条判断：
 * {@code org_membership.org_unit_id} 指向的节点，{@code org_nature} 不得为 {@code 'EMPLOYMENT'}。</p>
 *
 * <p><b>2026-11-06 起本类常开</b>：V9 已成为 DDL 的正式一部分，不再依赖
 * {@code -Dorgauth.db.guards=true} 装载测试夹具脚本。
 * 原先的 {@code @EnabledIfSystemProperty} 已移除——守卫存在于生产 schema 里，
 * 测试就应该无条件校验它，否则又是一条"只在特定开关下才成立"的假验收。</p>
 */
class VirtualDomainIsolationTest extends AbstractConstraintTest {

    private static final String INSERT_MEMBERSHIP = """
            INSERT INTO orgauth_assign.org_membership
              (membership_id, tenant_id, party_id, org_unit_id, member_role, record_status, version_no,
               valid_from, valid_to, transaction_from, transaction_to)
            VALUES (?, ?, ?, ?, 'MEMBER', 'ACTIVE', 1,
                    CAST(? AS timestamptz), CAST(? AS timestamptz),
                    CAST(? AS timestamptz), 'infinity'::timestamptz)
            """;

    private void insertMembership(Connection connection, String tenantId, String partyId, String orgUnitId)
            throws SQLException {
        update(connection, INSERT_MEMBERSHIP, "M-" + uid(), tenantId, partyId, orgUnitId,
                ts("2024-01-01T00:00:00Z"), ts("2099-01-01T00:00:00Z"),
                ts("2024-01-05T00:00:00Z"));
    }

    @Test
    @DisplayName("UAT-2：org_membership 指向 EMPLOYMENT 节点（带发薪主体）→ 数据库拒绝")
    void membershipOnEmploymentNodeWithLegalEntityIsRejected() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String party = seedParty(connection, tenant);
            String legalEntity = seedLegalEntity(connection, tenant);
            String employmentOrg = "OU-" + uid();
            seedOrgUnit(connection, tenant, employmentOrg, "EMPLOYMENT", legalEntity,
                    ts("2024-01-01T00:00:00Z"), "infinity");

            SQLException rejected = catchSqlException(() ->
                    insertMembership(connection, tenant, party, employmentOrg));

            assertThat(rejected.getSQLState())
                    .as("虚拟域隔离违反应落成 CHECK 类错误（23514）")
                    .isEqualTo("23514");
            assertThat(rejected.getMessage()).contains("虚拟域隔离");

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_assign.org_membership WHERE tenant_id = ?
                    """, tenant))
                    .as("被拒绝的成员关系不得落库")
                    .isZero();
        }
    }

    @Test
    @DisplayName("UAT-2 补充：EMPLOYMENT 节点即使没有发薪主体也拒绝（Q4 后只看 org_nature）")
    void membershipOnEmploymentNodeWithoutLegalEntityIsAlsoRejected() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String party = seedParty(connection, tenant);
            String employmentOrg = "OU-" + uid();
            seedOrgUnit(connection, tenant, employmentOrg, "EMPLOYMENT", null,
                    ts("2024-01-01T00:00:00Z"), "infinity");

            SQLException rejected = catchSqlException(() ->
                    insertMembership(connection, tenant, party, employmentOrg));

            assertThat(rejected.getSQLState()).isEqualTo("23514");
            assertThat(rejected.getMessage()).contains("EMPLOYMENT");
        }
    }

    @Test
    @DisplayName("UAT-2 反向：VIRTUAL 且无 legal_entity 的节点可以挂 org_membership")
    void membershipOnVirtualNodeWithoutLegalEntityIsAllowed() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String party = seedParty(connection, tenant);
            String virtualOrg = "OU-" + uid();
            seedOrgUnit(connection, tenant, virtualOrg, "VIRTUAL", null,
                    ts("2024-01-01T00:00:00Z"), "infinity");

            insertMembership(connection, tenant, party, virtualOrg);

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_assign.org_membership WHERE tenant_id = ?
                    """, tenant))
                    .as("委员会成员关系是合法业务场景，约束不能把它一起拦掉")
                    .isEqualTo(1L);
        }
    }

    @Test
    @DisplayName("UAT-2 反向：HYBRID 节点同样可以挂成员（VIRTUAL/HYBRID 都在允许侧）")
    void membershipOnHybridNodeIsAllowed() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String party = seedParty(connection, tenant);
            String legalEntity = seedLegalEntity(connection, tenant);
            String hybridOrg = "OU-" + uid();
            seedOrgUnit(connection, tenant, hybridOrg, "HYBRID", legalEntity,
                    ts("2024-01-01T00:00:00Z"), "infinity");

            insertMembership(connection, tenant, party, hybridOrg);

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_assign.org_membership WHERE tenant_id = ?
                    """, tenant))
                    .as("HYBRID 是混合节点，允许挂成员；G-1 只拦 EMPLOYMENT 一档")
                    .isEqualTo(1L);
        }
    }

    @Test
    @DisplayName("UAT-2 负向：指向不存在的节点 → 23503（触发器不能静默放过脏引用）")
    void membershipOnMissingNodeIsRejected() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String party = seedParty(connection, tenant);

            SQLException rejected = catchSqlException(() ->
                    insertMembership(connection, tenant, party, "OU-NOT-EXIST-" + uid()));

            assertThat(rejected.getSQLState()).isEqualTo("23503");
            assertThat(rejected.getMessage()).contains("不存在");
        }
    }
}
