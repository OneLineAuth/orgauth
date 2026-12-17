package com.orgauth.common.time;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

/**
 * 时钟提供者：全项目唯一允许获取"现在"的地方。
 *
 * <p>为什么禁止 {@code LocalDateTime.now()}（规范 §8.5）：
 * 时态系统的所有测试都要构造"未来生效""历史某个时点"的场景。如果业务代码直接调 now()，
 * 这类测试只能靠 sleep 或改系统时间，结果是没人写、或者写成 flaky。
 * 把时间收进一个可替换的 Clock，测试里注入固定时钟即可精确到纳秒地断言时态区间。
 *
 * <p>为什么用 UTC 的 Clock：DB 全部是 TIMESTAMPTZ（冻结包 N20），内部统一用 Instant，
 * 只在展示层做时区转换。混用 LocalDateTime 会重演 N18 的时区哨兵值事故。
 */
public class ClockProvider {

    private final Clock clock;

    public ClockProvider() {
        this(Clock.systemUTC());
    }

    public ClockProvider(Clock clock) {
        this.clock = clock;
    }

    /** 固定时钟：仅供测试构造时态场景，生产环境不得调用。 */
    public static ClockProvider fixed(Instant instant) {
        return new ClockProvider(Clock.fixed(instant, ZoneOffset.UTC));
    }

    public Clock clock() {
        return clock;
    }

    public Instant now() {
        return clock.instant();
    }

    /** 业务日期（如变更单的 effect_date）。与时间轴分离，不要用 now() 截断得到。 */
    public LocalDate today() {
        return LocalDate.ofInstant(now(), ZoneOffset.UTC);
    }
}
