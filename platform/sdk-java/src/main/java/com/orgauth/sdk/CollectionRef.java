package com.orgauth.sdk;

/**
 * 单集合的范围计数明细（契约 v2.2 {@code collection_scope.collections[]}）。
 *
 * <p>{@code collectionVersion} 与行过滤里的 {@code <collection_id>@<version>} 同源：
 * 回溯的对象是版本，不是集合名字（ADR-016 D3）。缺字段同样保留 {@code null}。</p>
 */
public record CollectionRef(String collectionId, Integer collectionVersion,
                            Integer reportedCount, Integer visibleCount, Integer filteredOutCount) {
}
