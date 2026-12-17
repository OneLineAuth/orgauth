package com.orgauth.common.error;

/**
 * 授权维度（{@code orgauth_authz.scope_dimension}）管理错误码（TS-DIM 段）。
 *
 * <p>两类失败都是"请求本身合法、当前状态不允许"，所以是 409 而不是 400：
 * <ul>
 *   <li>编码重复：{@code uk_sd_tenant_code} 是永久唯一约束，软停用不释放编码；</li>
 *   <li>停用唯一启用维度：会让租户瞬间落进"0 维"分支，维度解析语义突变，
 *       必须先启用另一个维度再停用。</li>
 * </ul>
 *
 * <p>"维度不存在"这类 404 由 {@link KernelErrorCode#RESOURCE_NOT_FOUND} 承担；
 * 编码正则不匹配、{@code view_code} 不存在/已停用这类 400 由
 * {@link KernelErrorCode#INVALID_ARGUMENT} 承担。</p>
 */
public enum DimensionErrorCode implements ErrorCode {

    /** data: {@code {conflict_field, existing_code}} */
    DIMENSION_CODE_DUPLICATE("TS-DIM-1001", "维度编码已存在，请更换后再提交", 409),

    /**
     * 停用的是当前唯一启用维度。data: {@code {dimension_code, active_dimension_count}}。
     *
     * <p>拒绝而不是"允许归零"：{@code SessionResolutionService} 对 N=0 有保留维度
     * {@code default}，对 N=1 有唯一维度回落；两者语义不同。放行这次停用等于让该租户
     * 的判定口径在没有任何显式声明的情况下跳变。</p>
     */
    DIMENSION_LAST_ACTIVE("TS-DIM-1002", "该维度是当前唯一启用维度，不可停用", 409);

    private final String code;
    private final String message;
    private final int httpStatus;

    DimensionErrorCode(String code, String message, int httpStatus) {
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
