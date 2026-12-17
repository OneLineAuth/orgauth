package com.orgauth.common.error;

/**
 * license / 试用授权错误码（{@code TS-LIC-*}）。
 *
 * <p>与业务契约码分开：license 是部署级商业约束，不是 org/authz 的业务语义。
 * 前端只需要按 {@code TS-LIC-2003/2004/2005} 显示不同引导（续期/导入/加席位），
 * 其余细节看 {@code GET /api/v1/license/status} 的 {@code message}。</p>
 */
public enum LicenseErrorCode implements ErrorCode {

    INVALID_ARGUMENT("TS-LIC-1001", "license 参数不合法", 400),
    NOT_ENABLED("TS-LIC-1002", "license 机制未启用", 400),

    MISSING("TS-LIC-2001", "未找到 license 文件，当前为只读模式", 403),
    SIGNATURE_INVALID("TS-LIC-2002", "license 签名校验失败（文件可能被篡改）", 403),
    GRACE("TS-LIC-2003", "license 已到期，当前处于宽限期（只读）", 403),
    EXPIRED("TS-LIC-2004", "license 已到期且超过宽限期，业务接口已拒绝服务", 403),
    USER_LIMIT("TS-LIC-2005", "授权用户数已达上限，新登录被拒绝", 403),
    FEATURE_DENIED("TS-LIC-2006", "当前 license 未包含该功能", 403),
    MACHINE_MISMATCH("TS-LIC-2007", "机器指纹与 license 绑定不匹配", 403),
    CLOCK_ROLLBACK("TS-LIC-2008", "检测到系统时钟回拨，已按最近可信时间计算到期", 200);

    private final String code;
    private final String message;
    private final int httpStatus;

    LicenseErrorCode(String code, String message, int httpStatus) {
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
