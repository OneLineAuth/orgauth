package com.orgauth.test.constraint;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证规则：<b>SOLID 汇报同视图唯一</b>（DDL 冻结包 §6 X02 / 架构文档 §5.2）。
 *
 * <p>{@code orgauth_assign.reporting_relationship} 上的 {@code ex_solid_uniq} 对
 * (tenant_id, sub_assignment_id, view_id, 时段) 做 GiST 排他，仅对
 * {@code relationship_type='SOLID' AND transaction_to='infinity'} 的热行生效。
 * 也就是说：同一人在同一视图下、同一时段只能有一条实线汇报；换视图或换虚线/矩阵不受限。</p>
 *
 * <p>生产 DDL 另有 {@code ck_rr_no_self}（下级 ≠ 上级）与 view_id 外键，
 * 因此每个用例都要先建一张视图。</p>
 */
class SolidReportingUniqueTest extends AbstractConstraintTest {

    private static final String INSERT_VIEW = """
            INSERT INTO orgauth_org.org_view_definition
              (view_id, tenant_id, view_code, view_name, allowed_org_natures, membership_carrier,
               participates_in_legal_reporting, is_active)
            VALUES (?, ?, ?, ?, '["EMPLOYMENT"]'::jsonb, 'ASSIGNMENT', FALSE, TRUE)
            """;

    private static final String INSERT_REPORTING = """
            INSERT INTO orgauth_assign.reporting_relationship
              (relationship_id, tenant_id, sub_assignment_id, sup_assignment_id, view_id,
               relationship_type, discrepancy_reason, record_status, version_no,
               valid_from, valid_to, transaction_from, transaction_to)
            VALUES (?, ?, ?, ?, ?, ?, NULL, 'ACTIVE', 1,
                    CAST(? AS timestamptz), CAST(? AS timestamptz),
                    CAST(? AS timestamptz), 'infinity'::timestamptz)
            """;

    private String seedView(Connection connection, String tenantId) throws SQLException {
        String viewId = "V-" + uid();
        update(connection, INSERT_VIEW, viewId, tenantId, "VIEW-" + uid(), "测试视图");
        return viewId;
    }

    private void insert(Connection connection, String tenantId, String subAssignmentId, String viewId,
                        String type, Timestamp validFrom, Timestamp validTo) throws SQLException {
        update(connection, INSERT_REPORTING,
                "RR-" + uid(), tenantId, subAssignmentId, "AS-" + uid(), viewId, type,
                validFrom, validTo, ts("2024-01-01T00:00:00Z"));
    }

    @Test
    @DisplayName("X02：同视图两条重叠 SOLID 汇报 → 23P01")
    void overlappingSolidReportingInSameViewIsRejected() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String subAssignment = "AS-" + uid();
            String view = seedView(connection, tenant);

            insert(connection, tenant, subAssignment, view, "SOLID",
                    ts("2024-06-01T00:00:00Z"), ts("2024-12-01T00:00:00Z"));

            SQLException conflict = catchSqlException(() -> insert(connection, tenant, subAssignment, view,
                    "SOLID", ts("2024-08-01T00:00:00Z"), ts("2025-01-01T00:00:00Z")));

            assertThat(conflict.getSQLState()).isEqualTo("23P01");
            assertThat(conflict.getMessage()).contains("ex_solid_uniq");
        }
    }

    @Test
    @DisplayName("X02 反向：同一 sub_assignment 换一个视图挂 SOLID → 允许（约束维度含 view_id）")
    void sameSolidReportingInAnotherViewIsAllowed() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String subAssignment = "AS-" + uid();
            String viewA = seedView(connection, tenant);
            String viewB = seedView(connection, tenant);

            insert(connection, tenant, subAssignment, viewA, "SOLID",
                    ts("2024-06-01T00:00:00Z"), ts("2024-12-01T00:00:00Z"));
            insert(connection, tenant, subAssignment, viewB, "SOLID",
                    ts("2024-06-01T00:00:00Z"), ts("2024-12-01T00:00:00Z"));

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_assign.reporting_relationship
                     WHERE tenant_id = ? AND sub_assignment_id = ?
                    """, tenant, subAssignment))
                    .as("多视图并集是权限模型的基础，SOLID 唯一性只在单视图内成立")
                    .isEqualTo(2L);
        }
    }

    @Test
    @DisplayName("X02 边界：MATRIX / DOTTED_FUNCTIONAL 不受排他约束，可同视图重叠")
    void nonSolidReportingIsNotExclusive() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String subAssignment = "AS-" + uid();
            String view = seedView(connection, tenant);

            insert(connection, tenant, subAssignment, view, "MATRIX",
                    ts("2024-06-01T00:00:00Z"), ts("2024-12-01T00:00:00Z"));
            insert(connection, tenant, subAssignment, view, "DOTTED_FUNCTIONAL",
                    ts("2024-06-01T00:00:00Z"), ts("2024-12-01T00:00:00Z"));

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_assign.reporting_relationship
                     WHERE tenant_id = ? AND sub_assignment_id = ?
                    """, tenant, subAssignment))
                    .as("只有 SOLID 受排他约束；矩阵/虚线必须允许多条")
                    .isEqualTo(2L);
        }
    }
}
