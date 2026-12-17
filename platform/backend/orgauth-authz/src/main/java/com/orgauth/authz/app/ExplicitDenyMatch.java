package com.orgauth.authz.app;

import java.util.List;
import java.util.Map;

/**
 * 显式拒绝规则的匹配语义（纯函数，便于单测；SQL 只负责按人/动作取候选行）。
 *
 * <p><b>资源类型</b>：规则为空 = 全部对象；否则与请求的 resource.type 精确相等。</p>
 *
 * <p><b>组织范围</b>（本类与文档必须保持一致）：</p>
 * <ul>
 *   <li>规则 org_id 为空（NULL、空串、或只有空白字符）= 全公司，匹配任意请求组织
 *       （等价于 SQL 的 {@code org_id IS NULL OR btrim(org_id) = ''}）；</li>
 *   <li>规则 org_id 与请求 org_id 相等 = 命中；</li>
 *   <li>否则按<b>子树</b>匹配：请求组织是规则组织的后代即命中
 *       （例如规则写集团本部 OU-GROUP，请求传其子部门 OU-GROUP-ADMIN 也命中）。</li>
 * </ul>
 *
 * <p><b>停用</b>：is_active 非真（false / "f" / 0）一律不参与匹配。
 * 停用后 {@code /check} 立即恢复按角色判定，不需要重启或清缓存。</p>
 */
public final class ExplicitDenyMatch {

    /** 组织子树判定：请求组织 orgId 是否为规则组织 ancestorOrgId 的后代。 */
    @FunctionalInterface
    public interface OrgSubtreeMatcher {
        boolean isDescendant(String ancestorOrgId, String orgId);
    }

    private ExplicitDenyMatch() {
    }

    /**
     * 返回命中的拒绝原因；没有命中返回 {@code null}。
     *
     * @param rules        候选规则（按人 + 动作查出，可含停用行）
     * @param resourceType 本次请求的资源类型
     * @param orgId        本次请求的资源归属组织
     * @param subtree      子树判定实现（生产为组织路径快照查询）
     */
    public static String match(List<Map<String, Object>> rules, String resourceType, String orgId,
                               OrgSubtreeMatcher subtree) {
        if (rules == null || rules.isEmpty()) {
            return null;
        }
        for (Map<String, Object> rule : rules) {
            if (rule == null || !isActive(rule.get("is_active"))) {
                continue;
            }
            if (!resourceMatches(text(rule.get("resource_type")), resourceType)) {
                continue;
            }
            if (!orgMatches(rule.get("org_id"), orgId, subtree)) {
                continue;
            }
            Object reason = rule.get("reason");
            return reason == null ? "" : String.valueOf(reason);
        }
        return null;
    }

    private static boolean resourceMatches(String ruleResourceType, String requestResourceType) {
        if (ruleResourceType == null) {
            return true;
        }
        return ruleResourceType.equals(trimToEmpty(requestResourceType));
    }

    private static boolean orgMatches(Object ruleOrgIdValue, String requestOrgId,
                                      OrgSubtreeMatcher subtree) {
        // 空组织 = 全公司：历史数据里 NULL、''、以及只有空白的脏值都表示全公司。
        // 这里保留原始值判定，不再走会把空串折成 null 的 text()，让三种形态各自可测。
        String ruleOrgId = ruleOrgIdValue == null ? null : String.valueOf(ruleOrgIdValue).trim();
        if (ruleOrgId == null || ruleOrgId.isEmpty()) {
            return true;
        }
        String request = trimToEmpty(requestOrgId);
        if (request.isEmpty()) {
            // 请求缺组织时只有"全公司"规则能命中，其它规则不猜。
            return false;
        }
        if (ruleOrgId.equals(request)) {
            return true;
        }
        return subtree != null && subtree.isDescendant(ruleOrgId, request);
    }

    /** PG 布尔在 JDBC/MyBatis Map 里可能是 Boolean、Boolean 的字符串或 "t"/"f"。 */
    private static boolean isActive(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value == null) {
            return false;
        }
        String text = String.valueOf(value).trim();
        return "t".equalsIgnoreCase(text) || "true".equalsIgnoreCase(text) || "1".equals(text);
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
