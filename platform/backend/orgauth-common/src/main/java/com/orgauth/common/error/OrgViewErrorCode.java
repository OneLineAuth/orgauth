package com.orgauth.common.error;

/**
 * 架构视图管理端错误码（TS-ORG-1006 / 1007）。
 *
 * <p>这两个码只用于 {@code /api/v1/org-views} 管理接口，不属于《P0 接口契约》§0.3
 * 冻结的 5 条组织域业务码；沿用 TS-ORG 段是为了让前端按域聚合提示，而不是再开一段。</p>
 */
public enum OrgViewErrorCode implements ErrorCode {

    VIEW_CODE_DUPLICATE("TS-ORG-1006", "视图编码已存在，请更换后再提交", 409),

    VIEW_HAS_NODES("TS-ORG-1007", "该视图下仍有组织节点，停用会让组织树变空", 409);

    private final String code;
    private final String message;
    private final int httpStatus;

    OrgViewErrorCode(String code, String message, int httpStatus) {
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
