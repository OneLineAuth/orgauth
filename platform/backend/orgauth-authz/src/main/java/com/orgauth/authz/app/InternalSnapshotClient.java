package com.orgauth.authz.app;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.contract.assign.AssignmentSnapshotRow;
import com.orgauth.contract.common.SnapshotPage;
import com.orgauth.contract.org.OrgHierarchySnapshotRow;
import com.orgauth.contract.org.OrgUnitNameRow;
import com.orgauth.contract.org.OrgViewSnapshotRow;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

/**
 * TD-007 快照回填：authz 回填时调用 assign/org 的内部快照 API。
 *
 * <p>与 org→assign 的内部调用使用同一套 HMAC 约定：
 * {@code HMAC(timestamp + "\n" + tenant + "\n" + path)}。path 不含查询串。</p>
 */
@Component
public class InternalSnapshotClient {

    private static final String ASSIGN_PATH = "/internal/v1/assignments/snapshot";
    private static final String ORG_PATH = "/internal/v1/org-hierarchy/snapshot";
    private static final String VIEW_PATH = "/internal/v1/org-hierarchy/views/snapshot";
    private static final String ORG_NAMES_PATH = "/internal/v1/org-units/names";
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final RestClient assignClient;
    private final RestClient orgClient;
    private final ObjectMapper objectMapper;
    private final String token;

    public InternalSnapshotClient(
            ObjectMapper objectMapper,
            @Value("${orgauth.assign.base-url:http://127.0.0.1:18083}") String assignBaseUrl,
            @Value("${orgauth.org.base-url:http://127.0.0.1:18081}") String orgBaseUrl,
            @Value("${orgauth.internal.token:}") String token) {
        this.objectMapper = objectMapper;
        this.token = token;
        this.assignClient = client(assignBaseUrl);
        this.orgClient = client(orgBaseUrl);
    }

    public SnapshotPage<AssignmentSnapshotRow> fetchAssignments(String tenantId, int page, int size) {
        JsonNode data = fetch(assignClient, ASSIGN_PATH, tenantId, page, size);
        List<AssignmentSnapshotRow> rows = objectMapper.convertValue(
                data.path("rows"), new TypeReference<List<AssignmentSnapshotRow>>() { });
        return new SnapshotPage<>(rows, data.path("total").asLong(),
                data.path("page").asInt(), data.path("size").asInt());
    }

    public SnapshotPage<OrgHierarchySnapshotRow> fetchOrgPaths(String tenantId, int page, int size) {
        JsonNode data = fetch(orgClient, ORG_PATH, tenantId, page, size);
        List<OrgHierarchySnapshotRow> rows = objectMapper.convertValue(
                data.path("rows"), new TypeReference<List<OrgHierarchySnapshotRow>>() { });
        return new SnapshotPage<>(rows, data.path("total").asLong(),
                data.path("page").asInt(), data.path("size").asInt());
    }

    public List<OrgViewSnapshotRow> fetchViews(String tenantId) {
        JsonNode data = fetchWithoutQuery(orgClient, VIEW_PATH, tenantId);
        return objectMapper.convertValue(data,
                new TypeReference<List<OrgViewSnapshotRow>>() { });
    }

    /**
     * 组织名称批量查询（id → name）。
     *
     * <p>只用于<b>展示</b>（集合展开的 {@code org_unit_name}）：authz 快照里没有名称，
     * 又不允许跨 schema 直读 {@code orgauth_org.org_unit}，所以走这条既有内部通道。</p>
     */
    public List<OrgUnitNameRow> fetchOrgUnitNames(String tenantId, List<String> orgUnitIds) {
        if (orgUnitIds == null || orgUnitIds.isEmpty()) return List.of();
        JsonNode data = fetchData(orgClient, ORG_NAMES_PATH + "?ids={ids}", tenantId,
                String.join(",", orgUnitIds));
        return objectMapper.convertValue(data,
                new TypeReference<List<OrgUnitNameRow>>() { });
    }

    private JsonNode fetch(RestClient client, String path, String tenantId, int page, int size) {
        return fetchData(client, path + "?page={page}&size={size}", tenantId, page, size);
    }

    private JsonNode fetchWithoutQuery(RestClient client, String path, String tenantId) {
        return fetchData(client, path, tenantId);
    }

    private JsonNode fetchData(RestClient client, String uri, String tenantId, Object... uriVars) {
        if (token == null || token.isBlank()) {
            throw new IllegalStateException(
                    "未配置 orgauth.internal.token，无法调用内部快照接口");
        }
        // 签名只覆盖 path，不含查询串；从 uri 中截掉 '?'
        String path = uri.contains("?") ? uri.substring(0, uri.indexOf('?')) : uri;
        long ts = Instant.now().getEpochSecond();
        try {
            String body = client.get()
                    .uri(uri, uriVars)
                    .accept(MediaType.APPLICATION_JSON)
                    .header("X-Tenant-Id", tenantId)
                    .header("X-Internal-Timestamp", String.valueOf(ts))
                    .header("X-Internal-Token", sign(tenantId, path, ts))
                    .retrieve()
                    .body(String.class);
            return objectMapper.readTree(body).path("data");
        } catch (Exception e) {
            throw new IllegalStateException(
                    "调用内部快照接口失败 " + path + " tenant=" + tenantId + "：" + e.getMessage(), e);
        }
    }

    private String sign(String tenantId, String path, long ts) {
        String payload = ts + "\n" + tenantId + "\n" + path;
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            return Base64.getEncoder().encodeToString(
                    mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC 计算失败", e);
        }
    }

    private static RestClient client(String baseUrl) {
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(new org.springframework.http.client.SimpleClientHttpRequestFactory() {{
                    setConnectTimeout((int) Duration.ofSeconds(3).toMillis());
                    setReadTimeout((int) Duration.ofSeconds(30).toMillis());
                }})
                .build();
    }
}
