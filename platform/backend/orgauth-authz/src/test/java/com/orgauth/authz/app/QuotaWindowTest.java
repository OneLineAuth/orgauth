package com.orgauth.authz.app;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配额窗口计算（契约 §5.4.1 / §5.4.4）的边界单测。
 *
 * <p><b>为什么值得单独一个测试类</b>：窗口只在"跨天/跨月那一刻"出错，
 * 而且错得很安静——正常日全对，月末少一天、闰年差一天，只有到对账时才发现。
 * 所以这里**只测边界**：23:59:59、00:00:00、跨年、闰日、12 月跨年。</p>
 */
class QuotaWindowTest {

    @Test
    @DisplayName("DAY：月末 23:59:59 归到当天 00:00:00Z")
    void dayStartAtMonthEnd() {
        assertEquals(Instant.parse("2026-12-31T00:00:00Z"),
                QuotaWindow.start(QuotaWindow.DAY, Instant.parse("2026-12-31T23:59:59Z")));
    }

    @Test
    @DisplayName("DAY：跨年零点归到新的一天（不是前一天）")
    void dayStartAcrossYear() {
        assertEquals(Instant.parse("2027-01-01T00:00:00Z"),
                QuotaWindow.start(QuotaWindow.DAY, Instant.parse("2027-01-01T00:00:00Z")));
    }

    @Test
    @DisplayName("MONTH：月末 23:59:59 归到当月 1 日 00:00:00Z")
    void monthStartAtMonthEnd() {
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"),
                QuotaWindow.start(QuotaWindow.MONTH, Instant.parse("2026-12-31T23:59:59Z")));
    }

    @Test
    @DisplayName("MONTH：跨年零点归到次年 1 月 1 日")
    void monthStartAcrossYear() {
        assertEquals(Instant.parse("2027-01-01T00:00:00Z"),
                QuotaWindow.start(QuotaWindow.MONTH, Instant.parse("2027-01-01T00:00:00Z")));
    }

    @Test
    @DisplayName("MONTH：闰日 2028-02-29 归到 2 月 1 日")
    void monthStartOnLeapDay() {
        assertEquals(Instant.parse("2028-02-01T00:00:00Z"),
                QuotaWindow.start(QuotaWindow.MONTH, Instant.parse("2028-02-29T12:00:00Z")));
    }

    @Test
    @DisplayName("MONTH：12 月窗口终点是次年 1 月 1 日（跨年）")
    void monthEndCrossesYear() {
        assertEquals(Instant.parse("2027-01-01T00:00:00Z"),
                QuotaWindow.end(QuotaWindow.MONTH, Instant.parse("2026-12-01T00:00:00Z")));
    }

    @Test
    @DisplayName("MONTH：闰年 2 月窗口终点是 3 月 1 日（不是 2 月 28/29）")
    void monthEndOnLeapFebruary() {
        assertEquals(Instant.parse("2028-03-01T00:00:00Z"),
                QuotaWindow.end(QuotaWindow.MONTH, Instant.parse("2028-02-01T00:00:00Z")));
    }

    @Test
    @DisplayName("DAY：窗口终点是次日 00:00:00Z（跨年）")
    void dayEndCrossesYear() {
        assertEquals(Instant.parse("2027-01-01T00:00:00Z"),
                QuotaWindow.end(QuotaWindow.DAY, Instant.parse("2026-12-31T00:00:00Z")));
    }

    // ---------------------------------------------------------------- 剩余次数

    @Test
    @DisplayName("#15 off-by-one：limit=3，用满 3 次后 remaining=0、would_exceed=true")
    void remainingAtExactLimit() {
        assertEquals(3, QuotaWindow.remaining(3, 0));
        assertEquals(2, QuotaWindow.remaining(3, 1));
        assertEquals(1, QuotaWindow.remaining(3, 2));
        // 第 3 次成功后：0（不是 -1，也不是 1）
        assertEquals(0, QuotaWindow.remaining(3, 3));
        assertTrue(QuotaWindow.wouldExceed(3, 3), "用到上限即视为超限（第 4 次必须失败）");
        assertFalse(QuotaWindow.wouldExceed(3, 2), "还剩 1 次时不该判超限");
    }

    @Test
    @DisplayName("#15 边界：used > limit（运维手工调整后）时 remaining 必须为 0，不能为负")
    void remainingNeverNegative() {
        assertEquals(0, QuotaWindow.remaining(3, 4));
        assertEquals(0, QuotaWindow.remaining(0, 0));
    }

    @Test
    @DisplayName("非法 window_kind 必须 fail-fast（不静默当成 DAY）")
    void invalidWindowKindRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> QuotaWindow.start("WEEK", Instant.parse("2026-12-07T00:00:00Z")));
        assertThrows(IllegalArgumentException.class, () -> QuotaWindow.end(null,
                Instant.parse("2026-12-07T00:00:00Z")));
    }
}
