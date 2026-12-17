package com.orgauth.authz.app;

import java.time.Instant;
import java.util.List;

/**
 * 运维指标对外模型：序列化后即 {@code GET /api/v1/insights/metrics} 的 {@code data}。
 *
 * <p>字段名由全局 {@code SNAKE_CASE} 命名策略转换；这里只写 Java 驼峰。</p>
 */
public final class OpsMetricsDtos {

    private OpsMetricsDtos() {
    }

    /**
     * @param window                    归一化后的窗口（{@code 1h|24h|7d}）
     * @param decisionCount             窗口内判定总量，<b>已排除 SANDBOX</b>；
     *                                  {@code client_id IS NULL} 的历史行计入总数并另见下一字段
     * @param nullClientDecisionCount   {@code client_id IS NULL}（未登记调用方）的判定量，单独列出
     * @param denyRate                  DENY 占比，单位 <b>百分比</b>（0–100，保留 1 位小数）。
     *                                  <b>DENY 是 fail-closed 的正常业务判定，不是错误率</b>；
     *                                  真正的系统错误（5xx）不在这张表里，必须另取网关日志
     * @param latencyP95Ms              {@code latency_ms} 的 P95（毫秒，等价
     *                                  {@code percentile_cont(0.95)}）；无样本时为 {@code null}，
     *                                  不填 0——0ms 会被大屏误读成“健康”
     * @param decisionPathSplit         FAST / TEMPORAL 判定路径分布；{@code unknown} 为历史
     *                                  V22 之前的 NULL 行，保证三者之和等于 decisionCount
     * @param staleChanges              “EFFECTIVE 且超 24h 未物化”的变更数。<b>当前恒为 null</b>：
     *                                  数据源在 org schema，跨域只读被禁止，见 {@code unavailableMetrics}
     * @param orphanPolicies            指向已撤销/不存在组织的 ORG_TREE 范围策略数（按 policy 去重）
     * @param generatedAt               本响应生成时间（UTC）
     * @param unavailableMetrics        本接口无法提供的指标名；目前仅 {@code stale_changes}
     * @param note                      口径说明（DENY 语义、stale_changes 不可用原因）
     */
    public record Response(
            String window,
            long decisionCount,
            long nullClientDecisionCount,
            double denyRate,
            Double latencyP95Ms,
            DecisionPathSplit decisionPathSplit,
            Long staleChanges,
            long orphanPolicies,
            Instant generatedAt,
            List<String> unavailableMetrics,
            String note
    ) {
    }

    /**
     * @param fast      {@code decision_path='FAST'}（当前态快照）
     * @param temporal  {@code decision_path='TEMPORAL'}（时态回源）
     * @param unknown   {@code decision_path IS NULL}（V22 之前的历史行）
     */
    public record DecisionPathSplit(long fast, long temporal, long unknown) {
    }
}
