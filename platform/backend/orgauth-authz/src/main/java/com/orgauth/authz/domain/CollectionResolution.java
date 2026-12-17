package com.orgauth.authz.domain;

/**
 * 集合解析结果：状态 + 计数 + 固定 reason 前缀。
 *
 * <p><b>本类不返回 ALLOW/DENY</b>（ADR-016 §8 / 不变式 I3）：它只回答
 * 「这个集合能不能作为范围来源、范围内实际可见多少」。是否放行、是否与其它
 * 范围策略取并，仍由判定层决定。</p>
 *
 * <p>reason 前缀与 ADR-016 D9 / 契约 v2.2 逐字一致：
 * {@code COLLECTION_UNRESOLVED:} / {@code COLLECTION_EMPTY:} /
 * {@code COLLECTION_EMPTY_AFTER_ISOLATION:}。前缀写错会让 SDK 与告警规则同时失配。</p>
 */
public record CollectionResolution(
        Status status,
        CollectionScope scope,
        String reasonPrefix
) {

    public enum Status {
        /** 有可见成员，可以作为范围来源。 */
        RESOLVED,
        /** 集合不存在 / 已停用 / 尚未物化（current_version=0）。 */
        UNRESOLVED,
        /** 集合已物化但版本内成员数为 0。 */
        EMPTY,
        /** 版本内有成员，但按主体可见单元（及视图）过滤后为 0。 */
        EMPTY_AFTER_ISOLATION
    }

    public boolean resolved() {
        return status == Status.RESOLVED;
    }
}
