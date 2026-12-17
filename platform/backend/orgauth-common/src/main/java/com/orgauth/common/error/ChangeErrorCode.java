package com.orgauth.common.error;

/**
 * 变更域错误码（TS-CNG 段）—— 已由《P0 接口契约 v1.0》§0.3 登记，仅此 2 条。
 *
 * <p>{@code TS-CNG-1001} 必须带 data（{@code conflict_change_no / status / operator}）：
 * 前端用它做"去处理那个变更"的跳转；只给 message 等于让前端正则解析人话。
 *
 * <p>不要再用初版的 {@code TS-CNG-409}：那是把 HTTP 状态码借来当业务码，契约 v1.0 已废弃。
 */
public enum ChangeErrorCode implements ErrorCode {

    /** data: {@code {conflict_change_no, status, operator}} */
    CHANGE_CONFLICT("TS-CNG-1001", "该部门已有进行中的变更", 409),

    /** data: {@code {blockings[]}}；HTTP 是 422 而非 409（不是并发冲突，是规则拦截）。 */
    CHANGE_BLOCKED("TS-CNG-1002", "变更被阻断规则拦截", 422);

    private final String code;
    private final String message;
    private final int httpStatus;

    ChangeErrorCode(String code, String message, int httpStatus) {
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
