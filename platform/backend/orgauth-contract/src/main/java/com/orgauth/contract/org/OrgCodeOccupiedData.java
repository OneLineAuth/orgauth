package com.orgauth.contract.org;

/**
 * 编码被历史组织占用时（{@code TS-ORG-1005}）409 响应体 {@code data} 的内容 —— 契约 §0.3：
 * {@code { "occupied_by_org_name": "..." }}。
 *
 * <p>为什么与 {@link OrgConflictData} 分开：
 * "编码重复（1001）"是当前有活着组织占用，"历史占用（1005）"是已撤销组织用过、永不复用。
 * 两者前端文案完全不同（前者"换个编码"，后者"这个编码永久不可用"），
 * 且 data 字段名不同（{@code existing_org_name} vs {@code occupied_by_org_name}）——
 * 硬塞进一个 record 会让两个字段互斥且永远为 null，前端还得判空。
 */
public record OrgCodeOccupiedData(
        /** 曾占用该编码的历史组织名称（已撤销），仅用于解释"为什么不能用" */
        String occupiedByOrgName
) {
}
