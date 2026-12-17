package com.orgauth.test.temporal;

import com.orgauth.common.temporal.TemporalPredicate;
import com.orgauth.common.temporal.TemporalQuery;
import com.orgauth.common.temporal.TemporalSqlBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 时态谓词的契约测试 —— 这是全项目最该被保护的一段字符串。
 *
 * <p>写错一个比较符号（{@code >=} 写成 {@code >}）在开发期几乎无感，
 * 但会让"某天生效的调岗"在生效当天查不到或多查一条。冻结包 §8.3 的
 * A1 闭开断言必须先在这一层被钉住，再谈 Testcontainers 的真库验证。
 */
class TemporalSqlBuilderTest {

    private static final Instant NOW = Instant.parse("2024-06-15T00:00:00Z");

    @Test
    @DisplayName("当前态谓词：闭开区间 + transaction_to 锚定 infinity")
    void currentStatePredicate() {
        assertThat(TemporalSqlBuilder.currentState())
                .isEqualTo("valid_from <= #{now} AND valid_to > #{now} AND transaction_to = 'infinity'");
    }

    @Test
    @DisplayName("as_of 谓词：不接受 as_known_at，只走 valid 轴 + 热行")
    void asOfPredicate() {
        assertThat(TemporalSqlBuilder.asOf())
                .contains("valid_from <= #{asOf}")
                .contains("valid_to > #{asOf}")
                .contains("transaction_to = 'infinity'")
                .doesNotContain("asKnownAt");
    }

    @Test
    @DisplayName("审计举证谓词：两条轴都必须命中，且 as_known_at 用开区间")
    void asOfAsKnownAtPredicate() {
        String sql = TemporalSqlBuilder.asOfAsKnownAt();
        assertThat(sql)
                .contains("valid_from <= #{asOf}")
                .contains("valid_to > #{asOf}")
                .contains("transaction_from <= #{asKnownAt}")
                .contains("transaction_to > #{asKnownAt}")
                .doesNotContain("infinity");
    }

    @Test
    @DisplayName("别名版本：列名全部加前缀，不误伤字符串字面量")
    void aliasHandling() {
        String sql = TemporalSqlBuilder.asOf("u");
        assertThat(sql).contains("u.valid_from").contains("u.valid_to");
        assertThat(sql).doesNotContain("u.u.");
        assertThat(sql).contains("transaction_to = 'infinity'");
    }

    @Test
    @DisplayName("build：按查询组合返回对应谓词与参数")
    void buildPredicate() {
        TemporalPredicate current = TemporalSqlBuilder.build(TemporalQuery.current(NOW));
        assertThat(current.params()).containsEntry("now", NOW);

        TemporalPredicate asOf = TemporalSqlBuilder.build(TemporalQuery.asOf(NOW, NOW));
        assertThat(asOf.params()).containsEntry("asOf", NOW).doesNotContainKey("asKnownAt");

        // as_known_at 必须落在 [as_of, now] 之间：晚于 now 等于"预知未来"，冻结包 §8.2 明确禁止。
        // 原先写成 2024-06-20（晚于本用例的 NOW=2024-06-15），会触发 INVALID_TEMPORAL_QUERY。
        Instant knownAt = Instant.parse("2024-06-10T00:00:00Z");
        TemporalPredicate audit = TemporalSqlBuilder.build(
                TemporalQuery.asOfAsKnownAt(Instant.parse("2024-06-01T00:00:00Z"), knownAt, NOW));
        assertThat(audit.params())
                .containsEntry("asOf", Instant.parse("2024-06-01T00:00:00Z"))
                .containsEntry("asKnownAt", knownAt);
    }
}
