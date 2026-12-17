package com.orgauth.common.error;

/**
 * 角色管理错误码（TS-ROLE 段）。
 *
 * <p>停用角色被未闭合的分配关系阻断、角色编码重复，都是可预期的业务失败
 * （不是参数写错），因此用 409 而不是 400：前端要提示"先回收这些分配"或
 * "换一个编码"，而不是让用户改表单格式。</p>
 *
 * <p>"角色不存在"这类 404 不在本段内，由 {@link KernelErrorCode#RESOURCE_NOT_FOUND} 承担。</p>
 */
public enum RoleErrorCode implements ErrorCode {

    /** data: {@code {assignment_count}} */
    ROLE_HAS_ASSIGNMENTS("TS-ROLE-1001", "角色仍存在未闭合的分配关系，不可停用", 409),

    /**
     * 编码重复（含已停用角色占用的编码）。
     *
     * <p>唯一约束 {@code uk_role (tenant_id, role_code)} 是永久约束，软删不释放编码——
     * 否则历史审计里的角色编码会指向另一个含义。data: {@code {conflict_field, existing_code}}。
     */
    ROLE_CODE_DUPLICATE("TS-ROLE-1002", "角色编码已存在，请更换后再提交", 409),

    /**
     * 岗位在岗人数达到二次确认阈值，但请求没有带 {@code confirmed=true}。
     *
     * <p>data: {@code {in_post_count, confirm_threshold}}。这是"操作影响面大、必须
     * 先看预览再落库"的显式闸门，不是参数写错；前端应在弹窗中展示三数并要求勾选/确认。</p>
     */
    POSITION_ASSIGNMENT_CONFIRMATION_REQUIRED("TS-ROLE-1003",
            "岗位在岗人数较多，分配角色前必须二次确认", 409);

    private final String code;
    private final String message;
    private final int httpStatus;

    RoleErrorCode(String code, String message, int httpStatus) {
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
