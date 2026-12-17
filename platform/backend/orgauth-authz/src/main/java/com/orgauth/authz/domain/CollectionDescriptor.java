package com.orgauth.authz.domain;

/**
 * 判定热路径所需的集合定义投影（ADR-016 D8）。
 *
 * <p><b>只有这 4 个字段</b>：主键、当前版本、成员计数、启停。
 * 判定只允许读这一份投影，<b>不得</b>在请求内加载成员 id 列表——
 * 1200 QPS × 1 万成员不可能在请求内求值。id 集只在展开接口出现。</p>
 *
 * <p>本记录属于 domain，不含任何持久化注解；由 app 层把 infra 行转换过来，
 * 保证判定逻辑可脱离 MyBatis / Spring 单测（架构规则 A3 / A10）。</p>
 */
public record CollectionDescriptor(
        String collectionId,
        int currentVersion,
        int memberCount,
        boolean active
) {
}
