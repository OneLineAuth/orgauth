package com.orgauth.sdk;

import java.util.List;

/**
 * 集合范围计数（契约 v2.2 / ADR-016 §5、R1）。
 *
 * <p><b>为什么 {@code filtered_out_count} 必须暴露</b>：隔离闸门会过滤掉集合里落在
 * 主体可见单元之外的成员，这是"静默收窄"——不给数字，客户就会以为成员的都在范围内。
 * ADR-016 R1 把它定为强制可解释性字段，SDK 原样透出，不做归一化。</p>
 *
 * <p><b>为什么计数用 {@link Integer} 而不是 {@code int}</b>：老中心不返回该字段时，
 * {@code 0} 与"未知"是完全不同的含义（0 表示"确实没有"，未知表示"中心没给"）。
 * 缺字段一律保留 {@code null}，不臆造 0。</p>
 *
 * @param reportedCount    该次判定命中的集合上报成员总数（去重后）
 * @param visibleCount     按主体可见单元过滤后仍可见的成员数
 * @param filteredOutCount 被隔离闸门（及视图）过滤掉的成员数
 * @param collections      逐集合明细；老中心不返回时为空列表（不是 null）
 */
public record CollectionScope(Integer reportedCount, Integer visibleCount, Integer filteredOutCount,
                              List<CollectionRef> collections) {

    public CollectionScope {
        collections = collections == null ? List.of() : List.copyOf(collections);
    }
}
