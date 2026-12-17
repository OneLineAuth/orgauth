package com.orgauth.test.constraint;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证规则：<b>时态区间合法性</b>（{@code ck_*_valid_range} / {@code ck_*_tx_range}）、
 * <b>时态列类型统一</b>（N20 / C21，CI 门禁 G5），以及 <b>编码唯一性</b>
 * （U01 部分唯一索引，Gate 1 Q1 裁决）。
 *
 * <p>为什么区间 CHECK 重要：{@code tstzrange(valid_from, valid_to)} 传 NULL 或空区间会直接抛错，
 * 这两个 CHECK 是排他约束之前的第一道闸；列类型混进 {@code TIMESTAMP} 会让排他约束随会话时区漂移。</p>
 *
 * <p><b>编码唯一性的配套硬规则（Code Review 必查）</b>：编码查重必须<b>查全表（含历史行）</b>，
 * 不能只查 {@code transaction_to='infinity'} 的当前行——部分索引管不住历史行，服务层必须兜底。</p>
 */
class TemporalRangeTest extends AbstractConstraintTest {

    @Test
    @DisplayName("UAT-3 底座：valid_from >= valid_to 被 ck_org_unit_valid_range 拒绝（23514）")
    void validRangeMustBeStrictlyIncreasing() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);

            // 空区间（from == to）
            SQLException emptyRange = catchSqlException(() -> seedOrgUnit(connection, tenant,
                    "OU-" + uid(), newOrgCode(), "EMPLOYMENT", null,
                    ts("2024-06-01T00:00:00Z"), ts("2024-06-01T00:00:00Z"),
                    1, ts("2024-01-01T00:00:00Z"), "infinity"));
            assertThat(emptyRange.getSQLState()).isEqualTo("23514");
            assertThat(emptyRange.getMessage()).contains("ck_org_unit_valid_range");

            // 反向区间（from > to）
            SQLException reversedRange = catchSqlException(() -> seedOrgUnit(connection, tenant,
                    "OU-" + uid(), newOrgCode(), "EMPLOYMENT", null,
                    ts("2024-08-01T00:00:00Z"), ts("2024-06-01T00:00:00Z"),
                    1, ts("2024-01-01T00:00:00Z"), "infinity"));
            assertThat(reversedRange.getSQLState()).isEqualTo("23514");
            assertThat(reversedRange.getMessage()).contains("ck_org_unit_valid_range");
        }
    }

    @Test
    @DisplayName("ck_tx_range：transaction_from >= transaction_to 被拒绝（23514）")
    void transactionRangeMustBeStrictlyIncreasing() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);

            SQLException rejected = catchSqlException(() -> seedOrgUnit(connection, tenant,
                    "OU-" + uid(), newOrgCode(), "EMPLOYMENT", null,
                    ts("2024-06-01T00:00:00Z"), ts("2024-09-01T00:00:00Z"),
                    1, ts("2024-06-01T00:00:00Z"), ts("2024-05-01T00:00:00Z")));

            assertThat(rejected.getSQLState()).isEqualTo("23514");
            assertThat(rejected.getMessage()).contains("ck_org_unit_tx_range");
        }
    }

    @Test
    @DisplayName("ck_valid_range 不能拦住合法的 infinity 开区间（防止把约束写成 IS NOT NULL）")
    void openEndedValidRangeIsAccepted() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            seedOrgUnit(connection, tenant, "OU-" + uid(), "EMPLOYMENT", null,
                    ts("2024-06-01T00:00:00Z"), "infinity");

            assertThat(count(connection, "SELECT count(*) FROM orgauth_org.org_unit WHERE tenant_id = ?", tenant))
                    .isEqualTo(1L);
        }
    }

    @Test
    @DisplayName("N20 / G5：5 个业务 schema 里所有时态列必须是 timestamp with time zone")
    void allTemporalColumnsMustBeTimestamptz() throws Exception {
        try (Connection connection = newSuperConnection()) {
            List<String> offenders = strings(connection, """
                    SELECT table_schema || '.' || table_name || '.' || column_name || ' = ' || data_type
                      FROM information_schema.columns
                     WHERE table_schema IN ('orgauth_core', 'orgauth_org', 'orgauth_assign',
                                            'orgauth_authz', 'orgauth_int')
                       AND column_name IN ('valid_from', 'valid_to', 'transaction_from', 'transaction_to')
                       AND data_type <> 'timestamp with time zone'
                     ORDER BY table_schema, table_name, column_name
                    """);

            assertThat(offenders)
                    .as("N20：时态列若为 TIMESTAMP，tstzrange() 会报函数不存在或随会话时区漂移")
                    .isEmpty();
        }
    }

    // -----------------------------------------------------------------------
    // U01 编码唯一性（Gate 1 Q1）：三条断言，缺一条都不算覆盖
    // -----------------------------------------------------------------------

    @Test
    @DisplayName("U01 ①：同一实体的第二个版本行可以复用同一 org_code（不撞键）")
    void secondVersionRowMayReuseTheSameOrgCode() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String orgUnitId = "OU-" + uid();
            String orgCode = newOrgCode();

            seedOrgUnit(connection, tenant, orgUnitId, orgCode, "EMPLOYMENT", null,
                    ts("2024-01-01T00:00:00Z"), "infinity", 1, ts("2024-01-01T00:00:00Z"), "infinity");

            // 双时态"修改"：先闭合旧行（transaction_to 收口，行仍在表里）
            int closed = update(connection, """
                    UPDATE orgauth_org.org_unit
                       SET transaction_to = CAST(? AS timestamptz), record_status = 'SUPERSEDED'
                     WHERE org_unit_id = ? AND transaction_to = 'infinity'::timestamptz
                    """, ts("2024-06-01T00:00:00Z"), orgUnitId);
            assertThat(closed).isEqualTo(1);

            // 再插入新版本：org_code 不变（永不可变列），version_no +1（PK = 业务ID+版本号）
            seedOrgUnit(connection, tenant, orgUnitId, orgCode, "EMPLOYMENT", null,
                    ts("2024-01-01T00:00:00Z"), "infinity", 2, ts("2024-06-01T00:00:00Z"), "infinity");

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_org.org_unit WHERE tenant_id = ? AND org_code = ?
                    """, tenant, orgCode))
                    .as("同一编码下应有两代版本行（全表唯一约束会让这条测试直接红）")
                    .isEqualTo(2L);
            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_org.org_unit
                     WHERE tenant_id = ? AND org_code = ? AND transaction_to = 'infinity'::timestamptz
                    """, tenant, orgCode))
                    .as("当前行仍然只有一条——这才是部分唯一索引保证的东西")
                    .isEqualTo(1L);
        }
    }

    @Test
    @DisplayName("U01 ②：另一个组织使用同一 org_code 必须撞唯一键（23505）")
    void anotherOrgWithTheSameCodeIsRejected() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String orgCode = newOrgCode();

            seedOrgUnit(connection, tenant, "OU-" + uid(), orgCode, "EMPLOYMENT", null,
                    ts("2024-01-01T00:00:00Z"), "infinity");

            SQLException conflict = catchSqlException(() -> seedOrgUnit(connection, tenant,
                    "OU-" + uid(), orgCode, "EMPLOYMENT", null,
                    ts("2024-02-01T00:00:00Z"), "infinity"));

            assertThat(conflict.getSQLState())
                    .as("部分唯一索引冲突仍是 23505")
                    .isEqualTo("23505");
            assertThat(conflict.getMessage())
                    .as("必须由两道编码守卫之一拒绝：V9 触发器（BEFORE INSERT，先触发）"
                            + "或部分唯一索引 uk_org_unit_code（并发兜底）；"
                            + "不接受任何其他约束的冲突——那说明这条规则其实没被校验")
                    .containsAnyOf("uk_org_unit_code", "组织编码不可复用");
        }
    }

    @Test
    @DisplayName("U01 ③：组织撤销（DISSOLVED，仅闭合 valid_to）后，同编码新建组织仍然撞键")
    void dissolvedOrgCodeIsStillOccupied() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String orgCode = newOrgCode();
            String dissolvedOrgId = "OU-" + uid();

            seedOrgUnit(connection, tenant, dissolvedOrgId, orgCode, "EMPLOYMENT", null,
                    ts("2024-01-01T00:00:00Z"), "infinity");

            // 撤销 = 闭合 valid_to + 置 DISSOLVED；transaction_to 仍是 infinity（关键）
            int dissolved = update(connection, """
                    UPDATE orgauth_org.org_unit
                       SET lifecycle_status = 'DISSOLVED', valid_to = CAST(? AS timestamptz)
                     WHERE org_unit_id = ? AND transaction_to = 'infinity'::timestamptz
                    """, ts("2024-07-01T00:00:00Z"), dissolvedOrgId);
            assertThat(dissolved).isEqualTo(1);

            SQLException conflict = catchSqlException(() -> seedOrgUnit(connection, tenant,
                    "OU-" + uid(), orgCode, "EMPLOYMENT", null,
                    ts("2024-08-01T00:00:00Z"), "infinity"));

            assertThat(conflict.getSQLState())
                    .as("U01 的核心承诺：编码永不复用，含已撤销的组织")
                    .isEqualTo("23505");
            assertThat(conflict.getMessage())
                    .as("撤销后编码仍被 V9 登记表占住：由触发器（最先触发）或部分唯一索引拒绝")
                    .containsAnyOf("uk_org_unit_code", "组织编码不可复用");

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_org.org_unit WHERE tenant_id = ? AND org_code = ?
                    """, tenant, orgCode))
                    .as("撤销不会让旧行消失，编码始终被占住")
                    .isEqualTo(1L);
        }
    }
}
