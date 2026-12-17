package com.orgauth.authz.domain;

/**
 * 一次集合解析的计数结果（ADR-016 D8 / R1）。
 *
 * <p><b>只带计数，不带成员 id 列表</b>：{@code reported} 是集合版本内的成员数，
 * {@code visible} 是落到「主体单元 ∪ 本次穿透目标单元」（并按策略视图过滤）后的可见数，
 * {@code filteredOutCount = reported - visible} 就是必须出现在响应与决策日志里的
 * 可解释性数字。静默收窄不是可选项。</p>
 *
 * <p>该记录<b>不表达 ALLOW/DENY</b>（不变式 I3）：判定由 app 层根据状态决定。</p>
 */
public record CollectionScope(
        String collectionId,
        int collectionVersion,
        int reportedCount,
        int visibleCount,
        int filteredOutCount
) {
}
