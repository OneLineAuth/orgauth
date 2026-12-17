package com.orgauth.test.constraint;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证规则：<b>变更冲突互斥</b>（UAT-9 / DDL 冻结包 §6 X03 / B3 §6.2 / 生产脚本 V3__org.sql）。
 *
 * <p>同一 {@code target_org_unit_id} 上，状态属于 {@code PENDING / EXECUTING / FAILED} 的记录
 * 最多一条，靠部分唯一索引 {@code idx_org_change_active} 兜底；{@code DRAFT}、{@code EFFECTIVE}
 * 等不占锁。</p>
 *
 * <p>v1.3 §5.2 原版只锁 {@code PENDING} 且不含 tenant，会让"执行中""失败待恢复"两个窗口敞着——
 * 这正是脏数据被覆盖的入口。Gate 1 Q3 已裁决以 B3 §6.2 为准。</p>
 */
class ChangeConcurrencyTest extends AbstractConstraintTest {

    private static final String INSERT_CHANGE = """
            INSERT INTO orgauth_org.org_change_event
              (change_id, tenant_id, change_type, target_scope, status, target_org_unit_id,
               effect_date, operator_id)
            VALUES (?, ?, 'DISSOLVE', 'ORG', ?, ?, DATE '2024-07-01', ?)
            """;

    private void insertChange(Connection connection, String tenantId, String targetOrgUnitId, String status)
            throws SQLException {
        update(connection, INSERT_CHANGE, "CH-" + uid(), tenantId, status, targetOrgUnitId, "OP-" + uid());
    }

    @Test
    @DisplayName("UAT-9：同一部门已有 PENDING 变更时，第二条 EXECUTING 变更 → 23505")
    void secondActiveChangeOnSameOrgIsRejected() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String orgUnitId = "OU-" + uid();

            insertChange(connection, tenant, orgUnitId, "PENDING");

            SQLException conflict = catchSqlException(() -> insertChange(connection, tenant, orgUnitId, "EXECUTING"));

            assertThat(conflict.getSQLState())
                    .as("唯一索引冲突是 23505（不是排他约束的 23P01）")
                    .isEqualTo("23505");
            assertThat(conflict.getMessage()).contains("idx_org_change_active");

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_org.org_change_event
                     WHERE tenant_id = ? AND target_org_unit_id = ?
                    """, tenant, orgUnitId))
                    .as("第二个管理员的操作必须整体失败，不能留下半条记录")
                    .isEqualTo(1L);
        }
    }

    @Test
    @DisplayName("X03 覆盖 FAILED：失败事件仍占锁（否则脏数据会被新变更覆盖，B3 §6.2）")
    void failedChangeStillHoldsTheLock() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String orgUnitId = "OU-" + uid();

            insertChange(connection, tenant, orgUnitId, "FAILED");

            SQLException conflict = catchSqlException(() -> insertChange(connection, tenant, orgUnitId, "PENDING"));

            assertThat(conflict.getSQLState()).isEqualTo("23505");
            assertThat(conflict.getMessage()).contains("idx_org_change_active");
        }
    }

    @Test
    @DisplayName("X03 反向：DRAFT 不占锁，可与 PENDING 并存（向导未提交不应互相挡路）")
    void draftDoesNotTakeTheLock() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String orgUnitId = "OU-" + uid();

            insertChange(connection, tenant, orgUnitId, "PENDING");
            insertChange(connection, tenant, orgUnitId, "DRAFT");

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_org.org_change_event
                     WHERE tenant_id = ? AND target_org_unit_id = ?
                    """, tenant, orgUnitId))
                    .as("部分唯一索引的 WHERE 只含 PENDING/EXECUTING/FAILED，DRAFT 必须能并存")
                    .isEqualTo(2L);
        }
    }

    @Test
    @DisplayName("X03 反向：EFFECTIVE 是终态，不占锁，可为同一部门再次发起变更")
    void effectiveChangeDoesNotBlockNewOne() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String orgUnitId = "OU-" + uid();

            insertChange(connection, tenant, orgUnitId, "EFFECTIVE");
            insertChange(connection, tenant, orgUnitId, "PENDING");

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_org.org_change_event
                     WHERE tenant_id = ? AND target_org_unit_id = ?
                    """, tenant, orgUnitId))
                    .isEqualTo(2L);
        }
    }
}
