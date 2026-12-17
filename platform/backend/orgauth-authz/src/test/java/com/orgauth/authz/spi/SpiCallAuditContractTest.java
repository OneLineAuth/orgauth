package com.orgauth.authz.spi;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * G7-d 门禁：<b>{@code SpiCallAudit} 只写事实，不写决定</b>（ADR-014 §4 / I3）。
 *
 * <p>原断言位置是 {@code orgauth-archtest}（类名 {@code SpiArchitectureTest#spiCallAuditHasNoDecisionField}），
 * 2026-11-18 迁到本模块，断言逐字保留：</p>
 * <ol>
 *   <li>记录组件必须<b>恰好</b>是 spi / impl / ms / degraded / reason 五个；</li>
 *   <li>字段名不得含 decision 语义（多一个"allow/deny"字段就多一条被误读成决定的路径）。</li>
 * </ol>
 *
 * <p><b>为什么必须在 authz 模块里</b>：archtest 在 reactor 中晚于 authz，
 * 此时 authz 的构件已被 spring-boot-maven-plugin 重打包成可执行 jar，业务类位于
 * {@code BOOT-INF/classes}，不在编译类路径根部；archtest 直接引用 {@code SpiCallAudit}
 * 会编译失败（程序包不存在），而不是运行期断言失败。把测试放回被测类型所在模块，
 * 既保住断言，又不为了测试去改部署用的 jar 名（classifier）。</p>
 */
class SpiCallAuditContractTest {

    /** 与 archtest 完全一致的禁词表。 */
    private static final List<String> FORBIDDEN_SIMPLE_NAMES = List.of(
            "decision", "checkresult", "authorizationdecision", "evaldecision",
            "verdict", "judgement", "judgment", "allow", "deny", "permit");

    @Test
    @DisplayName("G7-d 审计条目只含 spi/impl/ms/degraded/reason 五个事实字段")
    void spiCallAuditHasNoDecisionField() {
        Set<String> components = new LinkedHashSet<>();
        for (RecordComponent component : SpiCallAudit.class.getRecordComponents()) {
            components.add(component.getName());
        }
        assertEquals(Set.of("spi", "impl", "ms", "degraded", "reason"), components,
                "spi_used 的元素结构：多一个字段就多一个被误读成「决定」的机会");
        for (String component : components) {
            assertFalse(isDecisionType(component), "审计字段名不得含 decision 语义：" + component);
        }
    }

    /** 与 archtest 的判定保持同一实现（含"子串命中"而非仅等值）。 */
    private static boolean isDecisionType(String simpleName) {
        if (simpleName == null) {
            return false;
        }
        String normalized = simpleName.toLowerCase(Locale.ROOT);
        for (String forbidden : FORBIDDEN_SIMPLE_NAMES) {
            if (normalized.equals(forbidden) || normalized.contains(forbidden)) {
                return true;
            }
        }
        return false;
    }
}
