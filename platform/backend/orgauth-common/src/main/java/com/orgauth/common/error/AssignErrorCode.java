package com.orgauth.common.error;

/**
 * 任职域错误码（TS-ASG 段）—— 契约 §0.3 冻结，2 条。
 *
 * <p>两条都来自数据库级约束（X01 主职排他 / 汇报成环），因此错误信息必须带
 * <b>可定位的冲突详情</b>：只说"冲突"而不给冲突区间与部门名，HR 无法处理。
 */
public enum AssignErrorCode implements ErrorCode {

    /** data: {@code {conflict_from, conflict_to, conflict_org_name}} */
    PRIMARY_ASSIGNMENT_CONFLICT("TS-ASG-1001", "同一时段已有主任职", 409),

    /** data: {@code {cycle_path}} */
    REPORTING_CYCLE("TS-ASG-1002", "汇报关系成环", 422);

    private final String code;
    private final String message;
    private final int httpStatus;

    AssignErrorCode(String code, String message, int httpStatus) {
        this.code = code;
        this.message = message;
        this.httpStatus = httpStatus;
    }

    @Override
    public String code() {
        return code;
    }

    @Override
    public String message() {
        return message;
    }

    @Override
    public int httpStatus() {
        return httpStatus;
    }
}
