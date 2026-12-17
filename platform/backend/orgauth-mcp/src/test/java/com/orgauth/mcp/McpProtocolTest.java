package com.orgauth.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MCP 协议层（stdio JSON-RPC）与工具映射的单元测试。
 *
 * <p>不起进程、不连库：{@link AuthzClient} 用桩实现，断言的是
 * "一行请求进 → 一行响应对（或干脆不回）"与"HTTP 响应怎么映射成 tool result"。
 * 真实转调的一致性由 authz 模块的契约用例 #20 负责（那边用的是真实 DTO 序列化）。
 */
class McpProtocolTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 桩：记录收到的请求，返回预置响应。 */
    private static final class StubClient implements AuthzClient {
        String lastPath;
        String lastBody;
        Response next;

        StubClient(Response next) {
            this.next = next;
        }

        @Override
        public Response get(String pathAndQuery) {
            lastPath = pathAndQuery;
            return next;
        }

        @Override
        public Response post(String path, String jsonBody) {
            lastPath = path;
            lastBody = jsonBody;
            return next;
        }
    }

    private static McpServer server(AuthzClient client) {
        return new McpServer(new AuthzTools(client));
    }

    private static JsonNode parse(String raw) throws Exception {
        return JSON.readTree(raw);
    }

    @Test
    @DisplayName("initialize：回显客户端协议版本，只声明 tools 能力")
    void initializeEchoesProtocolVersion() throws Exception {
        JsonNode response = parse(server(new StubClient(new AuthzClient.Response(200, "{\"code\":\"OK\"}")))
                .handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                        + "\"params\":{\"protocolVersion\":\"2025-06-18\"}}"));

        assertEquals("2.0", response.path("jsonrpc").asText());
        assertEquals(1, response.path("id").asInt());
        assertEquals("2025-06-18", response.path("result").path("protocolVersion").asText());
        assertEquals("orgauth-mcp", response.path("result").path("serverInfo").path("name").asText());
        assertTrue(response.path("result").path("capabilities").has("tools"));
        assertFalse(response.path("result").path("capabilities").has("resources"),
                "本骨架不提供 resources，不要凭空声明能力");
    }

    @Test
    @DisplayName("客户端没声明协议版本时回落到 2024-11-05（而不是空值）")
    void initializeFallsBackToDefaultProtocolVersion() throws Exception {
        JsonNode response = parse(server(new StubClient(new AuthzClient.Response(200, "{}")))
                .handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}"));
        assertEquals("2024-11-05", response.path("result").path("protocolVersion").asText());
    }

    @Test
    @DisplayName("tools/list：三个工具（check / visible_scope / tool.invoke），名字与 HTTP 接口一一对应")
    void listsTwoTools() throws Exception {
        JsonNode response = parse(server(new StubClient(new AuthzClient.Response(200, "{}")))
                .handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"));

        JsonNode tools = response.path("result").path("tools");
        assertEquals(3, tools.size());
        assertEquals("authz.check", tools.get(0).path("name").asText());
        assertEquals("authz.visible_scope", tools.get(1).path("name").asText());
        assertEquals("tool.invoke", tools.get(2).path("name").asText());
        // 参数名必须是 HTTP 入参的 snake_case：出现 partyId 就是"文档与线上两套命名"的开始
        JsonNode properties = tools.get(0).path("inputSchema").path("properties");
        assertTrue(properties.has("party_id"));
        assertFalse(properties.has("partyId"));
        assertTrue(tools.get(0).path("inputSchema").path("required").toString().contains("party_id"));
    }

    @Test
    @DisplayName("通知（无 id）不回包；未知方法回 -32601")
    void notificationsProduceNoResponseAndUnknownMethodIs32601() throws Exception {
        McpServer server = server(new StubClient(new AuthzClient.Response(200, "{}")));
        assertNull(server.handle("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"),
                "通知不能回包，否则严格客户端会认为收到多余响应");

        JsonNode error = parse(server.handle("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/nope\"}"));
        assertEquals(-32601, error.path("error").path("code").asInt());
        assertEquals(9, error.path("id").asInt());
    }

    @Test
    @DisplayName("非法 JSON 回 -32700 且 id 为 null，不抛异常")
    void malformedJsonIsParseError() throws Exception {
        JsonNode response = parse(server(new StubClient(new AuthzClient.Response(200, "{}")))
                .handle("{not-json"));
        assertEquals(-32700, response.path("error").path("code").asInt());
        assertTrue(response.path("id").isNull());
    }

    @Test
    @DisplayName("authz.check：HTTP data 原样进 structuredContent，参数按 snake_case 拼装")
    void checkMapsDataVerbatim() throws Exception {
        String data = "{\"decision\":\"ALLOW\",\"row_filters\":[{\"field\":\"*\",\"op\":\"ALL\",\"value\":null}],"
                + "\"reason\":\"Role:SYS_ADMIN\",\"subject_context\":{\"assignment_id\":\"AS-1\"},"
                + "\"field_policy\":{\"mode\":\"EXPLICIT\",\"fields\":[],\"uncovered\":\"HIDDEN\"}}";
        StubClient client = new StubClient(new AuthzClient.Response(200,
                "{\"code\":\"OK\",\"message\":\"ok\",\"data\":" + data + ",\"trace_id\":\"T-1\"}"));
        McpServer server = server(client);

        JsonNode response = parse(server.handle("""
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{
                  "name":"authz.check",
                  "arguments":{"party_id":"P-1","action":"tool:call",
                    "resource":{"type":"tool","id":"db.query","context_attributes":{"org_id":"OU-A"}},
                    "as_of":"2026-06-01T00:00:00Z"}}}
                """));

        JsonNode result = response.path("result");
        assertEquals(false, result.path("isError").asBoolean());
        assertEquals(parse(data), result.path("structuredContent"),
                "structuredContent 必须与 HTTP data 逐字同构（验收 C/用例 20）");
        assertEquals("/api/v1/check", client.lastPath);
        JsonNode body = parse(client.lastBody);
        assertEquals("P-1", body.path("subject").path("party_id").asText());
        assertEquals("tool:call", body.path("action").asText());
        assertEquals("2026-06-01T00:00:00Z", body.path("context").path("as_of").asText());
        // tenant_id 不进 body（只走 header），否则会触发内核的"body 与令牌租户不一致 → 403"
        assertFalse(body.has("tenant_id"));
    }

    @Test
    @DisplayName("authz.check：不传 context 时不出现空的 context 对象")
    void checkOmitsEmptyContext() throws Exception {
        StubClient client = new StubClient(new AuthzClient.Response(200, "{\"code\":\"OK\",\"data\":{}}"));
        server(client).handle("""
                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{
                  "name":"authz.check","arguments":{"party_id":"P-1","action":"order:read",
                    "resource":{"type":"order","id":"O-1"}}}}
                """);
        assertFalse(parse(client.lastBody).has("context"));
    }

    @Test
    @DisplayName("上游 400：reason_code 取内核 data.reason，并保留 error_code")
    void upstreamErrorBecomesStructuredDeny() throws Exception {
        StubClient client = new StubClient(new AuthzClient.Response(400,
                "{\"code\":\"TS-COM-9001\",\"message\":\"subject.agent_id Agent 能力 才支持\","
                        + "\"data\":{\"reason\":\"AGENT_SUBJECT_NOT_SUPPORTED\"},\"trace_id\":\"T-9\"}"));
        JsonNode result = parse(server(client).handle("""
                {"jsonrpc":"2.0","id":5,"method":"tools/call","params":{
                  "name":"authz.check","arguments":{"party_id":"P-1","agent_id":"A-1","action":"order:read",
                    "resource":{"type":"order","id":"O-1"}}}}
                """)).path("result");

        assertTrue(result.path("isError").asBoolean());
        JsonNode payload = result.path("structuredContent");
        assertEquals("DENY", payload.path("decision").asText());
        assertEquals("AGENT_SUBJECT_NOT_SUPPORTED", payload.path("reason_code").asText());
        assertEquals("TS-COM-9001", payload.path("error_code").asText());
        assertEquals(400, payload.path("http_status").asInt());
        assertEquals("T-9", payload.path("trace_id").asText());
    }

    @Test
    @DisplayName("连不上鉴权服务：DENY + AUTHZ_UNAVAILABLE（fail-closed，绝不当成放行）")
    void transportFailureIsDenyUnavailable() throws Exception {
        StubClient client = new StubClient(new AuthzClient.Response(0, null));
        JsonNode payload = parse(server(client).handle("""
                {"jsonrpc":"2.0","id":6,"method":"tools/call","params":{
                  "name":"authz.visible_scope","arguments":{"party_id":"P-1","action":"order:read"}}}
                """)).path("result").path("structuredContent");

        assertEquals("DENY", payload.path("decision").asText());
        assertEquals("AUTHZ_UNAVAILABLE", payload.path("reason_code").asText());
        assertEquals("TRANSPORT", payload.path("failure_kind").asText());
    }

    @Test
    @DisplayName("authz.visible_scope：query 参数带 as_of，且值做 URL 编码")
    void visibleScopeBuildsQuery() {
        StubClient client = new StubClient(new AuthzClient.Response(200,
                "{\"code\":\"OK\",\"data\":{\"viewCode\":\"ADMIN\",\"orgUnitIds\":[],\"count\":0,"
                        + "\"reason\":\"NO_VISIBLE_ORG\"}}"));
        server(client).handle("""
                {"jsonrpc":"2.0","id":7,"method":"tools/call","params":{
                  "name":"authz.visible_scope","arguments":{"party_id":"P-1","action":"order:read",
                    "view_code":"ADMIN","as_of":"2026-06-01T00:00:00Z"}}}
                """);
        assertEquals("/api/v1/visible-orgs?party_id=P-1&action=order%3Aread&view_code=ADMIN"
                        + "&as_of=2026-06-01T00%3A00%3A00Z",
                client.lastPath);
    }

    @Test
    @DisplayName("缺必填参数：DENY + INVALID_ARGUMENTS（不回裸异常）")
    void missingRequiredArguments() throws Exception {
        JsonNode payload = parse(server(new StubClient(new AuthzClient.Response(200, "{}")))
                .handle("""
                        {"jsonrpc":"2.0","id":8,"method":"tools/call","params":{
                          "name":"authz.check","arguments":{"party_id":"P-1"}}}
                        """)).path("result").path("structuredContent");
        assertEquals("DENY", payload.path("decision").asText());
        assertEquals("INVALID_ARGUMENTS", payload.path("reason_code").asText());
    }
}
