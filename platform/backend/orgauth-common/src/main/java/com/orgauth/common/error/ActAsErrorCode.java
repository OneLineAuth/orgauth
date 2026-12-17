package com.orgauth.common.error;

/** 代看态（Act as）错误码。 */
public enum ActAsErrorCode implements ErrorCode {

    /** 代看态下只允许业务只读视图与判定试算，管理面一律拒绝。 */
    MANAGEMENT_FORBIDDEN("TS-ACTAS-1001", "代看态下不允许访问管理接口", 403);

    private final String code;
    private final String message;
    private final int httpStatus;

    ActAsErrorCode(String code, String message, int httpStatus) {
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
