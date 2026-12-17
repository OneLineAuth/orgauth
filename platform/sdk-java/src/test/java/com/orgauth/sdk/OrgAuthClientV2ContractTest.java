package com.orgauth.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 契约 v2.0（{@code subject} + {@code context.dimension}）的 SDK 侧回归。
 *
 * <p>覆盖四类边界：</p>
 * <ol>
 *   <li>请求体 wire 名必须是 snake_case，且不能再出现 v1 的 {@code principal}/{@code tenant_id}；</li>
 *   <li>响应新增的 {@code subject_context} 与 {@code dimension} 必须能解析出来；</li>
 *   <li>降级路径仍 fail-closed（含显式任职时也不得凭空放行）；</li>
 *   <li>旧的"以人为身份"的入口必须真的不存在——用反射断言，避免哪天被"兼容重载"加回来。</li>
 * </ol>
 */
class OrgAuthClientV2ContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("请求体：subject/context 均为 snake_case，且不含 principal/tenant_id")
    void serializesV2RequestBody() throws Exception {
        AtomicReference<String> captured = new AtomicReference<>();
        HttpServer server = startServer(captured, "{\"data\":{\"decision\":\"ALLOW\",\"row_filters\":[]}}");
        try {
            OrgAuthClient client = new OrgAuthClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "T-1", Duration.ofSeconds(2));

            client.check(
                    Subject.actingAs("P-1", "AS-1"),
                    "order:delete",
                    new ResourceRef("order", "O-1",
                            Map.of("org_id", "OU-A", "legal_entity_id", "LE-1")),
                    CheckContext.of(Instant.parse("2026-06-01T00:00:00Z"),
                            Instant.parse("2026-06-15T00:00:00Z"), "LEGAL_ENTITY"));

            JsonNode body = MAPPER.readTree(captured.get());

            assertEquals("P-1", body.path("subject").path("party_id").asText());
            assertEquals("AS-1", body.path("subject").path("acting_assignment_id").asText());
            assertEquals("LEGAL_ENTITY", body.path("context").path("dimension").asText());
            assertTrue(body.path("context").path("dimension").isTextual(),
                    "dimension 是单值字符串，不是数组");
            assertEquals("2026-06-01T00:00:00Z", body.path("context").path("as_of").asText());
            assertEquals("2026-06-15T00:00:00Z", body.path("context").path("as_known_at").asText());
            assertEquals("OU-A", body.path("resource").path("context_attributes").path("org_id").asText());

            assertFalse(body.has("principal"), "v2 身份入口只有 subject；principal 是 v1 过渡字段");
            assertFalse(body.has("tenant_id"), "tenant 由令牌解析，body 不再携带 tenant_id");
            assertFalse(body.path("subject").has("actingAssignmentId"), "wire 名不得漂移成 camelCase");
            assertEquals("order:delete", body.path("action").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("CheckContext.empty()：不带 context 对象，不伪造 as_of/dimension")
    void omitsEmptyContext() throws Exception {
        AtomicReference<String> captured = new AtomicReference<>();
        HttpServer server = startServer(captured, "{\"data\":{\"decision\":\"DENY\",\"row_filters\":[]}}");
        try {
            OrgAuthClient client = new OrgAuthClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "T-1", Duration.ofSeconds(2));

            client.check(Subject.of("P-1"), "order:read",
                    new ResourceRef("order", "O-1", Map.of("org_id", "OU-A")),
                    CheckContext.empty());

            JsonNode body = MAPPER.readTree(captured.get());
            assertFalse(body.has("context"), "全空的 context 不应发送，避免被误读为显式时点");
            assertFalse(body.path("subject").has("acting_assignment_id"),
                    "未显式给任职时不应发送 null 字段");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("响应解析：subject_context 三字段 + dimension 暴露到 CheckResult")
    void parsesSubjectContextAndDimension() throws Exception {
        String response = "{\"data\":{\"decision\":\"ALLOW\",\"row_filters\":[],\"reason\":\"Role:R1\","
                + "\"policy_version\":\"12\",\"current_policy_version\":\"15\","
                + "\"policy_version_exact\":false,\"decision_path\":\"FAST\","
                + "\"subject_context\":{\"assignment_id\":\"AS-1\",\"legal_entity_id\":\"LE-1\","
                + "\"org_unit_id\":\"OU-1\"},\"dimension\":\"LEGAL_ENTITY\"}}";
        AtomicReference<String> ignored = new AtomicReference<>();
        HttpServer server = startServer(ignored, response);
        try {
            OrgAuthClient client = new OrgAuthClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "T-1", Duration.ofSeconds(2));

            CheckResult result = client.check(Subject.of("P-1"), "order:read",
                    new ResourceRef("order", "O-1", Map.of("org_id", "OU-A")),
                    CheckContext.empty());

            assertTrue(result.isAllowed());
            assertFalse(result.isDegraded());
            assertEquals("15", result.getPolicyVersion(), "对账仍以 current_policy_version 为准");
            assertEquals("LEGAL_ENTITY", result.getDimension());
            assertNotNull(result.getSubjectContext());
            assertEquals("AS-1", result.getSubjectContext().assignmentId());
            assertEquals("LE-1", result.getSubjectContext().legalEntityId());
            assertEquals("OU-1", result.getSubjectContext().orgUnitId());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("老中心缺 subject_context/dimension：返回 null，不臆造内容")
    void legacyResponseLeavesNewFieldsNull() throws Exception {
        AtomicReference<String> ignored = new AtomicReference<>();
        HttpServer server = startServer(ignored,
                "{\"data\":{\"decision\":\"DENY\",\"row_filters\":[],\"reason\":\"NO_GRANT\"}}");
        try {
            OrgAuthClient client = new OrgAuthClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "T-1", Duration.ofSeconds(2));

            CheckResult result = client.check(Subject.of("P-1"), "order:read",
                    new ResourceRef("order", "O-1", Map.of("org_id", "OU-A")),
                    CheckContext.empty());

            assertFalse(result.isAllowed());
            assertNull(result.getSubjectContext(), "缺失就是缺失，不能伪造 assignment_id");
            assertNull(result.getDimension());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("降级 + 显式任职：快照无授权仍 DENY，且标记 degraded")
    void degradedPathStillFailClosedWithNewEntryPoint() {
        OrgAuthClient client = new OrgAuthClient("http://127.0.0.1:9", "T-1", Duration.ofMillis(50));
        client.updateSnapshot(PolicySnapshot.builder("7").build());

        CheckResult result = client.check(Subject.actingAs("P-1", "AS-X"), "order:delete",
                new ResourceRef("order", "ORD-1", Map.of("org_id", "100")),
                CheckContext.ofDimension("LEGAL_ENTITY"));

        assertFalse(result.isAllowed(), "降级期快照查不到 → DENY，显式任职不能改变这条铁律");
        assertTrue(result.isDegraded());
        assertNull(result.getSubjectContext(), "降级判定没有中心回带的任职举证");
    }

    @Test
    @DisplayName("契约错误响应（400/403）不得降级放行：快照有授权也 DENY（fail-closed），且带上中心 message")
    void contract4xxNeverFallsBackToSnapshotAllow() throws Exception {
        String serverMessage = "请求体包含未知字段：context.asOf。可用字段：as_of、as_known_at、dimension";
        for (int status : new int[]{400, 403}) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/v1/check", exchange -> {
                byte[] body = ("{\"code\":\"TS-COM-9001\",\"message\":\"" + serverMessage + "\"}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            try {
                OrgAuthClient client = new OrgAuthClient(
                        "http://127.0.0.1:" + server.getAddress().getPort(), "T-1",
                        Duration.ofSeconds(2));
                // 快照里明确有授权：若 4xx 走快照，就会变成 ALLOW（fail-open）。
                client.updateSnapshot(PolicySnapshot.builder("7")
                        .grant("P-1", "order:read",
                                List.of(new CheckResult.RowFilter("org_path", "UNDER", "100")))
                        .build());

                CheckResult result = client.check(Subject.of("P-1"), "order:read",
                        new ResourceRef("order", "O-1", Map.of("org_id", "100")),
                        CheckContext.empty());

                assertFalse(result.isAllowed(), "HTTP " + status + " 必须 fail-closed，不得用快照放行");
                assertTrue(result.getReason().startsWith("HTTP_" + status + ":"));
                assertTrue(result.getReason().contains(serverMessage),
                        "中心 400 的 message 必须透出，否则调用方看不出是字段拼错而不是没权限");
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    @DisplayName("旧入口已删除：check 只剩 4 参 v2 形态，CheckItem 不再以 partyId 为首字段")
    void oldPersonCentricEntryPointsAreGone() {
        List<java.lang.reflect.Method> checks = new ArrayList<>();
        for (var method : OrgAuthClient.class.getDeclaredMethods()) {
            if (method.getName().equals("check")) {
                checks.add(method);
            }
        }

        assertEquals(1, checks.size(), "必须只保留一个 check 入口，不能用重载保留旧签名");
        Class<?>[] parameterTypes = checks.get(0).getParameterTypes();
        assertEquals(
                Arrays.asList(Subject.class, String.class, ResourceRef.class, CheckContext.class),
                Arrays.asList(parameterTypes),
                "入口必须是 check(Subject, String, ResourceRef, CheckContext)");

        List<String> components = Arrays.stream(OrgAuthClient.CheckItem.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName)
                .toList();
        assertEquals(List.of("subject", "action", "resource", "context"), components,
                "批量项同样不能退回 partyId/attrs 的 v1 形态");
    }

    private static HttpServer startServer(AtomicReference<String> captured, String responseJson) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/check", exchange -> {
            byte[] request = exchange.getRequestBody().readAllBytes();
            captured.set(new String(request, StandardCharsets.UTF_8));
            byte[] body = responseJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }
}
