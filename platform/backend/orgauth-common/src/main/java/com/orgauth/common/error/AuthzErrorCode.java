package com.orgauth.common.error;

/**
 * 鉴权引擎错误码（TS-AUTHZ 段）—— 契约 v2.0 §7（本文件即登记依据）。
 *
 * <p><b>为什么 {@code TS-AUTHZ-1002} 的 HTTP 是 200：</b>
 * "判定为 DENY"不是错误，是正常业务结论（{@code decision=DENY}）。
 * 它出现在码表里只为统一 reason 与前端埋点的枚举值 —— 绝不能真的当失败抛出去，
 * 否则调用方会把"没有权限"当成"引擎故障"重试，形成雪崩。
 *
 * <p><b>1005/1006 为什么必须是错误而不是 200 DENY：</b>
 * 它们表示"问错了身份"，引擎根本没有开始判定。若降级成 DENY，调用方无法区分
 * "没权限"与"请求缺陷"，更糟的是实现层容易顺手回落到主职/当前任职——这正是
 * 契约 v2.0 §2 P3 与不变式 I4 明令禁止的。故一律 4xx，拒绝且不回落。
 */
public enum AuthzErrorCode implements ErrorCode {

    /** data: {@code {missing_fields}} */
    CONTEXT_INCOMPLETE("TS-AUTHZ-1001", "鉴权上下文缺失（Fail-closed）", 400),

    /** data: {@code {reason}}；HTTP 200，不是错误。 */
    DECISION_DENY("TS-AUTHZ-1002", "判定为 DENY", 200),

    /**
     * 未显式指定任职，且该时点有效任职为 0 条或 ≥2 条。
     * data: {@code {candidate_count, candidate_assignment_ids, resolution}}，resolution ∈ NONE/MULTIPLE。
     */
    SUBJECT_UNRESOLVED("TS-AUTHZ-1005", "无法唯一确定任职会话（0 条或 ≥2 条有效任职）", 400),

    /**
     * 显式 {@code subject.acting_assignment_id} 不存在 / 非本人 / 该时点不在职。
     * data: {@code {acting_assignment_id, resolution}}，resolution ∈ NOT_FOUND/NOT_OWNED/NOT_ACTIVE。
     */
    ACTING_ASSIGNMENT_INVALID("TS-AUTHZ-1006", "指定的任职会话不可用（不存在/非本人/该时点不在职）", 403),

    /** 多维度租户未显式指定 {@code context.dimension}。data: {@code {enabled_dimensions}}。 */
    DIMENSION_REQUIRED("TS-AUTHZ-1007", "多维度租户必须显式指定 context.dimension", 400),

    /** 维度未知 / 已停用 / 不适用于租户。data: {@code {dimension}}。 */
    DIMENSION_UNKNOWN("TS-AUTHZ-1008", "维度未知或未启用", 400);

    private final String code;
    private final String message;
    private final int httpStatus;

    AuthzErrorCode(String code, String message, int httpStatus) {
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
