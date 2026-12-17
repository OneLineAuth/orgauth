package com.orgauth.authz.app;

import com.orgauth.authz.infra.OpsMetricsMapper;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 运维指标（部署后“系统好不好”一眼可见）。
 *
 * <p><b>接口只读</b>：所有查询走 {@link OpsMetricsMapper}，不写表、不加表、不改既有接口。
 * 口径直接对齐 {@code platform/ops/metrics.sql}（DBA 已冻结的 1A/2A/3A/5A）。</p>
 *
 * <p><b>DENY 不是错误</b>：DENY 是 fail-closed 的正确结果（无权限、策略未命中、时点不匹配），
 * 说明“拦截生效”。把它当错误率会掩盖真实故障；5xx 才说明服务坏了，而
 * {@code authz_decision_log} 只有 ALLOW/DENY，查不到 5xx——必须另取网关日志按 trace_id 关联。
 * 因此字段叫 {@code deny_rate} 而不是 {@code error_rate}。</p>
 *
 * <p><b>为什么 stale_changes 返回 null 而不是偷偷读 org schema</b>：
 * 数据源 {@code orgauth_org.org_change_event} 在组织域。规范 §5 禁止 authz 跨 schema 读，
 * 这不是洁癖：跨域 SQL 在拆服务当天直接作废，还会把 org 的表结构变成 authz 的隐式契约。
 * 若强行实现，只能改用 authz 侧快照水位等“看起来像”的替代指标——那会误导值班同学。
 * 所以本接口明确返回 {@code stale_changes=null} + {@code unavailable_metrics=["stale_changes"]}
 * + 说明，真实值由 ops 侧执行 metrics.sql 4A 采集。</p>
 */
@Service
public class OpsMetricsService {

    static final String DEFAULT_WINDOW = "24h";

    /** 只接受这三个窗口；其余（含 null/空白）回落到默认值，与既有 insights 接口的容错风格一致。 */
    private static final Map<String, Duration> WINDOWS = Map.of(
            "1h", Duration.ofHours(1),
            "24h", Duration.ofHours(24),
            "7d", Duration.ofDays(7));

    static final String STALE_CHANGES_NOTE =
            "stale_changes 需读 orgauth_org.org_change_event（status='EFFECTIVE' 且 materialized_at IS NULL、"
                    + "effect_date 已过东八区自然日），authz 禁止跨 schema 只读，故本接口不提供该值；"
                    + "请用 platform/ops/metrics.sql 的 4A 在 org/ops 侧采集。";

    static final String DENY_RATE_NOTE =
            "deny_rate 是 DENY 占比（百分比，0-100），DENY 是正常的 fail-closed 判定，不是错误率；"
                    + "5xx 不在 authz_decision_log，需另取网关日志。";

    private final OpsMetricsMapper mapper;
    private final ClockProvider clock;

