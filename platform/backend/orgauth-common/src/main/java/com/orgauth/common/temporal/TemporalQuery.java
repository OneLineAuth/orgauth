package com.orgauth.common.temporal;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;

import java.time.Instant;
import java.util.Objects;

/**
 * 双时态查询窗口：{@code asOf}（业务时点）+ {@code asKnownAt}（认识时点）。
 *
 * <p>为什么把两个时间做成一个值对象，而不是两个方法参数：
 * 冻结包 §8.2 的缺省规则是**组合约束**（只传 as_known_at 而不传 as_of 必须 400），
 * 两个独立参数会让每条 SQL、每个 Controller 都重复实现一遍校验，漏一处就是一次错误的历史举证。
 * 收进值对象后，校验只在构造时发生一次，下游拿到的对象一定合法 —— 这叫"让非法状态无法表示"。
 *
 * <p>{@code now} 也放进来，是为了让 SQL 谓词始终用同一个时间基准：
 * 若 current 查询里一部分条件用 DB 的 now()、一部分用应用时钟，跨时区部署时会出现
 * "同一条 SQL 里两个 now()" 的诡异结果（也是冻结包为什么坚持 TIMESTAMPTZ 的原因）。
 */
public record TemporalQuery(Instant asOf, Instant asKnownAt, Instant now) {

    public TemporalQuery {
        Objects.requireNonNull(now, "now 不能为空：必须由 ClockProvider 注入");
        if (asKnownAt != null) {
            if (asOf == null) {
                // "以 T 时刻的认知看今天"无业务意义：认知时点必须锚定在一个业务时点上才有解释
                throw new BizException(KernelErrorCode.INVALID_TEMPORAL_QUERY,
                        "只传 as_known_at 而不传 as_of 没有业务含义");
            }
            if (asKnownAt.isAfter(now)) {
                throw new BizException(KernelErrorCode.INVALID_TEMPORAL_QUERY,
                        "as_known_at 不能晚于当前时间：不允许预知未来");
            }
        }
    }

    /** 当前态：两条时间轴都取"无限远/现在"。 */
    public static TemporalQuery current(Instant now) {
        return new TemporalQuery(null, null, now);
    }

    /** 业务时点：只看 valid 轴，tx 轴取热行。 */
    public static TemporalQuery asOf(Instant asOf, Instant now) {
        return new TemporalQuery(Objects.requireNonNull(asOf, "asOf 不能为空"), null, now);
    }

    /** 审计举证：valid 轴 + 认识轴都要命中。as_known_at < as_of 是正常场景（先发生、后录入）。 */
    public static TemporalQuery asOfAsKnownAt(Instant asOf, Instant asKnownAt, Instant now) {
        return new TemporalQuery(Objects.requireNonNull(asOf, "asOf 不能为空"),
                Objects.requireNonNull(asKnownAt, "asKnownAt 不能为空"), now);
    }

    /**
     * 统一工厂：把可空的两个入参归一化成合法查询。
     * 这是 Controller 唯一应该调用的入口。
     */
    public static TemporalQuery of(Instant asOf, Instant asKnownAt, Instant now) {
        if (asOf == null && asKnownAt == null) {
            return current(now);
        }
        if (asOf != null && asKnownAt == null) {
            return asOf(asOf, now);
        }
        if (asOf != null) {
            return asOfAsKnownAt(asOf, asKnownAt, now);
        }
        // asOf == null && asKnownAt != null：交给构造器抛 400
        return new TemporalQuery(null, asKnownAt, now);
    }

    public boolean hasAsOf() {
        return asOf != null;
    }

    public boolean hasAsKnownAt() {
        return asKnownAt != null;
    }

    /** 实际用于 valid 轴比较的时点：不传 as_of 即"现在"。 */
    public Instant resolvedAsOf() {
        return asOf != null ? asOf : now;
    }
}
