package com.orgauth.authz.spi;

import com.orgauth.spi.EvalContext;
import com.orgauth.spi.EvalRequest;
import com.orgauth.spi.EvalResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * S2 时间窗求值器：结构校验、跨零点、时区边界、非法输入收紧。
 *
 * <p>这些用例只调求值器本身，不经过判定主流程——把"时间算法"与"授权合成"分开测，
 * 失败时才能立刻判断是规则算错了还是集成接错了。</p>
 */
class TimeWindowConditionEvaluatorTest {

    private final TimeWindowConditionEvaluator evaluator = new TimeWindowConditionEvaluator();

    @Test
    @DisplayName("普通周期窗口：工作日 08:00-20:00，边界严格 [from, to)")
    void normalWindowHonoursHalfOpenBoundary() {
        String expr = """
                {"tz":"Asia/Shanghai","windows":[
                  {"days":["MON","TUE","WED","THU","FRI"],"from":"08:00","to":"20:00"}
                ]}
                """;
        // 2026-11-16 是周一；上海 = UTC+8
        assertFalse(eval(expr, "2026-11-16T15:59:00Z").value(), "23:59 不在 08:00-20:00");
        assertFalse(eval(expr, "2026-11-16T16:01:00Z").value(), "次日 00:01 不在 08:00-20:00");
        assertFalse(eval(expr, "2026-11-15T23:59:00Z").value(), "07:59 严格早于 from");
        assertTrue(eval(expr, "2026-11-16T00:00:00Z").value(), "08:00 含在窗口内");
        assertTrue(eval(expr, "2026-11-16T11:59:00Z").value(), "19:59 含在窗口内");
        assertFalse(eval(expr, "2026-11-16T12:00:00Z").value(), "20:00 是开区间端点，不含");
        assertFalse(eval(expr, "2026-11-21T02:00:00Z").value(), "周六不在 days 内");
    }

    @Test
    @DisplayName("省略 days = 每天：周一 00:00 与周日 23:59 都命中")
    void omittedDaysMeansEveryDay() {
        String expr = """
                {"tz":"Asia/Shanghai","windows":[{"from":"00:00","to":"23:59"}]}
                """;
        assertTrue(eval(expr, "2026-11-16T02:00:00Z").value());
        assertFalse(eval(expr, "2026-11-16T15:59:00Z").value(), "23:59 是开区间端点，不含");
    }

    @Test
    @DisplayName("跨零点窗口：22:00-06:00，23:59 与 00:01 都命中，06:00 不命中")
    void crossMidnightWindowSpansBothSides() {
        String expr = """
                {"tz":"Asia/Shanghai","windows":[
                  {"days":["MON"],"from":"22:00","to":"06:00"}
                ]}
                """;
        assertTrue(eval(expr, "2026-11-16T15:59:00Z").value(), "周一 23:59 命中当天段");
        assertTrue(eval(expr, "2026-11-16T16:01:00Z").value(), "周二 00:01 命中前一日开始段");
        assertFalse(eval(expr, "2026-11-16T13:59:00Z").value(), "周一 21:59 尚未开始");
        assertFalse(eval(expr, "2026-11-16T22:00:00Z").value(), "周二 06:00 端点不命中");
        assertFalse(eval(expr, "2026-11-17T11:00:00Z").value(), "周三 19:00 不在窗口");
    }

    @Test
    @DisplayName("时区按 tz 解释：同一瞬间上海命中、UTC 不命中")
    void timezoneIsAppliedBeforeComparingTimes() {
        String shanghai = """
                {"tz":"Asia/Shanghai","windows":[{"from":"00:00","to":"01:00"}]}
                """;
        String utc = """
                {"tz":"UTC","windows":[{"from":"00:00","to":"01:00"}]}
                """;
        Instant instant = Instant.parse("2026-11-16T16:30:00Z"); // 上海 00:30 / UTC 16:30
        assertTrue(eval(shanghai, instant).value());
        assertFalse(eval(utc, instant).value());
    }

    @Test
    @DisplayName("非法 JSON / 缺字段 / 非法时区 / 非法时间 / 未知字段 → false + reason")
    void malformedExpressionsAreAlwaysFalse() {
        assertFalseWithReason(null);
        assertFalseWithReason("");
        assertFalseWithReason("not-json");
        assertFalseWithReason("[]");
        assertFalseWithReason("{}");
        assertFalseWithReason("""
                {"tz":"Mars/Base","windows":[{"from":"08:00","to":"18:00"}]}
                """);
        assertFalseWithReason("""
                {"tz":"Asia/Shanghai"}
                """);
        assertFalseWithReason("""
                {"tz":"Asia/Shanghai","windows":[]}
                """);
        assertFalseWithReason("""
                {"tz":"Asia/Shanghai","windows":[{"to":"18:00"}]}
                """);
        assertFalseWithReason("""
                {"tz":"Asia/Shanghai","windows":[{"from":"8:00","to":"18:00"}]}
                """);
        assertFalseWithReason("""
                {"tz":"Asia/Shanghai","windows":[{"from":"08:00","to":"08:00"}]}
                """);
        assertFalseWithReason("""
                {"tz":"Asia/Shanghai","windows":[{"days":["MONDAY"],"from":"08:00","to":"18:00"}]}
                """);
        assertFalseWithReason("""
                {"tz":"Asia/Shanghai","windows":[{"from":"08:00","to":"18:00"}],"shift":"A"}
                """);
    }

    @Test
    @DisplayName("无 as_of → false（收紧），不读系统当前时间")
    void missingAsOfIsFalse() {
        String expr = """
                {"tz":"Asia/Shanghai","windows":[{"from":"00:00","to":"23:59"}]}
                """;
        EvalResult result = evaluator.evaluate(new EvalRequest(expr,
                new EvalContext(Map.of(), Map.of(), Map.of(), null), "1.0"));
        assertFalse(result.value());
        assertNotNull(result.reason());
    }

    // ------------------------------------------------------------------

    private EvalResult eval(String expression, String instant) {
        return eval(expression, Instant.parse(instant));
    }

    private EvalResult eval(String expression, Instant instant) {
        return evaluator.evaluate(new EvalRequest(expression,
                new EvalContext(Map.of(), Map.of(), Map.of(), instant), "1.0"));
    }

    private void assertFalseWithReason(String expression) {
        EvalResult result = evaluator.evaluate(new EvalRequest(expression,
                new EvalContext(Map.of(), Map.of(), Map.of(),
                        Instant.parse("2026-11-16T02:00:00Z")), "1.0"));
        assertFalse(result.value(), "非法表达式必须 false：" + expression);
        assertNotNull(result.reason(), "失败必须带可解释原因：" + expression);
    }
}
