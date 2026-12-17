package com.orgauth.authz.app;

import com.orgauth.authz.infra.OpsMetricsMapper;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 运维指标口径单测：空窗口、SANDBOX 排除、P95 线性插值、窗口归一化。
 *
 * <p>这些数字错了不会抛异常，只会让值班大屏“看起来正常”。所以每条口径都要有断言，
 * 尤其是 SANDBOX 与 P95——前者会让分母虚高，后者最容易用“差不多”糊过去。</p>
 *
 * <p>这里用内存 Fake 而不是 Mockito：Mapper 是纯接口，Fake 能同时记录窗口起点，
 * 断言比 verify 更直观，也不依赖运行环境的动态字节码注入能力。</p>
 */
class OpsMetricsServiceTest {

    private static final String TENANT = "T-METRICS";
    private static final Instant NOW = Instant.parse("2026-11-13T09:00:00Z");

    private FakeMapper mapper;
    private OpsMetricsService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        mapper = new FakeMapper();
        service = new OpsMetricsService(mapper, ClockProvider.fixed(NOW));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("空数据：不报错，计数为 0，P95 为 null（不把“无样本”填成 0ms）")
    void emptyWindowReturnsZeroesWithoutError() {
        OpsMetricsDtos.Response response = service.metrics("24h");

        assertThat(response.decisionCount()).isZero();
        assertThat(response.nullClientDecisionCount()).isZero();
        assertThat(response.denyRate()).isZero();
        assertThat(response.latencyP95Ms()).isNull();
        assertThat(response.decisionPathSplit().fast()).isZero();
        assertThat(response.decisionPathSplit().temporal()).isZero();
        assertThat(response.decisionPathSplit().unknown()).isZero();
        assertThat(response.staleChanges()).isNull();
        assertThat(response.orphanPolicies()).isZero();
        assertThat(response.generatedAt()).isEqualTo(NOW);
        assertThat(response.unavailableMetrics()).containsExactly("stale_changes");
        assertThat(response.note()).contains("DENY");
    }

    @Test
    @DisplayName("SANDBOX 被排除；client_id=NULL 计入总量并单独计数")
    void excludesSandboxAndKeepsNullClientAsOwnCount() {
        mapper.buckets = List.of(
                bucket(null, "DENY", "FAST", 3),
                bucket("crm-prod", "ALLOW", "FAST", 10),
                bucket("crm-prod", "DENY", "TEMPORAL", 5),
                bucket(CallerContext.SANDBOX, "DENY", "FAST", 99));

        OpsMetricsDtos.Response response = service.metrics("24h");

        assertThat(response.decisionCount()).as("3 + 10 + 5，沙箱 99 条不能进分母").isEqualTo(18);
        assertThat(response.nullClientDecisionCount()).as("NULL 调用方单列，不被合并/丢弃").isEqualTo(3);
        assertThat(response.denyRate()).as("(3+5)/18 = 44.4%").isEqualTo(44.4);
        assertThat(response.decisionPathSplit().fast()).isEqualTo(13);
        assertThat(response.decisionPathSplit().temporal()).isEqualTo(5);
        assertThat(response.decisionPathSplit().unknown()).isZero();
    }

    @Test
    @DisplayName("P95 正确：10 条已知延迟 1..10ms，percentile_cont(0.95)=9.55")
    void computesP95FromTenKnownLatencies() {
        mapper.buckets = List.of(bucket("crm-prod", "ALLOW", "FAST", 10));
        List<Map<String, Object>> histogram = new ArrayList<>();
        for (int ms = 1; ms <= 10; ms++) {
            histogram.add(histogramRow(ms, 1));
        }
        mapper.histogram = histogram;

        OpsMetricsDtos.Response response = service.metrics("24h");

        // rank = 0.95 * (10-1) = 8.55 -> 第 9 个样本 9ms 与第 10 个样本 10ms 线性插值
        assertThat(response.latencyP95Ms()).isCloseTo(9.55, within(1e-9));
    }

    @Test
    @DisplayName("P95 支持重复值（直方图加权），空直方图返回 null")
    void computesP95FromWeightedHistogram() {
        // 9 个 10ms + 1 个 100ms：rank=8.55 -> 10ms 与 100ms 插值 = 10 + 0.55*90 = 59.5
        List<Map<String, Object>> weighted = List.of(
                histogramRow(10, 9),
                histogramRow(100, 1));
        assertThat(OpsMetricsService.percentileCont95(weighted)).isCloseTo(59.5, within(1e-9));

        assertThat(OpsMetricsService.percentileCont95(List.of())).isNull();
        assertThat(OpsMetricsService.percentileCont95(null)).isNull();
    }

    @Test
    @DisplayName("window 支持 1h/24h/7d，大小写不敏感，非法值回落 24h")
    void normalizesWindowAndComputesWindowStart() {
        assertThat(service.metrics("1h").window()).isEqualTo("1h");
        assertThat(mapper.lastFrom).isEqualTo(NOW.minus(Duration.ofHours(1)));

        assertThat(service.metrics("7D").window()).isEqualTo("7d");
        assertThat(mapper.lastFrom).isEqualTo(NOW.minus(Duration.ofDays(7)));

        assertThat(service.metrics(null).window()).isEqualTo("24h");
        assertThat(mapper.lastFrom).isEqualTo(NOW.minus(Duration.ofHours(24)));

        assertThat(service.metrics("not-a-window").window()).isEqualTo("24h");
        assertThat(mapper.lastFrom).isEqualTo(NOW.minus(Duration.ofHours(24)));
    }

    @Test
    @DisplayName("孤儿策略数按 policy 去重后原样透出")
    void passesThroughOrphanPolicyCount() {
        mapper.orphans = 7L;

        assertThat(service.metrics("24h").orphanPolicies()).isEqualTo(7);
    }

    private static Map<String, Object> bucket(String clientId, String decision, String path, long count) {
        Map<String, Object> row = new HashMap<>();
        row.put("client_id", clientId);
        row.put("decision", decision);
        row.put("decision_path", path);
        row.put("decision_cnt", count);
        return row;
    }

    private static Map<String, Object> histogramRow(int latencyMs, long sampleCount) {
        Map<String, Object> row = new HashMap<>();
        row.put("latency_ms", latencyMs);
        row.put("sample_count", sampleCount);
        return row;
    }

    /** 内存 Fake：可配置返回值，并记录服务层传入的窗口起点。 */
    private static final class FakeMapper implements OpsMetricsMapper {

        private List<Map<String, Object>> buckets = List.of();
        private List<Map<String, Object>> histogram = List.of();
        private long orphans;
        private Instant lastFrom;

        @Override
        public List<Map<String, Object>> decisionBuckets(String tenantId, Instant from) {
            assertThat(tenantId).isEqualTo(TENANT);
            this.lastFrom = from;
            return buckets;
        }

        @Override
        public List<Map<String, Object>> latencyHistogram(String tenantId, Instant from) {
            assertThat(tenantId).isEqualTo(TENANT);
            this.lastFrom = from;
            return histogram;
        }

        @Override
        public long orphanPolicyCount(String tenantId) {
            assertThat(tenantId).isEqualTo(TENANT);
            return orphans;
        }
    }
}
