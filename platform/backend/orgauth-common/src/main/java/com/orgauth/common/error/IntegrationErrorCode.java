package com.orgauth.common.error;

/**
 * 集成错误码（TS-INT 段）—— 已由《P0 接口契约 v1.0》§0.3 登记，1 条。
 *
 * <p>NC 侧拒绝必须是 502（上游故障）而不是 400：调用方看到 4xx 会以为是自己请求参数错了，
 * 从而不断修改重试；看到 502 才知道是下游系统问题，应走告警而不是改参数。
 * data 里必须透传 NC 自己的错误码，否则排障要两边对日志。
 */
public enum IntegrationErrorCode implements ErrorCode {

    /** data: {@code {nc_error_code, nc_message}} */
    NC_REJECTED("TS-INT-1001", "NC 侧拒绝", 502);

    private final String code;
    private final String message;
    private final int httpStatus;

    IntegrationErrorCode(String code, String message, int httpStatus) {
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
