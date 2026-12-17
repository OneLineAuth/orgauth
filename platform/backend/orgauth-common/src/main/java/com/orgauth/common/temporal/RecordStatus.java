package com.orgauth.common.temporal;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;

import java.time.Instant;

/**
 * 记录状态：时态行在"业务时间 + 认识时间"上的可见性标记。
 *
 * <p>它不是业务字段。冻结包 §3.1 明确：record_status 只允许"计划态翻转 Job"和"变更执行器"写入，
 * 控制台 API 不得暴露。因此 {@link com.orgauth.common.temporal.TemporalWriteGuard}
 * 把它归入 system-only 列，业务 actor 改它会直接 409。
 */
public enum RecordStatus {

    /** 已录入但还没到生效时点（valid_from > now）。 */
    PLANNED,

    /** 当前生效。 */
    ACTIVE,

    /** 已被后继版本取代（无论是业务时间被切分，还是认识时间被纠正）。 */
    SUPERSEDED;

    /**
     * 按生效时点推导状态。
     *
     * <p>为什么由系统推导而不是让调用方传：状态是时间轴的函数，让调用方传等于允许"未来的记录标 ACTIVE"，
     * 这类脏数据一旦落库，as_of 查询会同时命中两条 ACTIVE 行，破坏冻结包 §8.3 的 A3 断言。
     */
    public static RecordStatus resolve(Instant effectiveFrom, Instant now) {
        if (effectiveFrom == null) {
            throw new BizException(KernelErrorCode.INVALID_TEMPORAL_RANGE, "effectiveFrom 不能为空");
        }
        return effectiveFrom.isAfter(now) ? PLANNED : ACTIVE;
    }

    public boolean isTerminal() {
        return this == SUPERSEDED;
    }
}
