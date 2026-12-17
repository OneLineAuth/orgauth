package com.orgauth.mcp;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * {@link AuthzClient} 的 HTTP 实现（JDK 自带 HttpClient，不引入任何 HTTP 客户端库）。
 *
 * <p>两个 header 的语义与现有接入方一致，<b>本类不做任何校验或解释</b>：
 * <ul>
 *   <li>{@code X-Tenant-Id}：租户上下文。authz 侧 {@code TenantContext} 由它填充，
 *       并对 body 里不一致的 {@code tenant_id} 回 403；</li>
 *   <li>{@code X-API-Key}：服务级调用凭据（{@code orgauth.admin.auth.check-require-api-key}
 *       关闭时可缺省）。<b>令牌校验在服务端</b>——MCP 只负责透传，不自己判"这张 key 有没有资格"。</li>
 * </ul>
 *
 * <p>超时给 10s：MCP 工具调用是交互式的，但也要容忍一次冷启动/慢查询；
 * 超时一律映射成 {@link Response#status()} 0，由上层转成 {@code AUTHZ_UNAVAILABLE}（fail-closed）。
 */
public final class HttpAuthzClient implements AuthzClient {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final HttpClient http;
    private final String baseUrl;
    private final String tenantId;
    private final String apiKey;

    public HttpAuthzClient(String baseUrl, String tenantId, String apiKey) {
        this.http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
        // 去掉尾部斜杠，避免拼出 //api/v1/check
        this.baseUrl = baseUrl.endsWith("/")
                ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.tenantId = tenantId;
        this.apiKey = apiKey;
    }

    @Override
    public Response get(String pathAndQuery) {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + pathAndQuery)).GET());
    }

    @Override
    public Response post(String path, String jsonBody) {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8)));
    }

    private Response send(HttpRequest.Builder builder) {
        if (tenantId != null && !tenantId.isBlank()) {
            builder.header("X-Tenant-Id", tenantId);
        }
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("X-API-Key", apiKey);
        }
        builder.header("Accept", "application/json").timeout(TIMEOUT);
        try {
            HttpResponse<String> response =
                    http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Response(response.statusCode(), response.body());
        } catch (IOException e) {
            // 拒绝连接 / 连接中断 / 超时：不是判定结论，交给上层转 AUTHZ_UNAVAILABLE。
            return new Response(0, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Response(0, null);
        }
    }
}
