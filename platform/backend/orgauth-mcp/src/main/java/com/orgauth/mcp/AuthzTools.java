package com.orgauth.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 两个 MCP 工具：{@code authz.check}、{@code authz.visible_scope}。
 *
 * <p><b>本类的全部职责是"翻译"，没有一行授权判断</b>：
 * 不判断角色、不计算范围、不看 decision 做分支（唯一的分支是"HTTP 成功/失败"这种协议层区分）。
 * 判定结论一律来自 {@code POST /api/v1/check} / {@code GET /api/v1/visible-orgs} 的响应当事人，
 * 本类只做三件事：① 把 MCP 参数拼成 HTTP 入参；② 发出去；③ 把响应映射成 MCP 的
 * {@code content + structuredContent}。
 *
 * <p><b>参数名一律沿用 HTTP 接口的 snake_case</b>（{@code party_id} / {@code as_of} / …），
 * 不做 camelCase 转换：多一层命名映射就多一处"文档写 A、实际发 B"的漂移。
 *
 * <p><b>失败不抛裸异常</b>：HTTP 非 2xx、连接失败、上游返回非 JSON，统一映射成
 * {@code decision=DENY + reason_code=...} 的结构化结果（{@code isError=true}）。
 * 对 Agent 来说"工具坏了"和"没权限"必须能区分，但<b>都不能被当成"允许"</b>。
 */
public final class AuthzTools {

    public static final String CHECK = "authz.check";
    public static final String VISIBLE_SCOPE = "authz.visible_scope";
    /** 四步编排：经工具网关执行（四步编排在服务端，MCP 只转调）。 */
    public static final String TOOL_INVOKE = "tool.invoke";

    /** 传输失败（连不上 / 超时）时的 reason_code：不是判定结论，属于"依赖不可用"。 */
    public static final String REASON_UPSTREAM_UNAVAILABLE = "AUTHZ_UNAVAILABLE";
    /** 工具入参缺必填项。 */
    public static final String REASON_INVALID_ARGUMENTS = "INVALID_ARGUMENTS";
    /** 上游返回了 2xx 但 body 不是合法 JSON。 */
    public static final String REASON_MALFORMED_UPSTREAM = "MALFORMED_UPSTREAM";

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 工具清单（JSON Schema）。参数与 HTTP 入参同名同形，见类注释。 */
    private static final JsonNode TOOL_LIST = parseTools();

    private final AuthzClient client;

    public AuthzTools(AuthzClient client) {
        if (client == null) {
            throw new IllegalArgumentException("AuthzClient 不能为空");
        }
        this.client = client;
    }

    /** {@code tools/list} 的 result 里的 {@code tools} 数组（返回副本，调用方改不坏静态表）。 */
    public JsonNode list() {
        return TOOL_LIST.deepCopy();
    }

    /**
     * {@code tools/call}：返回 MCP 的 tool result 对象（含 {@code content} 与 {@code structuredContent}）。
     *
     * <p>未知工具名由调用方（{@link McpServer}）回 JSON-RPC -32602，不在这里吞掉。
     */
    public ObjectNode call(String name, JsonNode args) {
        JsonNode safeArgs = (args == null || args.isNull()) ? JSON.createObjectNode() : args;
        if (!safeArgs.isObject()) {
            return structuredError(REASON_INVALID_ARGUMENTS, "arguments 必须是 JSON 对象", 0, null, null);
        }
        return switch (name) {
            case CHECK -> check(safeArgs);
            case VISIBLE_SCOPE -> visibleScope(safeArgs);
            case TOOL_INVOKE -> toolInvoke(safeArgs);
            default -> throw new IllegalArgumentException("未知工具：" + name);
        };
    }

    // ------------------------------------------------------------------ authz.check

