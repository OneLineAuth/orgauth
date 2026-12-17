package com.orgauth.common.error;

/**
 * 身份映射管理错误码（TS-IDL 段）。
 */
public enum IdentityLinkErrorCode implements ErrorCode {

    /** 同一 (issuer, external_username) 已绑定到另一个主体。 */
    DUPLICATE_MAPPING("TS-IDL-1001", "该外部账号已绑定到另一个主体", 409);

    private final String code;
    private final String message;
    private final int httpStatus;

    IdentityLinkErrorCode(String code, String message, int httpStatus) {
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
