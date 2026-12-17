package com.orgauth.contract.change;

import java.util.Map;

/**
 * 影响明细行 —— 契约 §4 的 items 元素。
 *
 * <p><b>⚠ 字段数存在两个版本，需要裁决：</b>
 * 契约 §4 的 JSON 示例有 9 个字段（含 item_id），而同段文字与前端类型写的是"8 个字段"（无 item_id）。
 * 本实现按<b>示例</b>保留 item_id：没有它，前端在"逐条勾选后提交"时无法把勾选结果回传给后端
 * （提交靠 item_id 定位行），功能上不可缺。若确认按 8 字段冻结，删掉 itemId 即可，
 * 但提交接口需要另找行标识 —— 建议保留。
 *
 * <p>{@code after_state} 用 Map 而不是 String：契约示例是 {@code {"org_name":"B部门"}} 对象，
 * 而前端类型写的是字符串 "→ B部门 / 部门负责人"。对象更利于后续 diff 展示，
 * 但**这是一处确定的不一致**，已列入待裁决。
 */
public record ChangeImpactItem(
        String itemId,
        /** ASSIGNMENT / REPORTING / ROLE / SCOPE_POLICY / POSITION */
        String entityType,
        String entityId,
        /** 人话展示名，如 '张三（P-001）· A部门-部门负责人' */
        String displayName,
        /** MIGRATE / CLOSE / REBUILD / INVALIDATE / KEEP */
        String action,
        boolean selected,
        /** BLOCK / WARN / INFO */
        String blockingLevel,
        String reason,
        Map<String, Object> afterState
) {
}
