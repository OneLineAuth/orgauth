package com.orgauth.sdk;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SDK 3.0 集合型授权对象（ADR-016）回归。
 *
 * <p>覆盖五条硬规则：</p>
 * <ol>
 *   <li>{@code COLLECTION} 能被解析/承载，但 <b>不展开</b>成 {@code IN(...)}；</li>
 *   <li>未知 op <b>抛异常</b>，不得忽略、不得当 {@code ALL}；</li>
 *   <li>{@code collection_scope} 解析（含缺字段为 {@code null} 而不是 0）；</li>
 *   <li>展开失败（网络 / 404 / 权限）→ 空集 + {@code degraded=true} + reason；</li>
 *   <li>{@code filtered_out_count} 透出（0 与 null 可区分）。</li>
 * </ol>
 */
class OrgAuthClientCollectionTest {

    private static final String SCOPE_RESPONSE = "{\"data\":{\"decision\":\"ALLOW\","
            + "\"row_filters\":[{\"field\":\"org_id\",\"op\":\"COLLECTION\",\"value\":\"COL-1@3\"}],"
            + "\"collection_scope\":{\"reported_count\":10,\"visible_count\":8,\"filtered_out_count\":2,"
            + "\"collections\":["
            + "{\"collection_id\":\"COL-1\",\"collection_version\":3,\"reported_count\":10,"
            + "\"visible_count\":8,\"filtered_out_count\":2},"
            + "{\"collection_id\":\"COL-2\",\"collection_version\":1,\"reported_count\":5,"
            + "\"visible_count\":5,\"filtered_out_count\":0}]}}}";

    @Test
    @DisplayName("COLLECTION：能解析 <id>@<version>，但不交给组织树展开器")
    void collectionIsParsedButNeverExpandedToIds() {
        CheckResult.RowFilter filter = CheckResult.RowFilter.collection("COL-1@3");

        assertEquals("COLLECTION", filter.op());
        assertEquals("COL-1", filter.collectionId());
        assertEquals(3, filter.collectionVersion());
        assertEquals(RowFilterOp.COLLECTION, RowFilterOp.fromWire("COLLECTION"));

        AtomicInteger lookupCalls = new AtomicInteger();
        RowFilterExpander expander = new RowFilterExpander(path -> {
            lookupCalls.incrementAndGet();
            throw new AssertionError("COLLECTION 不得走组织快照展开");
        });

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> expander.expand(filter));

