package com.orgauth.common.error;

/**
 * 通用错误码（TS-COM 段）—— 只保留契约 §0.3 冻结的那一条。
 *
 * <p><b>为什么这里只有一个常量：</b>
 * 契约 §0.3 的 P0 错误码表是"首批冻结，后端实现时不得自创"，通用段只冻结了
 * {@code TS-COM-1001}（未预期异常）。参数校验、时态窗口、租户缺失这些"框架/内核级"失败
 * 不属于对外业务语义，放在 {@link KernelErrorCode} 里并显式标注"非契约"，
 * 避免 P0 接口的报错里冒出前端不认识的码。
 *
 * <p>新增任何对外错误码，必须先在《P0 接口契约》§0.3 登记，再回来加常量 —— 顺序反了就是自创契约。
 */
public enum CommonErrorCode implements ErrorCode {

    /** 未预期异常：不暴露内部细节，只回 trace_id 供对账。 */
    INTERNAL_ERROR("TS-COM-1001", "未预期异常", 500);

    private final String code;
    private final String message;
    private final int httpStatus;

    CommonErrorCode(String code, String message, int httpStatus) {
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
