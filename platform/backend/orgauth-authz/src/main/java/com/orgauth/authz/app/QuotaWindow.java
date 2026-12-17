package com.orgauth.authz.app;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

/**
 * 配额窗口计算（配额，契约 §5.4.1 / §5.4.4）。
 *
 * <p><b>为什么单独一个纯函数类</b>：窗口算错的话，后面所有数字（remaining、used、对账）
 * 全是错的，而且错误不会立刻暴露——只在"跨天/跨月那一刻"出现，极难复现。
 * 所以把窗口计算从映射器与业务逻辑里摘出来，用单测把边界钉死：
 * 跨年、闰日、月末 23:59:59、整点 00:00:00。</p>
 *
 * <p><b>只用 UTC、只用 calendar</b>：契约 §5.4.1 写死 calendar 窗口（DAY/MONTH），
 * 不支持 rolling——rolling 的窗口起点依赖"上次扣减时刻"，两次调用可能给出不同答案，
 * 调用方无法复现，也无法对账。</p>
 */
public final class QuotaWindow {

    public static final String DAY = "DAY";
    public static final String MONTH = "MONTH";

    private QuotaWindow() {
    }

    /**
     * 给定时刻所在的窗口起点（UTC 整点边界）。
     *
     * @throws IllegalArgumentException 窗口类型非法（调用方应已校验；这里 fail-fast）
     */
    public static Instant start(String windowKind, Instant now) {
        if (now == null) {
            throw new IllegalArgumentException("now 不能为空");
        }
        String kind = normalize(windowKind);
        ZonedDateTime utc = now.atZone(ZoneOffset.UTC);
        if (DAY.equals(kind)) {
            return utc.truncatedTo(ChronoUnit.DAYS).toInstant();
        }
        // MONTH：先归到当月 1 日，再截断到日（保证 00:00:00Z）
        return utc.withDayOfMonth(1).truncatedTo(ChronoUnit.DAYS).toInstant();
    }

    /**
     * 窗口终点（**下一个**窗口起点），即 `[start, end)` 的右端点。
     *
     * <p>12 月要能正确跨到次年 1 月、闰年 2 月要能到 3 月 1 日——这两条都在单测里。</p>
     */
    public static Instant end(String windowKind, Instant windowStart) {
        if (windowStart == null) {
            throw new IllegalArgumentException("windowStart 不能为空");
        }
        String kind = normalize(windowKind);
        ZonedDateTime start = windowStart.atZone(ZoneOffset.UTC);
        return DAY.equals(kind) ? start.plusDays(1).toInstant() : start.plusMonths(1).toInstant();
    }

    /**
     * 剩余次数 = `max(0, limit - used)`。
     *
     * <p>用 `max(0, …)` 而不是直接相减：`used` 可能因运维手工调整（契约 §5.4.9）
     * 暂时大于 `limit`，此时 `remaining` 必须是 0 而不是负数——负数会让调用方
     * 把"已超"算成"还有额度"。</p>
     */
    public static long remaining(long limit, long used) {
        return Math.max(0L, limit - used);
    }

    /** 本次执行是否会超限（预测，不是授权；见契约 §5.4.4 硬规则 1）。 */
    public static boolean wouldExceed(long limit, long used) {
        return used >= limit;
    }

    public static String normalize(String windowKind) {
        String kind = windowKind == null ? "" : windowKind.trim().toUpperCase(Locale.ROOT);
        if (!DAY.equals(kind) && !MONTH.equals(kind)) {
            throw new IllegalArgumentException("window_kind 只允许 DAY/MONTH，收到：" + windowKind);
        }
        return kind;
    }
}