        assertTrue(ex.getMessage().contains("collectionMembers"),
                "异常必须指向正确的展开入口：" + ex.getMessage());
        assertEquals(0, lookupCalls.get(), "不得退回 UNDER/IN 的本地展开路径");
    }

    @Test
    @DisplayName("COLLECTION 的 value 必须带 @version：无版本在构造期即失败")
    void collectionValueRequiresExplicitVersion() {
        assertThrows(IllegalArgumentException.class,
                () -> CheckResult.RowFilter.collection("COL-1"),
                "无版本无法回溯，不能猜当前版本");
        assertThrows(IllegalArgumentException.class,
                () -> CheckResult.RowFilter.collection("COL-1@not-a-number"));
        assertThrows(IllegalArgumentException.class,
                () -> CheckResult.RowFilter.collection("COL-1@-1"));
    }

    @Test
    @DisplayName("未知 op：解析抛 IllegalArgumentException，展开抛错且绝不返回 empty(=ALL)")
    void unknownOpThrowsInsteadOfBeingTreatedAsAll() {
        assertThrows(IllegalArgumentException.class, () -> RowFilterOp.fromWire("BOGUS_OP"));

        AtomicInteger lookupCalls = new AtomicInteger();
        RowFilterExpander expander = new RowFilterExpander(path -> {
            lookupCalls.incrementAndGet();
            return List.of("OU-1");
        });
        CheckResult.RowFilter unknown = new CheckResult.RowFilter("org_id", "BOGUS_OP", "OU-1");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> expander.expand(unknown));

        assertTrue(ex.getMessage().contains("BOGUS_OP"), "异常必须带上原始 op 便于排障");
        assertTrue(ex.getMessage().contains("ALL"),
                "异常必须说明'不得当作 ALL'，这是安全要求：" + ex.getMessage());
        assertEquals(0, lookupCalls.get(), "未知 op 不得被静默忽略后继续走任何展开");
    }

    @Test
    @DisplayName("响应解析：COLLECTION row filter + collection_scope 汇总与逐集合明细")
    void parsesCollectionRowFilterAndScope() throws Exception {
        AtomicReference<String> ignored = new AtomicReference<>();
        HttpServer server = server(200, SCOPE_RESPONSE, ignored);
        try {
            CheckResult result = check(server);

            assertTrue(result.isAllowed(), result.toString());
            assertEquals(1, result.getRowFilters().size());
            CheckResult.RowFilter filter = result.getRowFilters().get(0);
            assertEquals("COLLECTION", filter.op());
            assertEquals("COL-1@3", filter.value());

            CollectionScope scope = result.getCollectionScope();
            assertNotNull(scope, "命中集合策略时必须带 collection_scope");
            assertEquals(Integer.valueOf(10), scope.reportedCount());
            assertEquals(Integer.valueOf(8), scope.visibleCount());
            assertEquals(Integer.valueOf(2), scope.filteredOutCount());
            assertEquals(2, scope.collections().size());
            CollectionRef second = scope.collections().get(1);
            assertEquals("COL-2", second.collectionId());
            assertEquals(Integer.valueOf(1), second.collectionVersion());
            assertEquals(Integer.valueOf(0), second.filteredOutCount(),
                    "0 是有效计数，不能被当成缺字段丢掉");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("缺 collection_scope → null；字段缺失的计数 → null，不补 0")
    void missingScopeFieldsStayNull() throws Exception {
        AtomicReference<String> ignored = new AtomicReference<>();

        HttpServer legacy = server(200,
                "{\"data\":{\"decision\":\"ALLOW\",\"row_filters\":[]}}", ignored);
        try {
            assertNull(check(legacy).getCollectionScope(),
                    "老中心不返回 collection_scope 时必须是 null，不能伪造全 0");
        } finally {
            legacy.stop(0);
        }

        HttpServer partial = server(200,
                "{\"data\":{\"decision\":\"ALLOW\",\"row_filters\":[],"
                        + "\"collection_scope\":{\"reported_count\":10}}}", ignored);
        try {
            CollectionScope scope = check(partial).getCollectionScope();
            assertNotNull(scope, "对象在就应解析出来");
            assertEquals(Integer.valueOf(10), scope.reportedCount());
            assertNull(scope.visibleCount(), "缺字段是'中心没给'，不是 0");
            assertNull(scope.filteredOutCount(), "缺字段是'中心没给'，不是 0");
            assertTrue(scope.collections().isEmpty(), "collections 缺省为空列表，不是 null");
        } finally {
            partial.stop(0);
        }
    }

    @Test
    @DisplayName("展开成功：filtered_out_count 透出，请求带 version + party_id + assignment_id")
    void expandsCollectionMembersAndSurfacesFilteredOutCount() throws Exception {
        String response = "{\"data\":{\"collection_id\":\"COL-1\",\"collection_version\":3,"
                + "\"member_count\":10,\"visible_count\":8,\"filtered_out_count\":2,"
                + "\"org_unit_ids\":[\"OU-1\",\"OU-2\"],\"empty\":false,"
                + "\"isolation_unit_id\":\"IU-1\",\"view_id\":\"V-1\",\"reason\":\"\"}}";
        AtomicReference<String> query = new AtomicReference<>();
        HttpServer server = server(200, response, query);
        try {
            OrgAuthClient client = client(server);

            OrgAuthClient.CollectionMembersResult result = client.collectionMembers(
                    "COL-1@3", Subject.actingAs("P-1", "AS-1"));

            assertFalse(result.degraded());
            assertFalse(result.empty());
            assertEquals(List.of("OU-1", "OU-2"), result.orgUnitIds());
            assertEquals(Integer.valueOf(10), result.memberCount());
            assertEquals(Integer.valueOf(8), result.visibleCount());
            assertEquals(Integer.valueOf(2), result.filteredOutCount(),
                    "filtered_out_count 必须原样透出（R1）");
            assertEquals(3, result.collectionVersion());

            String q = query.get();
            assertTrue(q.contains("version=3"), "必须显式带版本，不能取当前版本：" + q);
            assertTrue(q.contains("party_id=P-1"), "展开必须带主体，否则无法按可见单元过滤：" + q);
            assertTrue(q.contains("assignment_id=AS-1"), "有显式任职时一并带上：" + q);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("展开返回空集：empty=true 且 filtered_out_count=0（0 不等于缺字段）")
    void emptyCollectionIsEmptyNotUnfiltered() throws Exception {
        String response = "{\"data\":{\"collection_id\":\"COL-2\",\"collection_version\":4,"
                + "\"member_count\":0,\"visible_count\":0,\"filtered_out_count\":0,"
                + "\"org_unit_ids\":[],\"empty\":true,\"reason\":\"COLLECTION_EMPTY\"}}";
        HttpServer server = server(200, response, new AtomicReference<>());
        try {
            OrgAuthClient.CollectionMembersResult result =
                    client(server).collectionMembers("COL-2@4", Subject.of("P-1"));

            assertTrue(result.empty());
            assertTrue(result.isEmptySet());
            assertFalse(result.degraded());
            assertTrue(result.orgUnitIds().isEmpty());
            assertEquals(Integer.valueOf(0), result.filteredOutCount());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("展开失败（403/404/500）→ 空集 + degraded=true + reason，绝不返回 null 集合")
    void expansionFailureIsEmptySetFailClosed() throws Exception {
        for (int status : new int[]{403, 404, 500}) {
            AtomicReference<String> ignored = new AtomicReference<>();
            HttpServer server = server(status, "{\"error\":\"nope\"}", ignored);
            try {
                OrgAuthClient.CollectionMembersResult result =
                        client(server).collectionMembers("COL-9@7", Subject.of("P-1"));

                assertTrue(result.degraded(), "HTTP " + status + " 必须标记 degraded");
                assertTrue(result.empty(), "失败必须按空集处理（fail-closed）");
                assertTrue(result.isEmptySet());
                assertTrue(result.orgUnitIds().isEmpty());
                assertNull(result.filteredOutCount(), "失败时计数未知，不是 0");
                assertTrue(result.reason().startsWith("DEGRADED:"),
                        "必须给出原因，不能静默失败：" + result.reason());
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    @DisplayName("展开网络不可达 → 空集 + degraded=true")
    void networkFailureIsEmptySetFailClosed() {
        OrgAuthClient client = new OrgAuthClient("http://127.0.0.1:9", "T-1", Duration.ofMillis(50));

        OrgAuthClient.CollectionMembersResult result =
                client.collectionMembers("COL-9@7", Subject.of("P-1"));

        assertTrue(result.degraded());
        assertTrue(result.empty());
        assertTrue(result.orgUnitIds().isEmpty());
        assertTrue(result.reason().startsWith("DEGRADED:"));
    }

    @Test
    @DisplayName("collectionRef 非法（缺 @version）在发请求前抛错；非 COLLECTION filter 不得误用该入口")
    void malformedReferenceFailsBeforeNetwork() throws Exception {
        HttpServer server = server(200, "{}", new AtomicReference<>());
        try {
            OrgAuthClient client = client(server);
            assertThrows(IllegalArgumentException.class,
                    () -> client.collectionMembers("COL-1", Subject.of("P-1")));
            assertThrows(IllegalArgumentException.class,
                    () -> client.collectionMembers(
                            new CheckResult.RowFilter("org_path", "UNDER", "A.B"), Subject.of("P-1")));
        } finally {
            server.stop(0);
        }
    }

    private static CheckResult check(HttpServer server) {
        return client(server).check(Subject.of("P-1"), "order:read",
                new ResourceRef("order", "O-1", Map.of("org_id", "OU-1")), CheckContext.empty());
    }

    private static OrgAuthClient client(HttpServer server) {
        return new OrgAuthClient("http://127.0.0.1:" + server.getAddress().getPort(),
                "T-1", Duration.ofSeconds(2));
    }

    private static HttpServer server(int status, String responseJson,
                                     AtomicReference<String> capturedQuery) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if (capturedQuery != null) {
                capturedQuery.set(exchange.getRequestURI().getRawQuery());
            }
            byte[] body = responseJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }
}
