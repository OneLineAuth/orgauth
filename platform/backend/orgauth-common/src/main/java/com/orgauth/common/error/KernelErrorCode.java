package com.orgauth.common.error;

/**
 * 内核错误码（**非契约**，{@code TS-COM-9xxx}）。
 *
 * <p><b>为什么单独一个枚举，而不是塞进 {@link CommonErrorCode}：</b>
 * 契约 §0.3 只冻结了 15 条 P0 业务码，其中通用段只有 {@code TS-COM-1001}。
 * 但时态内核确实需要"列不可变""时态并发冲突""租户缺失"这些更细的失败原因 ——
 * 它们是给开发/运维看的，不是给用户看的。放进 9xxx 并在这里标注"非契约"，
 * 好处是：① P0 接口的响应不会出现前端不认识的业务码（命中时由 app 层映射成域码）；
 * ② 内核仍然能给出可诊断的错误，而不是一律 500 吞掉。
 *
 * <p>使用纪律：
 * <ol>
 *   <li>api 层对外返回前，必须把内核码映射成契约码（如编码重复 → {@code TS-ORG-1001}）；</li>
 *   <li>9xxx 不得出现在《P0 接口契约》里；也不得被前端硬编码；</li>
 *   <li>新增 9xxx 只需架构评审，不需要前端确认 —— 这正是它与契约码的区别。</li>
 * </ol>
 */
public enum KernelErrorCode implements ErrorCode {

    INVALID_ARGUMENT("TS-COM-9001", "参数不合法", 400),
    INVALID_TEMPORAL_QUERY("TS-COM-9002", "时态查询窗口不合法：只传 as_known_at 而不传 as_of，或 as_known_at 晚于当前时间", 400),
    INVALID_TEMPORAL_RANGE("TS-COM-9003", "时态区间不合法：valid_from 必须早于 valid_to", 400),
    TENANT_MISSING("TS-COM-9004", "缺少租户上下文，请求被拒绝（fail-closed）", 400),

    /** 组织不存在等"该租户下查不到"的情况；对外若需域语义，由 app 层映射。 */
    RESOURCE_NOT_FOUND("TS-COM-9005", "目标记录不存在或对该租户不可见", 404),

    /** 闭合 CAS 失败：同一行已被并发闭合。org 域对外会覆写成契约语义。 */
    TEMPORAL_CONFLICT("TS-COM-9006", "时态行已被并发关闭，请重试", 409),
    IMMUTABLE_COLUMN("TS-COM-9007", "列不可变：该列一旦写入即锁定，不允许随版本变更", 409),
    SYSTEM_ONLY_COLUMN("TS-COM-9008", "列仅系统可写：业务 API 不得直接修改", 409),

    /** 出现"只改业务列"的 UPDATE —— 这是编码错误，不是用户错误。 */
    IN_PLACE_UPDATE_FORBIDDEN("TS-COM-9009", "禁止原地 UPDATE 业务字段：请使用 closeAndInsert 产生新版本行", 409),

    /**
     * 变更并发冲突（契约 §5 的 TS-CNG-409）：同一部门已有进行中的变更。
     *
     * <p>为什么必须是 409 而不是 400：前端要区分"参数写错了"（用户自己能改）
     * 和"有人正在改这个部门"（要跳去处理那张单）。用 400 的话前端只能弹一句错误，
     * 给不出"去处理 change_no=xxx"的跳转。</p>
     *
     * <p><b>已废弃</b>：契约 §0.3 已改用 {@code TS-CNG-1001}（{@link ChangeErrorCode#CHANGE_CONFLICT}），本常量仅保留兼容。原待补说明：契约要求响应体带 {@code data.conflict_change_no}，
     * 而当前 {@code GlobalExceptionHandler} 把 {@code data} 当成字符串 detail，
     * 无法承载结构化字段。前端目前只能从 message 里读单号。</p>
     */
    @Deprecated(forRemoval = true)
    CHANGE_CONFLICT("TS-CNG-409", "该部门已有进行中的变更，请先处理后再提交", 409),

    /** 管理端未认证：本地 Token 缺失/过期，或网关未注入可信身份。 */
    UNAUTHORIZED("TS-COM-9010", "未认证或登录已过期", 401),

    /** 管理端角色无权执行该操作。 */
    FORBIDDEN("TS-COM-9011", "当前管理端角色无权执行该操作", 403),

    /**
     * 请求方法不被支持（如对只读接口发 POST）。
     *
     * <p>为什么不复用 400：405 是 HTTP 语义明确的"路径存在、方法不对"，
     * 集成方据此改请求方法即可，混进"参数不合法"只会让排查方向跑偏。
     * 编号从 9013 起，9012 预留给尚未实现的模块守卫（见架构基线）。</p>
     */
    METHOD_NOT_ALLOWED("TS-COM-9013", "请求方法不被支持", 405),

    /** 请求路径不存在（静态资源兜底抛出的 NoResourceFoundException）。 */
    ENDPOINT_NOT_FOUND("TS-COM-9014", "接口不存在", 404),

    /**
     * 请求体的 Content-Type 不受支持（如集成方漏设 header，客户端默认发
     * {@code application/x-www-form-urlencoded}）。
     *
     * <p><b>为什么单列 415 而不复用 400 {@code TS-COM-9001}：</b>
     * 这是"请求格式/协议"错误，不是"参数值不合法"。415 是 HTTP 语义明确的
     * "媒体类型不支持"，集成方据此只需补 {@code Content-Type: application/json}；
     * 混进 400 会和"字段校验失败"共用同一个排查入口。更关键的是：早期它落进
     * {@code Exception} 兜底分支返回 500 {@code TS-COM-1001}，把"改一个 header"
     * 误导成"服务器崩了"，干净部署验证中真实踩到过。</p>
     */
    UNSUPPORTED_MEDIA_TYPE("TS-COM-9015", "不支持的 Content-Type，请使用 application/json", 415),

    /**
     * 响应无法满足调用方 {@code Accept}（如客户端只接受 {@code application/xml}）。
     *
     * <p>与 415 对称：这是协议协商失败，不是参数错误，也不是服务端异常。
     * 必须回 406 并说明可接受的类型，而不是 500。</p>
     */
    NOT_ACCEPTABLE("TS-COM-9016", "无法生成调用方可接受的响应类型，请使用 Accept: application/json", 406),

    /**
     * 依赖（数据库/连接池）暂时不可用 → 503，可重试。
     *
     * <p>与 {@code TS-COM-1001} 的区别：这是"稍后重试可能成功"的临时故障
     * （连接池耗尽、数据库重启、连接被重置），不是代码缺陷。混成 500 会让前端
     * 把它展示成"服务内部错误"、也无法做退避重试。</p>
     */
    DEPENDENCY_UNAVAILABLE("TS-COM-9017", "数据库/依赖暂时不可用，请稍后重试", 503);

    private final String code;
    private final String message;
    private final int httpStatus;

    KernelErrorCode(String code, String message, int httpStatus) {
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
