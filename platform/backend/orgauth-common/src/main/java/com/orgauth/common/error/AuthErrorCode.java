package com.orgauth.common.error;

/**
 * 认证错误码（TS-AUTH 段）—— 契约 §0.3 冻结，2 条。
 *
 * <p>为什么与 TS-AUTHZ 分开：
 * {@code TS-AUTH-*} 是"你是谁"（登录/令牌/按键），{@code TS-AUTHZ-*} 是"你能做什么"（判定引擎）。
 * 两者混在一个段里，前端就无法用 401/403 自动分流（401 跳 SSO、403 去无权限页）。
 */
public enum AuthErrorCode implements ErrorCode {

    NOT_AUTHENTICATED("TS-AUTH-1001", "未登录或令牌已过期", 401),

    /** data: {@code {required_permission}} */
    FORBIDDEN("TS-AUTH-1002", "已登录但无该操作权限", 403);

    private final String code;
    private final String message;
    private final int httpStatus;

    AuthErrorCode(String code, String message, int httpStatus) {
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
