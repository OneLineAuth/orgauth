package com.orgauth.test.constraint;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证规则：<b>主职唯一性拦截</b>（UAT-1 / 架构文档 §9.2 第 1 条 / DDL 冻结包 §6 X01）。
 *
 * <p>规则原文：同一人同一时间段录入两段 {@code is_primary=true} 的任职，数据库抛出 GiST 冲突即通过。
 * 落地形式是 {@code orgauth_assign.assignment} 上的排他约束 {@code ex_primary_uniq}，
 * WHERE 为 {@code is_primary AND org_nature='EMPLOYMENT' AND transaction_to='infinity'}。</p>
 *
 * <p>断言层次：SQLState {@code 23P01}（exclusion_violation）+ 错误信息带约束名——
 * 只断言"抛异常"不够，CHECK 违反也是异常（23514），必须能区分。</p>
 *
 * <p>生产 DDL 另有一条 D-6 一致性约束：{@code is_primary = (assignment_type='PRIMARY')}，
 * 所以插入时两者必须同时成立。</p>
 */
class PrimaryAssignmentUniqueTest extends AbstractConstraintTest {

    private static final String INSERT_ASSIGNMENT = """
            INSERT INTO orgauth_assign.assignment
              (assignment_id, tenant_id, party_id, org_unit_id, org_nature, legal_entity_id,
               is_primary, assignment_type, record_status, version_no,
               valid_from, valid_to, transaction_from, transaction_to)
            VALUES (?, ?, ?, ?, ?, NULL, ?, ?, 'ACTIVE', 1,
                    CAST(? AS timestamptz), CAST(? AS timestamptz),
                    CAST(? AS timestamptz), 'infinity'::timestamptz)
            """;

    private void insert(Connection connection, String tenantId, String partyId, String orgUnitId,
                        String orgNature, boolean primary, Timestamp validFrom, Timestamp validTo)
            throws SQLException {
        update(connection, INSERT_ASSIGNMENT,
                "AS-" + uid(), tenantId, partyId, orgUnitId, orgNature,
                primary, primary ? "PRIMARY" : "CONCURRENT",
                validFrom, validTo, ts("2024-01-01T00:00:00Z"));
    }

    @Test
    @DisplayName("UAT-1：同一人两段重叠的 is_primary=true 任职 → 排他约束抛 23P01")
    void duplicatePrimaryAssignmentOverSamePeriodIsRejectedByDatabase() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String party = seedParty(connection, tenant);
            String org = "OU-" + uid();

            insert(connection, tenant, party, org, "EMPLOYMENT", true,
                    ts("2024-06-01T00:00:00Z"), ts("2024-09-01T00:00:00Z"));

            SQLException conflict = catchSqlException(() -> insert(connection, tenant, party, org,
                    "EMPLOYMENT", true, ts("2024-06-15T00:00:00Z"), ts("2024-10-01T00:00:00Z")));

            assertThat(conflict.getSQLState())
                    .as("GiST 排他约束冲突必须是 23P01，而不是 23514/23505")
                    .isEqualTo("23P01");
            assertThat(conflict.getMessage())
                    .as("错误信息必须指向 ex_primary_uniq，才能证明是被正确的那条约束拦下")
                    .contains("ex_primary_uniq");

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_assign.assignment WHERE tenant_id = ? AND party_id = ?
                    """, tenant, party))
                    .as("被拒绝的写入不得留下任何行")
                    .isEqualTo(1L);
        }
    }

    @Test
    @DisplayName("UAT-1 反向：不同 org_nature 的主职可以共存（约束 WHERE 含 org_nature='EMPLOYMENT'）")
    void primaryAssignmentsWithDifferentOrgNatureMayCoexist() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String party = seedParty(connection, tenant);

            insert(connection, tenant, party, "OU-" + uid(), "EMPLOYMENT", true,
                    ts("2024-06-01T00:00:00Z"), ts("2024-09-01T00:00:00Z"));
            insert(connection, tenant, party, "OU-" + uid(), "VIRTUAL", true,
                    ts("2024-06-01T00:00:00Z"), ts("2024-09-01T00:00:00Z"));

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_assign.assignment WHERE tenant_id = ? AND party_id = ?
                    """, tenant, party))
                    .as("EMPLOYMENT 主职 + VIRTUAL 主职并存是约束允许的（虚拟域不占实体主职名额）")
                    .isEqualTo(2L);
        }
    }

    @Test
    @DisplayName("UAT-1 边界：首尾相接的两段主职（[a,b) 与 [b,c)）不算重叠，应允许")
    void adjacentPrimaryAssignmentsAreAllowed() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String party = seedParty(connection, tenant);

            insert(connection, tenant, party, "OU-" + uid(), "EMPLOYMENT", true,
                    ts("2024-06-01T00:00:00Z"), ts("2024-07-01T00:00:00Z"));
            insert(connection, tenant, party, "OU-" + uid(), "EMPLOYMENT", true,
                    ts("2024-07-01T00:00:00Z"), ts("2024-08-01T00:00:00Z"));

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_assign.assignment WHERE tenant_id = ? AND party_id = ?
                    """, tenant, party))
                    .as("闭开区间 [from,to) 下 A.to == B.from 不重叠；报 23P01 说明区间被写成了闭区间")
                    .isEqualTo(2L);
        }
    }
}