    public OpsMetricsService(OpsMetricsMapper mapper, ClockProvider clock) {
        this.mapper = mapper;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public OpsMetricsDtos.Response metrics(String window) {
        String normalized = normalizeWindow(window);
        String tenantId = TenantContext.require();
        Instant generatedAt = clock.now();
        Instant from = generatedAt.minus(WINDOWS.get(normalized));

        List<Map<String, Object>> buckets = mapper.decisionBuckets(tenantId, from);
        Counts counts = count(buckets);

        Double p95 = percentileCont95(mapper.latencyHistogram(tenantId, from));
        long orphanPolicies = mapper.orphanPolicyCount(tenantId);

        return new OpsMetricsDtos.Response(
                normalized,
                counts.decisionCount,
                counts.nullClientCount,
                denyRate(counts.denyCount, counts.decisionCount),
                p95,
                new OpsMetricsDtos.DecisionPathSplit(counts.fastCount, counts.temporalCount, counts.unknownPathCount),
                null,
                orphanPolicies,
                generatedAt,
                List.of("stale_changes"),
                DENY_RATE_NOTE + " " + STALE_CHANGES_NOTE);
    }

    /**
     * 窗口归一化：大小写不敏感；不认识的输入回落到 24h（不抛错，避免大屏因一个参数变红）。
     */
    static String normalizeWindow(String window) {
        if (window == null || window.isBlank()) {
            return DEFAULT_WINDOW;
        }
        String candidate = window.trim().toLowerCase(Locale.ROOT);
        return WINDOWS.containsKey(candidate) ? candidate : DEFAULT_WINDOW;
    }

    /**
     * 从“调用方 × 决策 × 路径”分桶汇总。
     *
     * <p>SQL 已经排除 SANDBOX，这里再挡一次：统计口径被悄悄改坏时不会报错，
     * 只会让数字看起来“还行”，所以服务层保留最后一道保险（与 DecisionVolumeService 同策略）。</p>
     */
    private static Counts count(List<Map<String, Object>> buckets) {
        Counts c = new Counts();
        if (buckets == null) {
            return c;
        }
        for (Map<String, Object> row : buckets) {
            Object rawClient = row.get("client_id");
            if (rawClient != null && CallerContext.SANDBOX.equals(String.valueOf(rawClient))) {
                continue;
            }
            long n = longValue(row.get("decision_cnt"));
            c.decisionCount += n;
            if (rawClient == null) {
                c.nullClientCount += n;
            }
            if ("DENY".equals(String.valueOf(row.get("decision")))) {
                c.denyCount += n;
            }
            Object path = row.get("decision_path");
            if ("FAST".equals(String.valueOf(path))) {
                c.fastCount += n;
            } else if ("TEMPORAL".equals(String.valueOf(path))) {
                c.temporalCount += n;
            } else {
                // V22 之前的历史行 decision_path 为 NULL；单列，保证三项和等于总量
                c.unknownPathCount += n;
            }
        }
        return c;
    }

    /**
     * P95（毫秒），与 PostgreSQL {@code percentile_cont(0.95)} 完全一致的线性插值：
     * {@code rank = 0.95 * (n - 1)}，取 floor/ceil 两个样本按小数部分加权。
     *
     * <p>输入是 {@code (latency_ms, sample_count)} 直方图，按延迟值升序展开逻辑索引即可，
     * 不需要把全部样本读进内存。空窗口返回 {@code null}（无样本 ≠ 0ms）。</p>
     */
    static Double percentileCont95(List<Map<String, Object>> histogram) {
        if (histogram == null || histogram.isEmpty()) {
            return null;
        }
        TreeMap<Integer, Long> sorted = new TreeMap<>();
        long total = 0;
        for (Map<String, Object> row : histogram) {
            Object rawLatency = row.get("latency_ms");
            if (!(rawLatency instanceof Number latency)) {
                continue;
            }
            long n = longValue(row.get("sample_count"));
            if (n <= 0) {
                continue;
            }
            sorted.merge(latency.intValue(), n, Long::sum);
            total += n;
        }
        if (total == 0) {
            return null;
        }

        double rank = 0.95 * (total - 1);
        long lowerIndex = (long) Math.floor(rank);
        long upperIndex = (long) Math.ceil(rank);
        double fraction = rank - lowerIndex;

        double lower = valueAt(sorted, lowerIndex);
        double upper = valueAt(sorted, upperIndex);
        double p95 = lower + fraction * (upper - lower);
        // 与 metrics.sql 2A 的 round(..., 1) 不同：这里保留 2 位，避免把 9.55 抬成 9.6 掩盖差异
        return Math.round(p95 * 100) / 100.0;
    }

    /** 取升序展开后的第 {@code index} 个样本值（0 基）；调用方保证 index ∈ [0, total)。 */
    private static double valueAt(TreeMap<Integer, Long> sorted, long index) {
        long seen = 0;
        for (Map.Entry<Integer, Long> e : sorted.entrySet()) {
            seen += e.getValue();
            if (index < seen) {
                return e.getKey();
            }
        }
        // 理论不可达；返回最大值而不是抛错，指标接口不能因边界问题整体失败
        return sorted.isEmpty() ? 0 : sorted.lastKey();
    }

    /** DENY 占比（百分比，0-100，保留 1 位小数）；分母为 0 时返回 0 而不是 NaN。 */
    static double denyRate(long denyCount, long decisionCount) {
        if (decisionCount == 0) {
            return 0.0;
        }
        return Math.round(denyCount * 1000.0 / decisionCount) / 10.0;
    }

    private static long longValue(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private static final class Counts {
        private long decisionCount;
        private long nullClientCount;
        private long denyCount;
        private long fastCount;
        private long temporalCount;
        private long unknownPathCount;
    }
}
