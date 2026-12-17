package com.orgauth.authz.spi;

/**
 * 单次 SPI 调用的审计条目，序列化后写入 {@code authz_decision_log.spi_used}（V31）。
 *
 * <p><b>只写事实，不写决定</b>：字段里没有 decision / allowed / denied。
 * 这条约束与 I3 同源——连审计结构都不给"扩展影响判定结论"留表达空间，
 * 否则某天就会有人从日志里读出一个"扩展建议放行"的字段。</p>
 *
 * @param spi      扩展点名称（ScopeResolver / SubjectResolver / ApproverResolver / ConditionEvaluator）
 * @param impl     实际执行该扩展点的实现类标识（默认即全限定类名）
 * @param ms       本次调用耗时（毫秒，含排队与超时等待）
 * @param degraded 是否降级（超时 / 异常 / 返回 null / 结果不一致）
 * @param reason   降级原因；未降级时可为求值结果（如时间窗的 WINDOW_MATCH / WINDOW_MISS）
 */
public record SpiCallAudit(String spi, String impl, long ms, boolean degraded, String reason) {
}
