package com.orgauth.authz.app;

/**
 * 决策日志异步写运行指标（ADR-018 §3 的可观测面）。
 *
 * <p>字段口径与 {@link DecisionLogWriter} 的计数器一一对应；对外经
 * {@code GET /api/v1/insights/decision-log} 暴露，同时写进周期日志与停机日志。
 * 命名遵循全局 {@code SNAKE_CASE} 策略。</p>
 *
 * @param asyncEnabled           异步写是否开启；false 时其余计数为同步直写的累计值
 * @param queueSize              当前队列条目数（水位）
 * @param queueCapacity          队列容量上限（条）
 * @param batchSize              单批上限（条）
 * @param enqueued               请求线程累计入队条数（不含失败重入队）
 * @param flushed                已成功落库条数（批量 + 降级同步写）
 * @param syncFallbacks          累计降级为同步写的条数（应 &lt; 总请求的 1%）
 * @param queueFullFallbacks     其中因队列满降级的条数
 * @param memoryFullFallbacks    其中因保留内存达到 {@code max-retained-bytes} 降级的条数
 * @param requeueFullFallbacks   其中因写库失败重入队时队列又满而降级的条数
 * @param failed                 落库失败的条数（payload 已 ERROR 打印，可人工补录）
 * @param unhandledFailures      请求线程侧未入队异常条数（payload 已 ERROR 打印）
 * @param dropped                丢队列条数；<b>恒为 0</b>：不存在静默丢弃分支
 * @param fallbackRatio          降级比例 = syncFallbacks / (enqueued + syncFallbacks)，0–1
 * @param flushes                累计 flush 批次数
 * @param avgFlushMs             每批落库平均耗时（毫秒，含按租户分组后的全部写库时间）
 * @param avgBatchSize           每批平均条数
 * @param retainedBytes          当前队列保留的估算堆字节数
 * @param maxRetainedBytes       保留内存硬上限（字节）
 */
public record DecisionLogStats(
        boolean asyncEnabled,
        int queueSize,
        int queueCapacity,
        int batchSize,
        long enqueued,
        long flushed,
        long syncFallbacks,
        long queueFullFallbacks,
        long memoryFullFallbacks,
        long requeueFullFallbacks,
        long failed,
        long unhandledFailures,
        long dropped,
        double fallbackRatio,
        long flushes,
        double avgFlushMs,
        long avgBatchSize,
        long retainedBytes,
        long maxRetainedBytes
) {
}
