package com.orgauth.common.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.error.CommonErrorCode;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 全局异常处理：把异常翻译成契约 §0.1 的响应信封 + 语义化 HTTP 状态码。
 *
 * <p>为什么放在 common：每个服务都要这套映射，复制 4 份必然漂移
 * （其中一份忘了 409，前端就会拿到 500）。这是跨域横切，不是业务。
 * 三个服务（org / assign / authz）通过 {@code OrgAuthCommonAutoConfiguration} 共用
 * 这一个 bean，因此这里改一次即全服务生效；若哪个服务另建了
 * {@code @RestControllerAdvice}，它会覆盖本 bean，必须同步补映射。
 *
 * <p><b>为什么 409 要把 data 带出去：</b>
 * BizException 里可能挂着 {@code ChangeConflictData} / {@code OrgConflictData}。
 * 契约明确要求前端用 conflict_change_no 做跳转，用 conflict_field 做表单内联高亮 ——
 * 只给 message 等于让前端正则解析人话，文案一改就崩。
 *
 * <p><b>为什么参数类错误必须显式映射：</b>
 * {@code MissingServletRequestParameterException} / {@code MethodArgumentTypeMismatchException}
 * 是 Spring MVC 在进入 Controller 之前抛出的，早期落到了 {@code Exception} 兜底分支，
 * 表现为"漏传一个参数 → 500 未预期异常"。集成方会误判服务器故障并重试，
 * 真正的 bug 也被"未预期异常"刷掉。现在统一回 400 并指明缺哪个参数 / 哪个参数类型不对。
 *
 * <p><b>为什么 415 / 406 / 请求体解析失败也必须显式映射：</b>
 * 它们同样是 Spring MVC 在进 Controller 之前抛的（{@code HttpMediaTypeNotSupportedException} /
 * {@code HttpMediaTypeNotAcceptableException} / {@code HttpMessageNotReadableException}），
 * 早期一律落进兜底 → 500 {@code TS-COM-1001}。集成方最常犯的第一个错就是 POST 漏设
 * {@code Content-Type: application/json}（客户端默认发 form-urlencoded），拿到 500 会
 * 误判"服务器崩了"——干净部署验证中真实踩到。现在分别回 415（附 {@code data.supported}）、
 * 406、400，并在 message 里给出"改哪里"。
 *
 * <p>未知异常单独处理并打 error 日志：BizException 是"可预期失败"，不该污染 error 日志；
 * 真正的 bug 必须显式落 error 级，否则告警会失灵。任何分支都不把堆栈返回给调用方，
 * {@code trace_id} 由 {@link ApiResponse} 统一附带。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * 字段名 → 用户能看懂的标签。未登记字段直接显示原字段名，不编造含义。
     * 新增表单字段时在这里补一行即可，handler 的文案格式保持不变。
     */
    private static final Map<String, String> FIELD_LABELS = Map.ofEntries(
            Map.entry("viewCode", "视图编码 view_code"),
            Map.entry("view_code", "视图编码 view_code"),
            Map.entry("viewName", "视图名称 view_name"),
            Map.entry("orgCode", "部门编码 org_code"),
            Map.entry("orgName", "部门名称 org_name"),
            Map.entry("orgNature", "部门类型 org_nature"),
            Map.entry("parentId", "上级部门 parent_id"),
            Map.entry("effectDate", "生效日期 effect_date"),
            Map.entry("roleCode", "角色编码 role_code"),
            Map.entry("roleName", "角色名称 role_name"),
            Map.entry("carrierType", "载体类型 carrier_type"),
            Map.entry("carrierId", "载体标识 carrier_id"));

    @ExceptionHandler(BizException.class)
    public ResponseEntity<ApiResponse<Object>> handleBiz(BizException ex) {
        log.warn("业务异常 code={} detail={}", ex.getCode(), ex.getDetail());
        // BizException.getMessage() 返回的是 errorCode 的通用文案（父类构造传的），
        // 真正有信息量的是 detail —— 它由领域代码撰写、面向使用方（如"该节点在该视图下已有父节点"）。
        // 早期实现只回 message，结果是所有业务异常都退化成"参数不合法"，
        // 排查时既看不到原因也看不到怎么修（2026-11-06 实测发现）。
        // 只对 BizException 暴露 detail：未预期异常的堆栈仍不外泄（见 handleUnknown）。
        String message = (ex.getDetail() == null || ex.getDetail().isBlank())
                ? ex.getMessage()
                : ex.getDetail();
        return ResponseEntity.status(ex.getHttpStatus())
                .body(ApiResponse.fail(ex.getErrorCode(), message, ex.getData()));
    }

    /**
     * 缺必传查询参数（{@code @RequestParam(required = true)} 未传）。
     *
     * <p>{@code data.missing_fields} 是机器可读的字段清单，前端/集成方据此直接提示
     * "缺 view_code"，不必解析中文 message。</p>
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiResponse<Object>> handleMissingParameter(MissingServletRequestParameterException ex) {
        String name = ex.getParameterName();
        log.warn("缺少必传参数 name={} type={}", name, ex.getParameterType());
        return ResponseEntity.status(KernelErrorCode.INVALID_ARGUMENT.httpStatus())
                .body(ApiResponse.fail(KernelErrorCode.INVALID_ARGUMENT,
                        "缺少必传参数：" + name,
                        Map.of("missing_fields", List.of(name))));
    }

    /**
     * 参数类型转换失败（如 {@code as_of=abc} 转 Instant/int）。
     *
     * <p>message 同时给出参数名、期望类型与实际值：只说"参数不合法"等于让调用方逐个猜。
     * 注意实际值会回显 —— 它来自请求本身，不是服务端内部信息，不构成泄露。</p>
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Object>> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        Class<?> requiredType = ex.getRequiredType();
        String expected = (requiredType == null) ? "合法值" : requiredType.getSimpleName();
        String actual = (ex.getValue() == null) ? "null" : String.valueOf(ex.getValue());
        log.warn("参数类型不匹配 name={} expected={} actual={}", ex.getName(), expected, actual);
        return ResponseEntity.status(KernelErrorCode.INVALID_ARGUMENT.httpStatus())
                .body(ApiResponse.fail(KernelErrorCode.INVALID_ARGUMENT,
                        "参数 \"" + ex.getName() + "\" 类型不合法：期望 " + expected + "，实际 \"" + actual + "\"",
                        Map.of("invalid_fields", List.of(ex.getName()))));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Object>> handleInvalidBody(MethodArgumentNotValidException ex) {
        List<FieldError> errors = ex.getBindingResult().getFieldErrors();
        List<String> fields = errors.stream()
                .map(FieldError::getField)
                .distinct()
                .toList();
        String detail = errors.stream()
                .map(GlobalExceptionHandler::describeFieldError)
                .distinct()
                .collect(Collectors.joining("；"));
        log.warn("请求体校验失败 fields={}", fields);
        return ResponseEntity.status(KernelErrorCode.INVALID_ARGUMENT.httpStatus())
                .body(ApiResponse.fail(KernelErrorCode.INVALID_ARGUMENT, "字段不合法：" + detail,
                        Map.of("invalid_fields", fields)));
    }

    /**
     * 把一条字段校验错误翻译成可行动的中文。
     *
     * <p>早期只回字段名（如 {@code 字段不合法：viewCode}），用户看不出"当前值哪里不对、
     * 应该改成什么"，只能猜。这里固定带上<b>字段中文名 + 当前值 + 期望格式</b>：
     * 格式要求由 DTO 的 {@code message} 提供（例如 view_code 的 `^[A-Z][A-Z0-9_]*$`），
     * 当前值来自请求本身，不泄露服务端信息。</p>
     */
    private static String describeFieldError(FieldError error) {
        String field = error.getField();
        String label = FIELD_LABELS.getOrDefault(field, field);
        Object rejected = error.getRejectedValue();
        String current = rejected == null ? "空" : String.valueOf(rejected);
        if (current.length() > 64) {
            current = current.substring(0, 64) + "…";
        }
        String requirement = error.getDefaultMessage();
        if (requirement == null || requirement.isBlank()) {
            return label + "（当前值「" + current + "」）";
        }
        return label + "（当前值「" + current + "」）。" + requirement;
    }

    /**
     * 查询参数绑定到对象失败（{@code @ModelAttribute}）—— 与请求体校验同等对待：400。
     *
     * <p>{@link MethodArgumentNotValidException} 是它的子类，Spring 会选更具体的处理器；
     * 这里兜住"非 @Valid 的绑定失败"这一类，避免又掉进 500。</p>
     */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<ApiResponse<Object>> handleBind(BindException ex) {
        List<FieldError> errors = ex.getBindingResult().getFieldErrors();
        List<String> fields = errors.stream()
                .map(FieldError::getField)
                .distinct()
                .toList();
        String detail = errors.stream()
                .map(GlobalExceptionHandler::describeFieldError)
                .distinct()
                .collect(Collectors.joining("；"));
        log.warn("参数绑定失败 fields={}", fields);
        return ResponseEntity.status(KernelErrorCode.INVALID_ARGUMENT.httpStatus())
                .body(ApiResponse.fail(KernelErrorCode.INVALID_ARGUMENT,
                        "字段不合法：" + detail,
                        Map.of("invalid_fields", fields)));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<Object>> handleConstraint(ConstraintViolationException ex) {
        log.warn("参数约束失败 {}", ex.getMessage());
        return ResponseEntity.status(KernelErrorCode.INVALID_ARGUMENT.httpStatus())
                .body(ApiResponse.fail(KernelErrorCode.INVALID_ARGUMENT, ex.getMessage()));
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ApiResponse<Object>> handleMissingHeader(MissingRequestHeaderException ex) {
        return ResponseEntity.status(KernelErrorCode.TENANT_MISSING.httpStatus())
                .body(ApiResponse.fail(KernelErrorCode.TENANT_MISSING, "缺少请求头：" + ex.getHeaderName()));
    }

    /**
     * 请求体媒体类型不受支持 —— 集成方第一次调接口最容易犯的错（curl/Postman 漏设 header，
     * 客户端默认发 {@code application/x-www-form-urlencoded}）。
     *
     * <p><b>为什么必须单独映射：</b>Spring MVC 在进入 Controller 之前就抛这个异常
     * （连空 body 都会：Content-Type 缺省成 {@code application/octet-stream}，Jackson 读不了），
     * 早期落进 {@link #handleUnknown} 兜底分支 → 500 "未预期异常"。集成方会以为服务器崩了，
     * 排查方向完全跑偏；正确语义是 415 + "请补 Content-Type: application/json"。</p>
     *
     * <p>{@code data.supported} 是机器可读的媒体类型清单，不让人解析中文 message。
     * 只声明 {@code application/json}（而不是把 Spring 内部的 {@code application/*+json} 全抛出来）：
     * 对外契约只有一个入口格式，给多了反而诱导调用方去试别的。</p>
     *
     * <p>显式设置响应 Content-Type：调用方可能同时发了奇怪的 Accept，
     * 不预设的话错误信封自己会再次协商失败（406），最后连 message 都拿不到。</p>
     */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiResponse<Object>> handleMediaTypeNotSupported(HttpMediaTypeNotSupportedException ex) {
        // 请求未带 Content-Type 时，Spring 会合成 application/octet-stream 再抛；
        // 对调用方来说这不是"发错了类型"，而是"根本没声明类型"，message 要这么说才可行动。
        boolean missing = ex.getContentType() == null
                || MediaType.APPLICATION_OCTET_STREAM.equalsTypeAndSubtype(ex.getContentType());
        String received = (ex.getContentType() == null) ? "未提供" : ex.getContentType().toString();
        log.warn("不支持的 Content-Type received={}", received);
        String message = missing
                ? "请求未提供 Content-Type（或使用了 application/octet-stream），"
                        + "请使用 Content-Type: application/json 发送 JSON 请求体"
                : "不支持的 Content-Type：" + received
                        + "，请使用 Content-Type: application/json 发送 JSON 请求体";
        return ResponseEntity.status(KernelErrorCode.UNSUPPORTED_MEDIA_TYPE.httpStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.fail(KernelErrorCode.UNSUPPORTED_MEDIA_TYPE, message,
                        Map.of("supported", List.of(MediaType.APPLICATION_JSON_VALUE),
                                "received", received)));
    }

    /**
     * 响应无法满足调用方的 {@code Accept} → 406。
     *
     * <p>同样是协议协商失败，不是服务端异常：会 500 的话，客户端只是想要 XML 却被告知
     * "服务器内部错误"，无从得知该改 Accept。显式设置 JSON 响应头，保证这条诊断本身
     * 不会被二次协商吞掉。</p>
     */
    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<ApiResponse<Object>> handleMediaTypeNotAcceptable(HttpMediaTypeNotAcceptableException ex) {
        String producible = ex.getSupportedMediaTypes().stream()
                .map(MediaType::toString)
                .collect(Collectors.joining(", "));
        log.warn("响应类型不可接受 producible={}", producible);
        return ResponseEntity.status(KernelErrorCode.NOT_ACCEPTABLE.httpStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.fail(KernelErrorCode.NOT_ACCEPTABLE,
                        "无法生成调用方可接受的响应类型，本接口统一返回 application/json，"
                                + "请设置 Accept: application/json",
                        Map.of("acceptable", List.of(MediaType.APPLICATION_JSON_VALUE))));
    }

    /**
     * 请求体读不出来：JSON 语法错、字段类型不匹配、必填 body 缺失。
     *
     * <p>这些都是"调用方请求写错了"，必须是 400 而不是 500，而且要指出是哪个字段/哪一处
     * 解析失败 —— 只说"请求不合法"等于让人猜。错误码复用 {@code TS-COM-9001}
     * （参数不合法）：它已是本平台"请求形状错误"的统一入口码，前端/集成方只认这一个；
     * 415/406 才另开 9015/9016，因为那两条是 HTTP 协议语义、不是参数问题。</p>
     *
     * <p>只回显请求自身的字段名/值/解析原因，异常类名与堆栈不外泄。</p>
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Object>> handleUnreadableBody(HttpMessageNotReadableException ex) {
        Throwable cause = ex.getCause();

        if (cause instanceof InvalidFormatException invalid && !invalid.getPath().isEmpty()) {
            String field = fieldPath(invalid);
            Class<?> targetType = invalid.getTargetType();
            String expected = (targetType == null) ? "合法值" : targetType.getSimpleName();
            String actual = String.valueOf(invalid.getValue());
            log.warn("请求体字段类型不匹配 field={} expected={} actual={}", field, expected, actual);
            return badRequest("请求体解析失败：字段 \"" + field + "\" 期望 " + expected
                    + "，实际 \"" + actual + "\"", field);
        }

        if (cause instanceof MismatchedInputException mismatched && !mismatched.getPath().isEmpty()) {
            String field = fieldPath(mismatched);
            log.warn("请求体字段缺失或类型不匹配 field={}", field);
            return badRequest("请求体解析失败：字段 \"" + field + "\" 缺失或类型不匹配", field);
        }

        if (ex.getMessage() != null && ex.getMessage().contains("Required request body is missing")) {
            log.warn("缺少请求体");
            return badRequest("请求体不能为空：该接口要求 JSON 请求体", null);
        }

        // Jackson 的 getOriginalMessage() 不含 [Source: ...] 这类内部定位信息；
        // 兜底时才退回异常 message，并压成单行、截断长度。
        String reason = (cause instanceof JsonProcessingException jsonEx)
                ? jsonEx.getOriginalMessage()
                : (cause == null ? ex.getMessage() : cause.getMessage());
        log.warn("请求体解析失败 reason={}", reason);
        return badRequest("请求体不是合法 JSON：" + oneLine(reason) + "，请检查 JSON 语法后重试", null);
    }

    private static ResponseEntity<ApiResponse<Object>> badRequest(String message, String invalidField) {
        Object data = (invalidField == null) ? null : Map.of("invalid_fields", List.of(invalidField));
        return ResponseEntity.status(KernelErrorCode.INVALID_ARGUMENT.httpStatus())
                .body(ApiResponse.fail(KernelErrorCode.INVALID_ARGUMENT, message, data));
    }

    /** 把 Jackson 的字段路径拼成 {@code a.b[0].c}，供 message 与 data.invalid_fields 共用。 */
    private static String fieldPath(JsonMappingException ex) {
        StringBuilder path = new StringBuilder();
        for (JsonMappingException.Reference ref : ex.getPath()) {
            if (ref.getFieldName() != null) {
                if (!path.isEmpty()) {
                    path.append('.');
                }
                path.append(ref.getFieldName());
            } else if (ref.getIndex() >= 0) {
                path.append('[').append(ref.getIndex()).append(']');
            }
        }
        return path.toString();
    }

    private static String oneLine(String raw) {
        if (raw == null || raw.isBlank()) {
            return "无法解析（原因未知）";
        }
        String singleLine = raw.replaceAll("\\s+", " ").trim();
        return (singleLine.length() <= 240) ? singleLine : singleLine.substring(0, 240) + "…";
    }

    /** 路径存在但 HTTP 方法不对（如对只读接口发 POST）→ 405，不是 500。 */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Object>> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        String supported = (ex.getSupportedHttpMethods() == null)
                ? "未知"
                : ex.getSupportedHttpMethods().stream().map(HttpMethod::name).collect(Collectors.joining(", "));
        log.warn("请求方法不支持 method={} supported={}", ex.getMethod(), supported);
        return ResponseEntity.status(KernelErrorCode.METHOD_NOT_ALLOWED.httpStatus())
                .body(ApiResponse.fail(KernelErrorCode.METHOD_NOT_ALLOWED,
                        "请求方法不被支持：" + ex.getMethod() + "，支持：" + supported));
    }

    /** 请求路径不存在 → 404，而不是让它作为未知异常变成 500。 */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Object>> handleNoResource(NoResourceFoundException ex) {
        log.warn("接口不存在 path={}", ex.getResourcePath());
        return ResponseEntity.status(KernelErrorCode.ENDPOINT_NOT_FOUND.httpStatus())
                .body(ApiResponse.fail(KernelErrorCode.ENDPOINT_NOT_FOUND,
                        "接口不存在：" + ex.getResourcePath()));
    }

    /**
     * 未知异常：稳定错误码 + <b>中性人话</b> + trace_id，**绝不回显原始异常信息**。
     *
     * <p>安全边界（2026-11-19 裁决）：未知异常的 message 里可能含 SQL 片段、表名、
     * 文件路径、内部类名或口令，回显给调用方就是信息泄露。因此这里只说
     * "服务处理失败，请稍后重试或联系管理员"，把可诊断信息全部留在服务端 error 日志，
     * 用 trace_id 对账。</p>
     *
     * <p>那"用户看不出原因"怎么办：靠<b>分类映射</b>而不是回显——
     * 参数校验 / 媒体类型 / 方法不支持 / 路径不存在 / 业务异常 {@link BizException}
     * 都已在上面各自映射成明确中文原因；只有真正未预期的异常才走这里的中性文案。
     * 某个具体失败需要可读原因时，应在业务层抛 {@code BizException} 并带明确文案。</p>
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Object>> handleUnknown(Exception ex) {
        // 完整堆栈只进服务端日志；响应体里不带异常类名、message 或堆栈
        log.error("未预期异常", ex);
        return ResponseEntity.status(CommonErrorCode.INTERNAL_ERROR.httpStatus())
                .body(ApiResponse.fail(CommonErrorCode.INTERNAL_ERROR,
                        "服务处理失败，请稍后重试或联系管理员（请提供 trace_id 以便定位）",
                        Map.of("retriable", true)));
    }

    /**
     * 数据库/缓存等依赖不可用 → 503 且可重试，而不是 500 {@code TS-COM-1001}。
     *
     * <p>连接池耗尽、数据库重启、连接被重置都会抛 {@code DataAccessException}。
     * 对调用方来说这是"稍后重试可能成功"的临时故障，与"代码缺陷"必须区分：
     * 一律 500 会让前端展示成"服务内部错误"并触发告警风暴，也没法做退避重试。</p>
     *
     * <p>同样遵守安全边界：根因（可能是 SQL/连接串细节）只写服务端日志，响应只给中性文案。</p>
     */
    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    public ResponseEntity<ApiResponse<Object>> handleDataAccess(org.springframework.dao.DataAccessException ex) {
        log.error("数据访问异常", ex);
        return ResponseEntity.status(KernelErrorCode.DEPENDENCY_UNAVAILABLE.httpStatus())
                .body(ApiResponse.fail(KernelErrorCode.DEPENDENCY_UNAVAILABLE,
                        "数据库暂时不可用，请稍后重试；持续失败请把 trace_id 报给运维",
                        Map.of("retriable", true)));
    }
}
