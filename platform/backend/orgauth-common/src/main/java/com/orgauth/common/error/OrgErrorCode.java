package com.orgauth.common.error;

/**
 * 组织域错误码（TS-ORG 段）—— 与契约 §0.3 的 P0 错误码表 **1:1 对应**，仅此 5 条。
 *
 * <p>"编码重复(1001)"与"编码被历史组织占用(1005)"是<b>两个不同的业务错误</b>：
 * 前者是当前有活着的组织占用了该编码，后者是撤销过的组织用过、永不复用。
 * 初版把两者都写成 {@code TS-ORG-409}，前端无法区分 —— 这正是业务码与 HTTP 状态码解耦的原因。
 *
 * <p>"组织不存在"这类 404 不在契约表内，由 {@link KernelErrorCode#RESOURCE_NOT_FOUND} 承担。
 */
public enum OrgErrorCode implements ErrorCode {

    /** data: {@code {conflict_field, existing_org_name}} */
    ORG_CODE_DUPLICATED("TS-ORG-1001", "组织编码重复", 409),

    /** data: {@code {active_count}} */
    ORG_HAS_ACTIVE_ASSIGNMENTS("TS-ORG-1002", "部门下仍有在职人员，不可撤销", 422),

    /** data: {@code {child_count}} */
    ORG_HAS_CHILDREN("TS-ORG-1003", "部门下仍有子部门，不可撤销", 422),

    /** data: {@code {view_code, allowed_org_natures}} */
    ORG_VIEW_NATURE_ILLEGAL("TS-ORG-1004", "视图不允许该 org_nature 挂载", 400),

    /** data: {@code {occupied_by_org_name}} */
    ORG_CODE_OCCUPIED("TS-ORG-1005", "组织编码已被历史组织占用（永不复用）", 409),

    /** data: {@code {position_id, active_assignment_count, role_assignment_count}} */
    POSITION_HAS_ACTIVE_ASSIGNMENTS("TS-ORG-1008", "岗位下仍有在岗人员，不可停用", 409),

    /** data: {@code {position_id, active_assignment_count, role_assignment_count}} */
    POSITION_HAS_ROLE_ASSIGNMENTS("TS-ORG-1009", "岗位仍有角色授权，请先回收后再停用", 409),

    /** data: {@code {position_code}} */
    POSITION_CODE_DUPLICATED("TS-ORG-1010", "岗位编码已存在（租户内唯一、永不复用）", 409);

    private final String code;
    private final String message;
    private final int httpStatus;

    OrgErrorCode(String code, String message, int httpStatus) {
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
