package com.orgauth.test.constraint;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证规则：<b>双时态查询语义</b>——DDL 冻结包 §8.3 的 A1 / A2 / A3，即 UAT-3 的精确版。
 *
 * <pre>
 * 业务时点：valid_from &lt;= :as_of AND valid_to &gt; :as_of AND transaction_to = 'infinity'
 * 审计举证：valid_from &lt;= :as_of AND valid_to &gt; :as_of
 *           AND transaction_from &lt;= :as_known_at AND transaction_to &gt; :as_known_at
 * </pre>
 *
 * <p>A1 决定边界日算谁的；A2 决定迟到录入能不能被举证；A3 决定状态翻转后会不会出现
 * "同一时点两条有效记录"。生产 DDL 里 {@code org_unit} 的 PK 是
 * {@code (org_unit_id, version_no)}，同一实体换代时 version_no +1、org_code 不变（Q1 裁决）。</p>
 */
class TemporalQuerySemanticsTest extends AbstractConstraintTest {

    @Test
    @DisplayName("A1 闭开区间：valid=[2024-06-01, 2024-07-01)，as_of=06-01 命中、as_of=07-01 不命中")
    void a1ClosedOpenIntervalAtBothBoundaries() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String orgUnitId = "OU-" + uid();

            seedOrgUnit(connection, tenant, orgUnitId, newOrgCode(), "EMPLOYMENT", null,
                    ts("2024-06-01T00:00:00Z"), ts("2024-07-01T00:00:00Z"),
                    1, ts("2024-05-20T00:00:00Z"), "infinity");

            assertThat(countAsOf(connection, orgUnitId, ts("2024-06-01T00:00:00Z")))
                    .as("A1：valid_from 当日必须命中（闭端）")
                    .isEqualTo(1L);

            assertThat(countAsOf(connection, orgUnitId, ts("2024-07-01T00:00:00Z")))
                    .as("A1：valid_to 当日必须不命中（开端）——写成 <= valid_to 就会在这里变红")
                    .isZero();

            assertThat(countAsOf(connection, orgUnitId, ts("2024-06-30T23:59:59Z")))
                    .as("失效前一秒仍属有效区间")
                    .isEqualTo(1L);

            assertThat(countAsOf(connection, orgUnitId, ts("2024-05-31T23:59:59Z")))
                    .as("生效前一秒不得命中")
                    .isZero();
        }
    }

    @Test
    @DisplayName("A2 迟到录入：6/1 生效但 6/15 才录入，as_known_at=6/10 查不到、6/20 查得到")
    void a2LateRecordedFactsRespectAsKnownAt() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String orgUnitId = "OU-" + uid();

            seedOrgUnit(connection, tenant, orgUnitId, newOrgCode(), "EMPLOYMENT", null,
                    ts("2024-06-01T00:00:00Z"), ts("2024-07-01T00:00:00Z"),
                    1, ts("2024-06-15T00:00:00Z"), "infinity");

            assertThat(countAsKnown(connection, orgUnitId,
                    ts("2024-06-01T00:00:00Z"), ts("2024-06-10T00:00:00Z")))
                    .as("A2：6/10 时我们还没有这条认知，必须查不到（不能拿今天的数据穿越回过去举证）")
                    .isZero();

            assertThat(countAsKnown(connection, orgUnitId,
                    ts("2024-06-01T00:00:00Z"), ts("2024-06-20T00:00:00Z")))
                    .as("A2：6/20 时已录入，应能查到")
                    .isEqualTo(1L);

            assertThat(countAsOf(connection, orgUnitId, ts("2024-06-01T00:00:00Z")))
                    .as("§8.2 缺省规则：不传 as_known_at 等价于只看热行，应命中")
                    .isEqualTo(1L);
        }
    }

    @Test
    @DisplayName("A3 翻转不重叠：状态机翻转后，任一时点 count=1（无 ACTIVE/SUPERSEDED 双行）")
    void a3StatusFlipNeverLeavesTwoVisibleRows() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String orgUnitId = "OU-" + uid();
            // Gate 1 Q1 后同一实体换代时 org_code 不变（永不可变列），
            // 复用同一编码本身就是 U01 部分唯一索引的回归防线。
            String orgCode = newOrgCode();
            Timestamp flipAt = ts("2024-06-10T00:00:00Z");

            seedOrgUnit(connection, tenant, orgUnitId, orgCode, "EMPLOYMENT", null,
                    ts("2024-01-01T00:00:00Z"), "infinity", 1, ts("2024-01-01T00:00:00Z"), "infinity");

            // 翻转协议（架构 §5.1）：同一事务内先闭合旧行，再插新行
            int closed = update(connection, """
                    UPDATE orgauth_org.org_unit
                       SET transaction_to = CAST(? AS timestamptz), record_status = 'SUPERSEDED'
                     WHERE org_unit_id = ? AND transaction_to = 'infinity'::timestamptz
                    """, flipAt, orgUnitId);
            assertThat(closed).isEqualTo(1);

            seedOrgUnit(connection, tenant, orgUnitId, orgCode, "EMPLOYMENT", null,
                    ts("2024-01-01T00:00:00Z"), "infinity", 2, flipAt, "infinity");

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_org.org_unit
                     WHERE org_unit_id = ? AND transaction_to = 'infinity'::timestamptz
                    """, orgUnitId))
                    .as("A3：热行永远只有一条，否则 /check 会拿到两份策略")
                    .isEqualTo(1L);

            List<Timestamp> probes = List.of(
                    ts("2024-02-01T00:00:00Z"),
                    ts("2024-06-01T00:00:00Z"),
                    flipAt,
                    ts("2024-06-11T00:00:00Z"),
                    ts("2024-12-31T00:00:00Z"));

            for (Timestamp asOf : probes) {
                assertThat(countAsOf(connection, orgUnitId, asOf))
                        .as("A3：as_of=%s 时必须恰好 1 行（不能既 ACTIVE 又 SUPERSEDED）", asOf)
                        .isEqualTo(1L);
            }

            assertThat(countAsKnown(connection, orgUnitId, ts("2024-02-01T00:00:00Z"),
                    ts("2024-05-01T00:00:00Z")))
                    .as("A3：翻转前时点按当时认知只能看到 v1")
                    .isEqualTo(1L);

            assertThat(countAsKnown(connection, orgUnitId, ts("2024-02-01T00:00:00Z"),
                    ts("2024-07-01T00:00:00Z")))
                    .as("A3：翻转后按当时认知也只能看到 v2")
                    .isEqualTo(1L);
        }
    }

    private long countAsOf(Connection connection, String orgUnitId, Timestamp asOf) throws SQLException {
        return count(connection, """
                SELECT count(*) FROM orgauth_org.org_unit
                 WHERE org_unit_id = ?
                   AND valid_from <= CAST(? AS timestamptz)
                   AND valid_to   >  CAST(? AS timestamptz)
                   AND transaction_to = 'infinity'::timestamptz
                """, orgUnitId, asOf, asOf);
    }

    private long countAsKnown(Connection connection, String orgUnitId, Timestamp asOf, Timestamp asKnownAt)
            throws SQLException {
        return count(connection, """
                SELECT count(*) FROM orgauth_org.org_unit
                 WHERE org_unit_id = ?
                   AND valid_from <= CAST(? AS timestamptz)
                   AND valid_to   >  CAST(? AS timestamptz)
                   AND transaction_from <= CAST(? AS timestamptz)
                   AND transaction_to   >  CAST(? AS timestamptz)
                """, orgUnitId, asOf, asOf, asKnownAt, asKnownAt);
    }
}
