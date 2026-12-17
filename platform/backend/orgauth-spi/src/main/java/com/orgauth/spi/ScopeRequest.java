package com.orgauth.spi;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@link ScopeResolver} 的输入：一组只读事实。
 *
 * <p>字段全部来自内核已解析的数据（身份会话 / 维度 / 资源属性 / 时点），
 * 扩展<b>不得</b>写回任何一项。这里没有 {@code DataSource}、Mapper 或 Entity——
 * 需要外部数据时由平台注入只读 {@code DataProvider}（ADR-014 §2）。</p>
 *
 * @param tenantId          租户（已由令牌解析，不是请求体声明值）
 * @param dimensionCode     本次判定声明的维度；null 表示 0 维存量租户的保留维度
 * @param dimensionConfig   维度配置（L1 配置行内容），只读；无配置时为空 Map
 * @param subject           内核已解析的任职会话事实；不保证存在
 * @param resourceType      资源类型（如 {@code order}）
 * @param resourceId        资源 id
 * @param resourceOrgUnitId 资源归属组织；可能为 null
 * @param resourceAttrs     资源上下文属性（含 {@code org_id} / {@code owner_party_id} 等）
 * @param asOf              业务时点（已填充实际值）
 * @param asKnownAt         认知时点（已填充实际值）
 * @param ruleValue         维度/策略携带的规则值 JSON 原文；可为 null
 */
public record ScopeRequest(
        String tenantId,
        String dimensionCode,
        Map<String, String> dimensionConfig,
        SubjectContext subject,
        String resourceType,
        String resourceId,
        String resourceOrgUnitId,
        Map<String, String> resourceAttrs,
        Instant asOf,
        Instant asKnownAt,
        String ruleValue
) {

    public ScopeRequest {
        dimensionConfig = immutableMap(dimensionConfig);
        resourceAttrs = immutableMap(resourceAttrs);
    }

    /** 不拒绝 null value：调用方给的属性表里 null 是合法"未提供"。 */
    static Map<String, String> immutableMap(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
