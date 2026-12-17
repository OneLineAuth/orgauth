package com.orgauth.authz.app;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 显式拒绝的匹配语义（对应客户现场缺陷 1）：
 * 子树匹配、空 org_id（NULL / 空串 / 全空白）匹配全公司、停用后不再生效。
 *
 * <p>特别锁定"空串"这一条：数据库里 {@code org_id=''} 是合法存量形态，
 * 不能只判 NULL。等价 SQL：{@code org_id IS NULL OR btrim(org_id) = ''}。</p>
 */
class ExplicitDenyMatchTest {

    /** 生产用法：规则父组织 + 请求子组织 → 由 ltree 快照判定为后代。 */
    private static final ExplicitDenyMatch.OrgSubtreeMatcher TREE =
            (ancestor, org) -> "OU-GROUP".equals(ancestor) && "OU-GROUP-ADMIN".equals(org);

    private static Map<String, Object> rule(String resourceType, Object orgId, boolean active) {
        // HashMap 而不是 Map.of：Map.of 不接受 null，而 NULL org_id 正是要覆盖的存量形态。
        Map<String, Object> rule = new HashMap<>();
        rule.put("resource_type", resourceType == null ? "" : resourceType);
        rule.put("org_id", orgId);
        rule.put("is_active", active);
        rule.put("reason", "敏感操作禁止");
        return rule;
    }

    @Test
    @DisplayName("子树匹配：规则写父组织 OU-GROUP，请求子组织 OU-GROUP-ADMIN 必须命中")
    void subtreeOrgMatchesDescendantRequest() {
        List<Map<String, Object>> rules = List.of(rule("order", "OU-GROUP", true));

        String reason = ExplicitDenyMatch.match(rules, "order", "OU-GROUP-ADMIN", TREE);

        assertThat(reason).isEqualTo("敏感操作禁止");
    }

    @Test
    @DisplayName("org_id 为 NULL：表示全公司，任意 org 都必须命中")
    void nullOrgIdMatchesAnyOrg() {
        List<Map<String, Object>> rules = List.of(rule("audit", null, true));

        assertThat(ExplicitDenyMatch.match(rules, "audit", "OU-PLANTB-MAINT", (a, o) -> false))
                .isEqualTo("敏感操作禁止");
    }

    @Test
    @DisplayName("org_id 为空字符串：表示全公司，任意 org 都必须命中（缺陷 A 回归）")
    void emptyStringOrgIdMatchesAnyOrg() {
        List<Map<String, Object>> rules = List.of(rule("audit", "", true));

        assertThat(ExplicitDenyMatch.match(rules, "audit", "OU-PLANTB-MAINT", (a, o) -> false))
                .isEqualTo("敏感操作禁止");
        assertThat(ExplicitDenyMatch.match(rules, "audit", "OU-GROUP-AUDIT", (a, o) -> false))
                .isEqualTo("敏感操作禁止");
    }

    @Test
    @DisplayName("org_id 全空白：等价于空串，同样表示全公司（缺陷 A 回归）")
    void whitespaceOrgIdMatchesAnyOrg() {
        List<Map<String, Object>> rules = List.of(rule("audit", "   ", true));

        assertThat(ExplicitDenyMatch.match(rules, "audit", "OU-PLANTB-MAINT", (a, o) -> false))
                .isEqualTo("敏感操作禁止");
    }

    @Test
    @DisplayName("停用后不再生效：is_active=false 的规则不得命中，撤掉后恢复 ALLOW")
    void inactiveRuleNoLongerApplies() {
        List<Map<String, Object>> active = List.of(rule("order", "OU-GROUP", true));
        List<Map<String, Object>> inactive = List.of(rule("order", "OU-GROUP", false));

        assertThat(ExplicitDenyMatch.match(active, "order", "OU-GROUP-ADMIN", TREE))
                .isEqualTo("敏感操作禁止");
        assertThat(ExplicitDenyMatch.match(inactive, "order", "OU-GROUP-ADMIN", TREE)).isNull();
    }

    @Test
    @DisplayName("resource_type 必须精确相等：规则写 audit 时 audit_log 不命中（不猜别名）")
    void resourceTypeMustMatchExactly() {
        List<Map<String, Object>> rules = List.of(rule("audit", "", true));

        assertThat(ExplicitDenyMatch.match(rules, "audit", "OU-PLANTB-MAINT", (a, o) -> false))
                .isEqualTo("敏感操作禁止");
        assertThat(ExplicitDenyMatch.match(rules, "audit_log", "OU-PLANTB-MAINT", (a, o) -> false))
                .isNull();
    }
}
