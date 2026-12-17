package com.orgauth.contract.change;

/**
 * 409 冲突时响应体 {@code data} 的内容（契约 §5）：
 * {@code data: { conflict_change_no, status, operator }}。
 *
 * <p><b>为什么必须单独建模而不是塞进 message 字符串</b>：
 * 前端要拿 conflict_change_no 做"去处理那个变更"的跳转。塞进人话文案里，
 * 前端就只能正则解析 —— 文案一改就崩。
 *
 * <p>错误码为 {@code TS-CNG-1001}（契约 §0.3），HTTP 409。
 * 注意不要再用初版的 {@code TS-CNG-409}：那是把 HTTP 状态码借来当业务码，契约 v1.0 已废弃。
 */
public record ChangeConflictData(
        /** 已存在的进行中变更单号，前端据此跳转 */
        String conflictChangeNo,
        /** 该冲突变更当前状态：PENDING / EXECUTING / FAILED */
        String status,
        /** 该冲突变更的发起人（展示用名称） */
        String operator
) {
}
