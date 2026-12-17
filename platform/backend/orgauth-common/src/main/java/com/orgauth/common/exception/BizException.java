package com.orgauth.common.exception;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.error.ErrorCode;

/**
 * 业务异常：唯一允许"带着错误码向上抛"的异常类型。
 *
 * <p>为什么不用一堆 NotFoundException / ConflictException 子类：
 * 错误码本身已经是机器可读的分类，再叠加异常继承树会出现"一个 404 有 7 种类型"，
 * api 层要写 7 个 catch 分支。统一成 BizException + ErrorCode，全局处理器只有一个分支。
 *
 * <p><b>为什么带 data 载荷：</b>
 * 契约 §5 的 409 必须在响应体 data 里给 {@code conflict_change_no} 让前端做跳转；
 * 契约 §3 的编码冲突要给 {@code existing_org_name}。
 * 这类信息既不属于 message（人话），也不该被日志吞掉，只能随异常一起上抛，
 * 由全局处理器放进 {@code ApiResponse.data}。
 *
 * <p>注意：BizException 只用于"可预期、可展示"的失败。数据库不可用、NPE 必须原样抛出。
 */
public class BizException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final ErrorCode errorCode;

    /** 追加到日志的上下文（例如具体是哪个列不可变），不进契约。 */
    private final String detail;

    /** 放进响应体 data 的结构化载荷（可空）。 */
    private final transient Object data;

    public BizException(ErrorCode errorCode) {
        this(errorCode, null, null, null);
    }

    public BizException(ErrorCode errorCode, String detail) {
        this(errorCode, detail, null, null);
    }

    public BizException(ErrorCode errorCode, String detail, Object data) {
        this(errorCode, detail, data, null);
    }

    public BizException(ErrorCode errorCode, String detail, Throwable cause) {
        this(errorCode, detail, null, cause);
    }

    public BizException(ErrorCode errorCode, String detail, Object data, Throwable cause) {
        super(errorCode.message(), cause);
        this.errorCode = errorCode;
        this.detail = detail;
        this.data = data;
    }

    public static BizException of(ErrorCode errorCode) {
        return new BizException(errorCode);
    }

    public static BizException of(ErrorCode errorCode, String detail) {
        return new BizException(errorCode, detail);
    }

    /** 带结构化响应载荷的业务异常（如 409 的 conflict_change_no）。 */
    public static BizException withData(ErrorCode errorCode, String detail, Object data) {
        return new BizException(errorCode, detail, data);
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }

    public String getCode() {
        return errorCode.code();
    }

    public int getHttpStatus() {
        return errorCode.httpStatus();
    }

    public String getDetail() {
        return detail;
    }

    public Object getData() {
        return data;
    }

    /**
     * 日志用完整描述。
     *
     * <p>注意：{@link #getDetail()} 现在也会作为响应 message 返回给调用方
     * （由 GlobalExceptionHandler 决定），因为 detail 是领域代码撰写的、面向使用方的说明，
     * 不是内部堆栈。若要写"只给自己看"的信息，请放进日志而不是 detail。</p>
     */
    public String describe() {
        return detail == null || detail.isBlank()
                ? errorCode.code() + " " + errorCode.message()
                : errorCode.code() + " " + errorCode.message() + " (" + detail + ")";
    }

    /** 供基础设施层把"受影响行数为 0"翻译成冲突异常。 */
    public static BizException inPlaceUpdateForbidden(String table, String column) {
        return new BizException(KernelErrorCode.IN_PLACE_UPDATE_FORBIDDEN, table + "." + column);
    }
}
