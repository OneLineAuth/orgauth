package com.orgauth.sdk;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * S7：TEMPORAL 判定的 UNDER 不能用当前组织快照展开。
 */
class RowFilterExpanderTest {

    private static final CheckResult.RowFilter UNDER =
            new CheckResult.RowFilter("org_path", "UNDER", "A.B");

    @Test
    void temporalUnderThrowsInsteadOfReturningTodaysTree() {
        AtomicInteger lookupCalls = new AtomicInteger();
        RowFilterExpander expander = new RowFilterExpander(path -> {
            lookupCalls.incrementAndGet();
            return List.of("B", "C");
        });
        CheckResult temporal = new CheckResult(true, List.of(UNDER), null,
                "7", false, false, "TEMPORAL");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> expander.expand(temporal, UNDER));

        assertTrue(ex.getMessage().contains("历史判定的 UNDER 不能用当前组织快照展开"),
                "异常必须说明原因，不能静默返回今天的树：" + ex.getMessage());
        assertEquals(0, lookupCalls.get(), "抛异常前不得查当前组织快照");
    }

    @Test
    void fastUnderStillExpandsWithCurrentSnapshot() {
        RowFilterExpander expander = new RowFilterExpander(path -> List.of("B", "C"));
        CheckResult fast = new CheckResult(true, List.of(UNDER), null,
                "7", false, false, "FAST");

        var expanded = expander.expand(fast, UNDER);

        assertTrue(expanded.isPresent());
        assertEquals(List.of("B", "C"), expanded.get());
    }

    @Test
    void temporalNonUnderFilterIsStillAllowed() {
        RowFilterExpander expander = new RowFilterExpander(path -> {
            throw new AssertionError("EQ 不应查组织树");
        });
        CheckResult temporal = new CheckResult(true, List.of(), null,
                "7", false, false, "TEMPORAL");

        assertEquals(List.of("OWNER-1"),
                expander.expand(temporal, new CheckResult.RowFilter("owner_party_id", "EQ", "OWNER-1"))
                        .orElseThrow());
    }

    @Test
    void oldCenterWithoutDecisionPathKeepsWorking() {
        RowFilterExpander expander = new RowFilterExpander(path -> List.of("B", "C"));
        CheckResult legacy = new CheckResult(true, List.of(UNDER), null, "7", false);

        assertEquals(List.of("B", "C"), expander.expand(legacy, UNDER).orElseThrow(),
                "老中心不返回 decision_path 时保持原行为，不臆断为 TEMPORAL");
    }
}
