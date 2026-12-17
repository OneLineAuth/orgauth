package com.orgauth.assign.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;

/**
 * 调岗后同步回填 authz 任职快照。
 *
 * <p><b>为什么必须走 HTTP 而不是直接写 authz 表</b>：TD-007 把 authz 的读路径
 * 切到它自己的快照 schema，assign 不得跨 schema 写入（ADR-013）。既有回填入口
 * {@code /internal/v1/authz/snapshot/backfill} 正是为这种场景准备的，复用它可以
 * 避免在 assign 里重新实现一套快照列口径。</p>
 *
 * <p><b>为什么要等事务提交后再调用</b>：回填会反查 assign 的内部快照接口，
 * 那是另一个数据库连接，读不到未提交的新任职。因此调用点放在
 * {@link com.orgauth.assign.app.PersonTransferAppService}，
 * 由它先提交 assign 事务，再同步触发这里。</p>
 *
 * <p>失败策略：回填失败不回滚已提交的调岗（数据已经正确，只是判定快照滞后），
 * 返回 {@code false} 让接口把 {@code authz_snapshot_synced=false} 暴露给调用方；
 * 运维可重跑既有回填接口。吞掉异常但记录 ERROR，避免"调岗成功、/check 仍按旧任职"
 * 被静默忽略。</p>
 */
@Component
public class AuthzSnapshotBackfillClient {

    private static final Logger log = LoggerFactory.getLogger(AuthzSnapshotBackfillClient.class);
    private static final String PATH = "/internal/v1/authz/snapshot/backfill";
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final RestClient client;
    private final String token;

    public AuthzSnapshotBackfillClient(
            @Value("${orgauth.authz.base-url:http://127.0.0.1:18084}") String baseUrl,
            @Value("${orgauth.internal.token:}") String token) {
        this.token = token;
        this.client = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(new SimpleClientHttpRequestFactory() {{
                    setConnectTimeout((int) Duration.ofSeconds(3).toMillis());
                    // 回填是租户级全量，5000 人时可能超过 10s；给 60s 并保持同步语义。
                    setReadTimeout((int) Duration.ofSeconds(60).toMillis());
                }})
                .build();
    }

    /** @return true 表示 authz 已确认回填完成；false 表示失败（调用方可在响应中标注） */
    public boolean backfill(String tenantId) {
        if (token == null || token.isBlank()) {
            log.error("未配置 orgauth.internal.token，跳过 authz 快照回填 tenant={}", tenantId);
            return false;
        }
        try {
            long ts = Instant.now().getEpochSecond();
            String signature = sign(tenantId, ts);
            client.post()
                    .uri(uriBuilder -> uriBuilder.path(PATH)
                            .queryParam("tenant_id", tenantId)
                            .build())
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Tenant-Id", tenantId)
                    .header("X-Internal-Timestamp", String.valueOf(ts))
                    .header("X-Internal-Token", signature)
                    .retrieve()
                    .toBodilessEntity();
            log.info("调岗后 authz 快照回填完成 tenant={}", tenantId);
            return true;
        } catch (Exception e) {
            log.error("调岗后 authz 快照回填失败 tenant={}（调岗已提交，可重跑回填接口）：{}",
                    tenantId, e.toString());
            return false;
        }
    }

    /** 与 InternalAuthFilter 约定一致：HMAC(timestamp + "\n" + tenant + "\n" + path)。 */
    private String sign(String tenantId, long timestamp) {
        String payload = timestamp + "\n" + tenantId + "\n" + PATH;
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            return Base64.getEncoder().encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC 计算失败", e);
        }
    }
}
