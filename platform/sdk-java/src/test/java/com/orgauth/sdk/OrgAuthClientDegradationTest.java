package com.orgauth.sdk;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SDK 降级路径的单元测试。
 *
 * <p>为什么只测降级：正常路径的正确性由中心保证，而<b>降级路径是 SDK 自己说了算</b>——
 * 它是整个链路里唯一"中心已经不可用、SDK 必须独立做决定"的时刻。
 * 这条路径一旦出错（把查不到当放行），后果是静默越权，比服务端任何 bug 都危险。</p>
 *
 * <p>测试手法：把 baseUrl 指到一个必然连不上的端口，让 {@code check()} 走超时分支，
 * 再看它是否按快照与 Fail-closed 规则给出结论。</p>
 */
class OrgAuthClientDegradationTest {

    private static final String UNREACHABLE = "http://127.0.0.1:9";

    @Test
    @DisplayName("降级 + 快照有授权 → ALLOW，且标记 degraded")
    void degradedAllowWhenSnapshotHasGrant() {
        PolicySnapshot snapshot = PolicySnapshot.builder("7")
                .grant("P-1", "order:delete",
                        List.of(new CheckResult.RowFilter("org_path", "UNDER", "100.200")))
                .build();

        OrgAuthClient client = new OrgAuthClient(UNREACHABLE, "T1", Duration.ofMillis(50));
        client.updateSnapshot(snapshot);

        CheckResult result = client.check(Subject.of("P-1"), "order:delete",
                new ResourceRef("order", "ORD-1", Map.of("org_id", "100")), CheckContext.empty());

        assertTrue(result.isAllowed(), "快照里有明确授权，降级期应放行");
        assertTrue(result.isDegraded(), "必须让业务方知道这是降级判定，而不是正常判定");
        assertTrue(result.getReason().contains("snapshot v7"), "reason 里要带快照版本，供对账与排障");
        assertFalse(result.getRowFilters().isEmpty(), "行级过滤条件不能丢");
    }

    @Test
    @DisplayName("降级 + 快照无授权 → DENY（Fail-closed，不得放行）")
    void degradedDenyWhenSnapshotHasNoGrant() {
        OrgAuthClient client = new OrgAuthClient(UNREACHABLE, "T1", Duration.ofMillis(50));
        client.updateSnapshot(PolicySnapshot.builder("7").build());

        CheckResult result = client.check(Subject.of("P-9"), "order:delete",
                new ResourceRef("order", "ORD-1", Map.of("org_id", "100")), CheckContext.empty());

        assertFalse(result.isAllowed(), "快照查不到必须 DENY —— 不知道不等于允许");
        assertTrue(result.isDegraded());
    }

    @Test
    @DisplayName("从未同步过快照 + 中心不可用 → DENY")
    void denyWhenNoSnapshotEverSynced() {
        OrgAuthClient client = new OrgAuthClient(UNREACHABLE, "T1", Duration.ofMillis(50));

        CheckResult result = client.check(Subject.of("P-1"), "order:delete",
                new ResourceRef("order", "ORD-1", Map.of("org_id", "100")), CheckContext.empty());

        assertFalse(result.isAllowed(), "空快照 + 中心不可用，唯一正确结论是 DENY");
    }
}
