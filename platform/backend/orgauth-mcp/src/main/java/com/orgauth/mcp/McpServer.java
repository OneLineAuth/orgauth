package com.orgauth.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * MCP Server（stdio 传输）。
 *
 * <p><b>为什么是 stdio + 手写 JSON-RPC：</b>MCP 的 stdio 传输就是"一行一条 JSON-RPC 消息"，
 * 协议面很小（initialize / tools/list / tools/call / ping + 通知），引入官方 SDK 只会把
 * 一个 3 天的骨头工程绑定到某个 SDK 版本上；而手写的代价是一次性几十行、
 * 且<b>零新依赖</b>——这正是早期版本 要的形态（协议适配先行，不引生态）。
 *
 * <p><b>为什么主类同时暴露 {@link #handle(String)}：</b>协议分支（缺 id 的通知不能回包、
 * 未知方法回 -32601、参数错误回 -32602）是最容易写错的几行，把它做成纯函数就能被单测锁住，
 * 不必为了测协议去 fork 进程。
 *
 * <p>环境变量：
 * <ul>
 *   <li>{@code ORGAUTH_AUTHZ_BASE_URL}：默认 {@code http://127.0.0.1:18084}；</li>
 *   <li>{@code ORGAUTH_MCP_TENANT}：默认租户（工具参数 {@code tenant_id} 优先）；</li>
 *   <li>{@code ORGAUTH_CHECK_API_KEY}：透传为 {@code X-API-Key}（服务端校验，本层不判）。</li>
 * </ul>
 */
public final class McpServer {

    static final String SERVER_NAME = "orgauth-mcp";
    static final String SERVER_VERSION = "0.1.0";
    /** 客户端没声明协议版本时的回落值（2024-11-05 是工具能力最普及的一版）。 */
    static final String DEFAULT_PROTOCOL_VERSION = "2024-11-05";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final AuthzTools tools;
    private final String defaultTenant;

    public McpServer(AuthzTools tools) {
        this(tools, null);
    }

    public McpServer(AuthzTools tools, String defaultTenant) {
        this.tools = tools;
        this.defaultTenant = defaultTenant;
    }

    public static void main(String[] args) throws IOException {
        String baseUrl = env("ORGAUTH_AUTHZ_BASE_URL", "http://127.0.0.1:18084");
        String tenant = env("ORGAUTH_MCP_TENANT", null);
        String apiKey = env("ORGAUTH_CHECK_API_KEY", null);
        McpServer server = new McpServer(
                new AuthzTools(new HttpAuthzClient(baseUrl, tenant, apiKey)), tenant);
        // MCP 的 stdio 传输规定消息是 UTF-8。不能直接用 System.out：
        // 它在 Windows 中文环境下默认是 GBK（file.encoding），中文 description/message
        // 会被写成 GBK 字节，严格按 UTF-8 解码的客户端只会看到乱码——协议层缺陷，不是显示问题。
        PrintStream utf8Out = new PrintStream(
                new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        server.run(System.in, utf8Out);
    }

    /** 主循环：读一行、处理一条、写一行。任何单条异常都不终止进程（否则 Agent 侧会直接断链）。 */
    public void run(InputStream in, PrintStream out) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }
            String response = handle(line);
            if (response != null) {
                out.println(response);
                out.flush();
            }
        }
    }

    /**
     * 处理一条 JSON-RPC 消息；返回要写回的一行，或 {@code null}（通知 / 空行，不回包）。
     *
     * <p>通知的判定只看"有没有 id"：JSON-RPC 2.0 里没有 id 就是通知，
     * 回了包反而会让客户端认为收到了多余响应（严格的客户端会直接报协议错）。
     */
    public String handle(String line) {
        JsonNode request;
        try {
            request = JSON.readTree(line);
        } catch (Exception e) {
            return errorResponse(null, -32700, "Parse error: 不是合法 JSON");
        }
        if (request == null || !request.isObject()) {
            return errorResponse(null, -32600, "Invalid Request: 必须是 JSON-RPC 对象");
        }
        JsonNode idNode = request.get("id");
        boolean notification = idNode == null || idNode.isNull();
        String method = request.path("method").asText("");
        JsonNode params = request.get("params");

        ObjectNode response = JSON.createObjectNode();
        response.put("jsonrpc", "2.0");
        if (!notification) {
            response.set("id", idNode);
        }

        try {
            switch (method) {
                case "initialize" -> response.set("result", initialize(params));
                case "notifications/initialized", "notifications/cancelled" -> {
                    return null;
                }
                case "ping" -> response.set("result", JSON.createObjectNode());
                case "tools/list" -> {
                    ObjectNode result = JSON.createObjectNode();
                    result.set("tools", tools.list());
                    response.set("result", result);
                }
                case "tools/call" -> response.set("result", callTool(params));
                case "shutdown" -> response.set("result", JSON.createObjectNode());
                default -> {
                    return errorResponse(idNode, -32601, "Method not found: " + method);
                }
            }
        } catch (IllegalArgumentException e) {
            // 未知工具名 / 参数形状错误：按 JSON-RPC 的 invalid params 回，不抛裸异常。
            return errorResponse(idNode, -32602, "Invalid params: " + e.getMessage());
        } catch (RuntimeException e) {
            return errorResponse(idNode, -32603, "Internal error: " + e.getMessage());
        }
        return notification ? null : response.toString();
    }

    private ObjectNode initialize(JsonNode params) {
        ObjectNode result = JSON.createObjectNode();
        String requested = params == null ? "" : params.path("protocolVersion").asText("");
        result.put("protocolVersion", requested.isBlank() ? DEFAULT_PROTOCOL_VERSION : requested);
        ObjectNode capabilities = result.putObject("capabilities");
        // 只声明 tools：本骨架没有 resources / prompts / sampling。
        capabilities.putObject("tools").put("listChanged", false);
        ObjectNode info = result.putObject("serverInfo");
        info.put("name", SERVER_NAME);
        info.put("version", SERVER_VERSION);
        return result;
    }

    private ObjectNode callTool(JsonNode params) {
        if (params == null || !params.isObject()) {
            throw new IllegalArgumentException("params 必须是对象");
        }
        String name = params.path("name").asText("");
        if (name.isBlank()) {
            throw new IllegalArgumentException("缺少工具名 name");
        }
        JsonNode arguments = params.get("arguments");
        return tools.call(name, arguments);
    }

    private static String errorResponse(JsonNode id, int code, String message) {
        ObjectNode response = JSON.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id == null ? JSON.nullNode() : id);
        ObjectNode error = response.putObject("error");
        error.put("code", code);
        error.put("message", message);
        return response.toString();
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return (value == null || value.isBlank()) ? fallback : value;
    }
}
