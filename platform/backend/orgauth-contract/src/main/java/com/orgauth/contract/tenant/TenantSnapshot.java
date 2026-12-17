package com.orgauth.contract.tenant;

/**
 * 租户快照（spi 出参）。
 *
 * <p>policy_version 是鉴权链路的核心版本键（冻结包 B8）：
 * 任何 role_* 表写入后，必须在同一事务内自增它；/check 响应要回带；
 * SDK 本地快照以它为版本键。没有它，缓存无法失效、判定无法复现。
 */
public record TenantSnapshot(
        String tenantId,
        String tenantName,
        /** ACTIVE / EXPIRED / SUSPENDED */
        String licenseStatus,
        long policyVersion
) {
}
