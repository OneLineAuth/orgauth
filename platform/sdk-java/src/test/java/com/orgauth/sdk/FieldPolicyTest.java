package com.orgauth.sdk;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 契约 v1.3 S3：SDK 侧的字段策略。
 *
 * <p>SDK 只消费机制值，不实现脱敏算法。这里锁死三件事：</p>
 * <ol>
 *   <li>未声明 = 最严：空规则 / 老中心缺字段 → {@code uncovered=HIDDEN}，不是全部可见；</li>
 *   <li>同字段多模式命中 → 取最严（HIDDEN &gt; MASKED &gt; FULL）；</li>
 *   <li>未知值 → 收紧，绝不解释成 FULL。</li>
 * </ol>
 */
class FieldPolicyTest {

    @Test
    @DisplayName("strict：fields 为空、uncovered=HIDDEN，任意字段都按 HIDDEN")
    void strictMeansEverythingHidden() {
        FieldPolicy policy = FieldPolicy.strict();

        assertEquals(FieldPolicy.MODE_EXPLICIT, policy.mode());
        assertTrue(policy.fields().isEmpty());
        assertEquals(FieldAccess.HIDDEN, policy.uncovered());
        assertEquals(FieldAccess.HIDDEN, policy.accessOf("f-any"));
        assertEquals(FieldAccess.HIDDEN, policy.accessOf(null));
    }

    @Test
    @DisplayName("CheckResult 旧构造器默认最严：不含 field_policy 的调用点不会变成全部可见")
    void legacyCheckResultDefaultsToStrictPolicy() {
        CheckResult result = new CheckResult(false, List.of(), "DENY", "7", false);

        assertEquals(FieldPolicy.MODE_EXPLICIT, result.getFieldPolicy().mode());
        assertTrue(result.getFieldPolicy().fields().isEmpty());
        assertEquals(FieldAccess.HIDDEN, result.getFieldPolicy().uncovered());
    }

    @Test
    @DisplayName("匹配：精确 + 前缀通配；同字段多条取最严")
    void matchingTakesStrictestAcrossPatterns() {
        FieldPolicy policy = new FieldPolicy(FieldPolicy.MODE_EXPLICIT, List.of(
                new FieldPolicyEntry("f1", FieldAccess.FULL),
                new FieldPolicyEntry("f1", FieldAccess.HIDDEN),
                new FieldPolicyEntry("f2", FieldAccess.MASKED),
                new FieldPolicyEntry("f3*", FieldAccess.MASKED),
                new FieldPolicyEntry("f3a", FieldAccess.FULL)), FieldAccess.HIDDEN);

        assertEquals(FieldAccess.HIDDEN, policy.accessOf("f1"), "HIDDEN 必须压过 FULL");
        assertEquals(FieldAccess.MASKED, policy.accessOf("f2"));
        assertEquals(FieldAccess.MASKED, policy.accessOf("f3a"), "通配 + 精确同时命中取最严");
        assertEquals(FieldAccess.MASKED, policy.accessOf("f3b"));
        assertEquals(FieldAccess.HIDDEN, policy.accessOf("f4"), "未命中 → uncovered(HIDDEN)");
    }

    @Test
    @DisplayName("未知 access：按 HIDDEN 处理，不按 FULL 放行")
    void unknownAccessFailsClosed() {
        assertEquals(FieldAccess.HIDDEN, FieldAccess.fromWire("ALLOW_ALL"));
        assertEquals(FieldAccess.HIDDEN, FieldAccess.fromWire(null));
        assertEquals(FieldAccess.FULL, FieldAccess.fromWire("FULL"));
    }
}
