package com.orgauth.common.api;

import com.orgauth.common.error.ErrorCode;
import org.slf4j.MDC;

/**
 * 统一响应信封 —— 逐字段对齐《P0 接口契约 v1.0》§0.1：
 * {@code { "code": "OK", "message": "success", "data": ..., "trace_id": "..." }}。
 *
 * <p>为什么成功码是字符串 "OK" 而不是 0：
 * 契约里失败码是 {@code TS-ORG-1001} 这种字符串，若成功码用数字 0，前端做的
 * {@code res.code === 'OK'} 与 {@code res.code === 0} 会分裂成两套判断。
 * 全字符串、成功固定 "OK"，前端只需一个判断。
 *
 * <p>为什么没有 timestamp 字段：契约只冻结了这四个字段。多出来的字段前端不会用，
 * 却会让"契约与实现不一致"在 G8 门禁里长期告警。时间信息看 trace 或响应头。
 *
 * <p>为什么 traceId 直接叫 traceId：序列化由全局 {@code spring.jackson.property-naming-strategy=SNAKE_CASE}
 * 统一转成 trace_id。字段名只在契约文档里出现一次，代码里不重复写 @JsonProperty。
 */
public record ApiResponse<T>(
        String code,
        String message,
        T data,
        String traceId
) {

    public static final String SUCCESS_CODE = "OK";
    public static final String SUCCESS_MESSAGE = "success";

    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(SUCCESS_CODE, SUCCESS_MESSAGE, data, currentTraceId());
    }

    public static ApiResponse<Void> ok() {
        return new ApiResponse<>(SUCCESS_CODE, SUCCESS_MESSAGE, null, currentTraceId());
    }

    public static <T> ApiResponse<T> fail(ErrorCode errorCode) {
        return fail(errorCode, errorCode.message());
    }

    public static <T> ApiResponse<T> fail(ErrorCode errorCode, String message) {
        return new ApiResponse<>(errorCode.code(), message, null, currentTraceId());
    }

    /**
     * 带载荷的失败响应。
     *
     * <p>契约 §5 要求 409 时 {@code data} 里带 {@code { conflict_change_no, status, operator }}；
     * 契约 §3 要求编码冲突时带 {@code { conflict_field, existing_org_name }}。
     * 这些是<b>机器可读</b>的结构化信息，绝不能塞进 message 让前端正则解析。
     */
    public static <T> ApiResponse<T> fail(ErrorCode errorCode, String message, T data) {
        return new ApiResponse<>(errorCode.code(), message, data, currentTraceId());
    }

    /**
     * 取当前 MDC 里的 trace_id。
     *
     * <p><b>为什么方法名不叫 traceId()</b>：本类是 record，组件 {@code traceId} 已由编译器
     * 生成同名访问器 {@code traceId()}；再声明一个静态方法与之同名，
     * javac 会报「记录中的存取器方法无效」。改名是唯一正解，加注解绕不过去。
     */
    private static String currentTraceId() {
        // 由 web 层过滤器写入 MDC；本地/异步线程取不到时为 null，不编造假值
        return MDC.get("trace_id");
    }
}
