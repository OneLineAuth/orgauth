package com.orgauth.org.infra;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 调用 assign 服务的内部人员迁移接口（契约 v1.0 §3）。
 *
 * <p><b>为什么放 infra 而不是 app</b>：app 层只该看到"迁移某人到某部门"这个能力，
 * 不该知道它是 HTTP 还是别的传输方式。这样以后换成消息队列，app 层不用动。</p>
 *
 * <p><b>失败策略：不可用即失败，不降级</b>。迁移失败若被"降级"成"先跳过"，
 * 工单会以 EFFECTIVE 结束但人员没迁——这比直接报错危险得多。</p>
 */
@Component
public class AssignMigrationClient {

    private static final Logger log = LoggerFactory.getLogger(AssignMigrationClient.class);
    private static final String PATH = "/internal/v1/assignments/migrate";
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final RestClient client;
    private final ObjectMapper objectMapper;
    private final String baseUrl;
    private final String token;

    public AssignMigrationClient(ObjectMapper objectMapper,
                                 @Value("${orgauth.assign.base-url:http://127.0.0.1:18083}") String baseUrl,
                                 @Value("${orgauth.internal.token:}") String token) {
        this.objectMapper = objectMapper;
        this.baseUrl = baseUrl;
        this.token = token;
        this.client = RestClient.builder()
                .baseUrl(baseUrl)
                // 迁移 500 条约 10s，超时给 30s
                .requestFactory(new org.springframework.http.client.SimpleClientHttpRequestFactory() {{
                    setConnectTimeout((int) Duration.ofSeconds(3).toMillis());
                    setReadTimeout((int) Duration.ofSeconds(30).toMillis());
                }})
                .build();
    }

    /**
     * 迁移一批任职。
     *
     * @return 失败明细（空表示全部成功或幂等跳过）
     */
    public List<String> migrate(String tenantId, String changeId, String fromOrgUnitId,
                                String toOrgUnitId, String effectDate, List<String> assignmentIds) {
        return migrate(tenantId, changeId, fromOrgUnitId, toOrgUnitId, effectDate,
                assignmentIds, false);
    }

    /**
     * @param allowBackdated 仅物化补跑时传 true：停机后到期工单按原生效日落库。
     *                       false 时 assign 会拒绝过去日期（TS-ASG-2003）。
     */
    public List<String> migrate(String tenantId, String changeId, String fromOrgUnitId,
                                String toOrgUnitId, String effectDate, List<String> assignmentIds,
                                boolean allowBackdated) {
        if (assignmentIds == null || assignmentIds.isEmpty()) {
            return List.of();
        }
        if (token == null || token.isBlank()) {
            // 没配密钥时不能"以无签名方式调用"——那等于把内部接口敞开
            throw new IllegalStateException(
                    "未配置 orgauth.internal.token，无法调用 assign 内部接口（不允许无签名调用）");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tenant_id", tenantId);
        body.put("change_id", changeId);
        body.put("from_org_unit_id", fromOrgUnitId);
        body.put("to_org_unit_id", toOrgUnitId);
        body.put("effect_date", effectDate);
        body.put("assignment_ids", assignmentIds);
        body.put("allow_backdated", allowBackdated);

        try {
            String json = objectMapper.writeValueAsString(body);
            // 时间戳只取一次：请求头与签名必须用同一个值，否则对方校验必然失败
            long ts = Instant.now().getEpochSecond();
            String responseBody = client.post()
                    .uri(PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Tenant-Id", tenantId)
                    .header("X-Internal-Timestamp", String.valueOf(ts))
                    .header("X-Internal-Token", signWithTimestamp(tenantId, ts))
                    .body(json)
                    .retrieve()
                    .body(String.class);

            JsonNode data = objectMapper.readTree(responseBody).path("data");
            List<String> failures = new ArrayList<>();
            for (JsonNode item : data.path("failed")) {
                failures.add(item.path("assignment_id").asText() + ": "
                        + item.path("reason").asText() + " — " + item.path("detail").asText());
            }
            return failures;
        } catch (Exception e) {
            log.error("调用 assign 迁移接口失败 change_id={} from={}：{}", changeId, fromOrgUnitId, e.toString());
            throw new IllegalStateException("人员迁移调用失败：" + e.getMessage(), e);
        }
    }

    /** 与 assign 的 InternalAuthFilter 约定一致：HMAC(timestamp + "\n" + tenant + "\n" + path)。 */
    private String signWithTimestamp(String tenantId, long ts) {
        String payload = ts + "\n" + tenantId + "\n" + PATH;
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            return Base64.getEncoder().encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC 计算失败", e);
        }
    }
}