    private ObjectNode check(JsonNode args) {
        String missing = firstMissing(args, "party_id", "action", "resource");
        if (missing != null) {
            return structuredError(REASON_INVALID_ARGUMENTS,
                    "缺少必填参数：" + missing, 0, null, null);
        }
        ObjectNode body = JSON.createObjectNode();
        ObjectNode subject = body.putObject("subject");
        copyIfPresent(args, subject, "party_id");
        copyIfPresent(args, subject, "acting_assignment_id");
        // 早期版本：这两个字段内核会以 400 AGENT_SUBJECT_NOT_SUPPORTED 拒绝。
        // 这里<b>透传</b>而不是自己拦：拒绝理由属于内核契约，适配层不该复制一份判断（会漂移）。
        copyIfPresent(args, subject, "agent_id");
        copyIfPresent(args, subject, "on_behalf_of");
        copyIfPresent(args, body, "action");
        body.set("resource", args.get("resource"));

        ObjectNode context = JSON.createObjectNode();
        copyIfPresent(args, context, "as_of");
        copyIfPresent(args, context, "as_known_at");
        copyIfPresent(args, context, "dimension");
        // 一个时点/维度都没传时干脆不出现 context：与"调用方只给了 subject+action+resource"的
        // 线上形态一致，避免多一个空对象被当成"显式传了空值"。
        if (!context.isEmpty()) {
            body.set("context", context);
        }
        // tenant_id 只走 header（见 HttpAuthzClient）：body 里再放一份会触发内核的
        // "body 与令牌租户不一致 → 403"，那是给直连接入方用的兼容字段，适配层不加这一份。
        return toResult(client.post("/api/v1/check", body.toString()));
    }

    // --------------------------------------------------------- authz.visible_scope

    private ObjectNode visibleScope(JsonNode args) {
        String missing = firstMissing(args, "party_id", "action");
        if (missing != null) {
            return structuredError(REASON_INVALID_ARGUMENTS,
                    "缺少必填参数：" + missing, 0, null, null);
        }
        StringBuilder query = new StringBuilder("/api/v1/visible-orgs")
                .append("?party_id=").append(encode(args.get("party_id").asText()))
                .append("&action=").append(encode(args.get("action").asText()));
        if (hasText(args, "view_code")) {
            query.append("&view_code=").append(encode(args.get("view_code").asText()));
        }
        if (hasText(args, "as_of")) {
            query.append("&as_of=").append(encode(args.get("as_of").asText()));
        }
        return toResult(client.get(query.toString()));
    }

    // ------------------------------------------------------------------- 响应映射

    /**
     * HTTP 响应 → MCP tool result。
     *
     * <p><b>成功时 structuredContent 就是 HTTP 的 {@code data} 原对象</b>，一个键都不增删：
     * 这是"返回结构与 HTTP 一致"这条验收的落点，也让 SDK 侧只需要维护一套字段名。
     */
    private ObjectNode toResult(AuthzClient.Response response) {
        if (response.transportFailed()) {
            return structuredError(REASON_UPSTREAM_UNAVAILABLE,
                    "无法连接鉴权服务（拒绝连接 / 超时），本次调用按 DENY 处理", 0, null, null);
        }
        JsonNode root;
        try {
            root = JSON.readTree(response.body() == null ? "" : response.body());
        } catch (Exception e) {
            return structuredError(REASON_MALFORMED_UPSTREAM,
                    "鉴权服务返回的不是合法 JSON（HTTP " + response.status() + "）",
                    response.status(), null, null);
        }
        if (root == null || !root.isObject()) {
            return structuredError(REASON_MALFORMED_UPSTREAM,
                    "鉴权服务返回的不是 JSON 对象（HTTP " + response.status() + "）",
                    response.status(), null, null);
        }
        String code = root.path("code").asText("");
        boolean ok = response.status() >= 200 && response.status() < 300 && "OK".equals(code);
        if (ok) {
            return success(root.get("data"));
        }
        // 失败：reason_code 优先取内核的 data.reason（更精确，如 AGENT_SUBJECT_NOT_SUPPORTED /
        // AS_OF_IN_FUTURE），否则退回信封 code（如 TS-COM-9001），都没有才落到 HTTP_<status>。
        JsonNode data = root.get("data");
        String reasonCode = data != null && data.isObject() && hasText(data, "reason")
                ? data.get("reason").asText()
                : ("".equals(code) ? "HTTP_" + response.status() : code);
        String traceId = root.path("trace_id").asText(null);
        return structuredError(reasonCode, root.path("message").asText("鉴权服务返回失败"),
                response.status(), "".equals(code) ? null : code, traceId);
    }

