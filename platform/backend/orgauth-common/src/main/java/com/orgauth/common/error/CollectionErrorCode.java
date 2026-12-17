package com.orgauth.common.error;

/**
 * 集合型授权对象的管理面错误码（TS-COL 段，ADR-016）。
 *
 * <p><b>只用于管理接口</b>（{@code /api/v1/collections}）：判定接口 {@code /check}
 * 不新增 4xx，集合失败一律 200 DENY + reason 前缀（ADR-016 D9）。</p>
 *
 * <p>两类失败都必须给机器可读的 data：编码冲突要指到 {@code collection_code}，
 * 成员超限要给实际数量与上限——只有 message 的话，前端只能正则解析人话。</p>
 */
public enum CollectionErrorCode implements ErrorCode {

    /** data: {@code {conflict_field, existing_code}}。 */
    COLLECTION_CODE_DUPLICATE("TS-COL-1001", "集合编码已存在，请更换后再提交", 409),

    /**
     * 成员数超过硬上限（5 万）。
     *
     * <p><b>超限写入拒绝，绝不截断</b>（ADR-016 §11 P2）：截断是静默收窄，
     * 客户会以为配置已生效。data: {@code {member_count, limit}}。
     */
    COLLECTION_MEMBER_LIMIT("TS-COL-1002", "集合成员数超过硬上限，写入被拒绝", 409);

    private final String code;
    private final String message;
    private final int httpStatus;

    CollectionErrorCode(String code, String message, int httpStatus) {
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
