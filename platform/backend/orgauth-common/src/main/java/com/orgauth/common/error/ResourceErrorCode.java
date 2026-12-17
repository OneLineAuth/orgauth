package com.orgauth.common.error;

/**
 * 资源目录错误码（TS-RES 段）。
 *
 * <p>E3 资源/动作在线注册引入的两类可预期冲突：编码重复、资源仍被生效中的角色权限引用。
 * 两者都是 409 而不是 400 —— 请求本身合法，失败原因是"当前状态不允许"，
 * 前端应提示用户换编码或先回收授权，而不是让用户改表单格式。</p>
 *
 * <p>"资源不存在"这类 404 不在本段内，由 {@link KernelErrorCode#RESOURCE_NOT_FOUND} 承担；
 * 命名/字段校验失败由 {@link KernelErrorCode#INVALID_ARGUMENT} 承担。</p>
 */
public enum ResourceErrorCode implements ErrorCode {

    /** data: {@code {conflict_field, existing_code}} */
    RESOURCE_CODE_DUPLICATE("TS-RES-1001", "资源或动作编码已存在", 409),

    /** data: {@code {role_permission_count}} */
    RESOURCE_IN_USE("TS-RES-1002", "资源仍被生效中的角色权限引用，不可停用", 409);

    private final String code;
    private final String message;
    private final int httpStatus;

    ResourceErrorCode(String code, String message, int httpStatus) {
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