    // --------------------------------------------------------------- tool.invoke

    /**
     * 经工具网关执行（四步编排，契约 §9.1）。
     *
     * <p>四步编排（/check → consume → 执行 → 落账）**全在服务端**，本方法只做协议转调：
     * 不自己拿 decision 去决定要不要执行——那正是 §9.1 禁止的"调用方自行组合"。</p>
     *
     * <p>request_id 由调用方给且重试必须复用：它是"额度不重复扣 + 副作用只发生一次"的唯一键。</p>
     */
    private ObjectNode toolInvoke(JsonNode args) {
        String missing = firstMissing(args, "request_id", "tool", "party_id");
        if (missing != null) {
            return structuredError(REASON_INVALID_ARGUMENTS, "缺少必填参数：" + missing, 0, null, null);
        }
        String tool = args.get("tool").asText();
        ObjectNode body = JSON.createObjectNode();
        copyIfPresent(args, body, "request_id");
        ObjectNode subject = body.putObject("subject");
        copyIfPresent(args, subject, "party_id");
        copyIfPresent(args, subject, "agent_id");
        copyIfPresent(args, body, "action_code");
        JsonNode input = args.get("input");
        body.set("input", input == null || input.isNull() ? JSON.createObjectNode() : input);

        return toResult(client.post("/api/v1/ai/tools/" + tool + "/invoke", body.toString()));
    }

    private ObjectNode success(JsonNode data) {
        ObjectNode result = JSON.createObjectNode();
        ArrayNode content = result.putArray("content");
        content.addObject().put("type", "text")
                .put("text", data == null || data.isNull() ? "null" : data.toString());
        if (data != null && !data.isNull()) {
            result.set("structuredContent", data);
        }
        result.put("isError", false);
        return result;
    }

    /**
     * 结构化错误：{@code decision=DENY} + {@code reason_code}。
     *
     * <p>对 Agent 而言，"调用失败"必须<b>看起来像拒绝</b>，而不是像"没查到所以什么都能做"：
     * 缺省放行是这类适配层最危险的写法。
     */
    private ObjectNode structuredError(String reasonCode, String message, int httpStatus,
                                       String errorCode, String traceId) {
        ObjectNode result = JSON.createObjectNode();
        ObjectNode payload = result.putObject("structuredContent");
        payload.put("decision", "DENY");
        payload.put("reason_code", reasonCode);
        payload.put("message", message);
        payload.put("failure_kind", httpStatus == 0 ? "TRANSPORT" : "UPSTREAM");
        if (httpStatus > 0) {
            payload.put("http_status", httpStatus);
        }
        if (errorCode != null) {
            payload.put("error_code", errorCode);
        }
        if (traceId != null) {
            payload.put("trace_id", traceId);
        }
        ArrayNode content = result.putArray("content");
        content.addObject().put("type", "text").put("text", payload.toString());
        result.put("isError", true);
        return result;
    }

    // --------------------------------------------------------------------- helpers

    private static String firstMissing(JsonNode args, String... required) {
        for (String field : required) {
            if (!hasText(args, field) && !(args.has(field) && args.get(field).isObject())) {
                return field;
            }
        }
        return null;
    }

