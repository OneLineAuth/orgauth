package com.orgauth.authz.spi;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一次判定中喂给 SPI 的只读上下文。
 *
 * <p>刻意不携带 {@code CheckDtos} / Mapper / Entity：适配层不认识内核 app/infra 类型，
 * 这样 SPI 适配层被外挂包复用时不会把内核内部结构带出去（ADR-014 R2）。</p>
 *
 * <p>{@code approval / conditionExpression} 是"本次判定是否需要该扩展点"的开关：
 * 不需要时<b>不调用</b>，也就不产生 {@code spi_used} 条目——审计只记录真实参与的调用，
 * 不记录"本来可以参与"。</p>
 */
public record SpiCallContext(
        String tenantId,
        String dimensionCode,
        Map<String, String> dimensionConfig,
        SessionFacts subject,
        Instant asOf,
        Instant asKnownAt,
        String action,
        String resourceType,
        String resourceId,
        Map<String, String> resourceAttrs,
        boolean approval,
        String conditionExpression,
        String conditionDslVersion
) {

    public SpiCallContext {
        dimensionConfig = immutableMap(dimensionConfig);
        resourceAttrs = immutableMap(resourceAttrs);
    }

    /** 内核已解析的任职会话事实（只读）。 */
    public record SessionFacts(String partyId, String assignmentId,
                               String legalEntityId, String orgUnitId) {
    }

    /** {@code /check} 主流程使用的上下文（不带审批/条件诉求）。 */
    public static SpiCallContext forCheck(String tenantId, String dimensionCode,
                                          SessionFacts subject, Instant asOf, Instant asKnownAt,
                                          String action, String resourceType, String resourceId,
                                          Map<String, String> resourceAttrs) {
        return new SpiCallContext(tenantId, dimensionCode, Map.of(), subject, asOf, asKnownAt,
                action, resourceType, resourceId, resourceAttrs, false, null, null);
    }

    private static Map<String, String> immutableMap(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        // 不用 Map.copyOf：调用方属性表里的 null 是合法的"未提供"。
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
