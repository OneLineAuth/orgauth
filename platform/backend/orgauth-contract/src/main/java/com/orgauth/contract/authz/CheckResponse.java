package com.orgauth.contract.authz;

import java.util.List;

/**
 * 鉴权判定响应 —— 契约 §7 / 架构 §6.1。
 *
 * <p>DENY 时 {@code row_filters} 必须为空数组（不是 null）：调用方需要"没有可下发条件"这个明确语义，
 * 而不是去做 null 判断。但注意：<b>"不限制"不是空数组</b>，而是 {@code [{"field":"*","op":"ALL","value":null}]}。
 * 这两种情况必须区分开 —— 混用就是越权。
 *
 * <p>reason 是给人看的判定依据（如 'Role:Manager -> scope:ORG_TREE'），
 * 权限沙箱模拟器与排障都依赖它。它不参与判定，因此可以改文案；但不允许为空。
 */
public record CheckResponse(
        /** ALLOW / DENY */
        String decision,
        List<RowFilter> rowFilters,
        String reason
) {
}