    private static boolean hasText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && !value.isNull() && !value.asText().isBlank();
    }

    /** 只拷贝"有值"的字段：null / 空串都不出现，保证不改变上游的缺省语义。 */
    private static void copyIfPresent(JsonNode from, ObjectNode to, String field) {
        if (hasText(from, field)) {
            to.put(field, from.get(field).asText());
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static JsonNode parseTools() {
        try {
            return JSON.readTree("""
                    [
                      {
                        "name": "authz.check",
                        "description": "判定某个主体能否对某个资源执行某个动作。纯转调 POST /api/v1/check，不做任何授权判断。返回与 HTTP 接口 data 字段同构：decision / row_filters / reason / subject_context / field_policy 等。",
                        "inputSchema": {
                          "type": "object",
                          "properties": {
                            "tenant_id": {
                              "type": "string",
                              "description": "租户ID。作为 X-Tenant-Id 请求头透传；不要在 body 里重复传（内核会校验两者一致）。"
                            },
                            "party_id": { "type": "string", "description": "主体人员ID（必填）。" },
                            "acting_assignment_id": { "type": "string", "description": "以哪条任职判定；缺省时由内核按 as_of 解析唯一有效任职（0 条或 ≥2 条回 400）。" },
                            "agent_id": { "type": "string", "description": "Agent 能力 保留：Agent 主体ID。本期传非空值会被内核以 400 / AGENT_SUBJECT_NOT_SUPPORTED 拒绝。" },
                            "on_behalf_of": { "type": "string", "description": "Agent 能力 保留：委托代表的 party。本期传非空值会被内核以 400 / AGENT_SUBJECT_NOT_SUPPORTED 拒绝。" },
                            "action": { "type": "string", "description": "动作，形如 order:delete / tool:call / kb:retrieve（必填）。" },
                            "resource": {
                              "type": "object",
                              "description": "资源（必填）。",
                              "properties": {
                                "type": { "type": "string", "description": "资源类型，如 order / tool / report。" },
                                "id": { "type": "string", "description": "资源ID。" },
                                "context_attributes": {
                                  "type": "object",
                                  "description": "业务侧上下文，至少含 org_id；SELF 场景还需 owner_party_id。"
                                }
                              },
                              "required": ["type"]
                            },
                            "as_of": { "type": "string", "description": "业务时点（ISO-8601，如 2026-06-01T00:00:00Z）。缺省 = now。" },
                            "as_known_at": { "type": "string", "description": "认知时点（ISO-8601）。缺省 = now；不得晚于当前时间。" },
                            "dimension": { "type": "string", "description": "授权口径维度；多维度租户必须显式指定。" }
                          },
                          "required": ["party_id", "action", "resource"]
                        }
                      },
                      {
                        "name": "authz.visible_scope",
                        "description": "取某人在某动作上的可见组织范围。纯转调 GET /api/v1/visible-orgs，不做任何范围计算。返回 view_code / org_unit_ids / count / reason。",
                        "inputSchema": {
                          "type": "object",
                          "properties": {
                            "tenant_id": {
                              "type": "string",
                              "description": "租户ID。作为 X-Tenant-Id 请求头透传。"
                            },
                            "party_id": { "type": "string", "description": "主体人员ID（必填）。" },
                            "action": { "type": "string", "description": "动作，形如 order:read（必填）。" },
                            "view_code": { "type": "string", "description": "架构视图编码，缺省 ADMIN。" },
                            "as_of": { "type": "string", "description": "历史时点（ISO-8601）：按当时的组织/任职取范围。缺省 = now；不得晚于当前时间。" }
                          },
                          "required": ["party_id", "action"]
                        }
                      },
                      {
                        "name": "tool.invoke",
                        "description": "经工具网关执行一次工具调用（契约 §9.1：/check → consume → 执行 → 落账 四步由服务端完成，调用方不得自行组合）。request_id 必填且重试必须复用：同一 request_id 不会重复扣额度、也不会重复执行副作用。",
                        "inputSchema": {
                          "type": "object",
                          "properties": {
                            "tenant_id": { "type": "string", "description": "租户ID。作为 X-Tenant-Id 请求头透传；不要在 body 里重复传（服务端会 400）。" },
                            "request_id": { "type": "string", "description": "幂等键（必填，≤128）。由调用方生成；同一逻辑调用重试必须复用同一个值。" },
                            "tool": { "type": "string", "description": "工具名，需与 tool_registry.tool_name 对齐（必填）。" },
                            "party_id": { "type": "string", "description": "发起调用的主体人员ID（必填）。" },
                            "agent_id": { "type": "string", "description": "Agent 主体ID（可选）。给出时 principal 取它、on_behalf_of 取 party_id。" },
                            "action_code": { "type": "string", "description": "动作编码，缺省 tool:call。" },
                            "input": { "type": "object", "description": "工具入参（至少含 org_id 与业务参数）。" }
                          },
                          "required": ["request_id", "tool", "party_id"]
                        }
                      }
                    ]
                    """);
        } catch (Exception e) {
            throw new IllegalStateException("工具清单 JSON 解析失败（构建期错误）", e);
        }
    }
}
