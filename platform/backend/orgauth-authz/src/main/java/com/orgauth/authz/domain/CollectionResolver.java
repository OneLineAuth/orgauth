package com.orgauth.authz.domain;

/**
 * 集合解析的纯领域规则（ADR-016 D4 / D8 / D9）。
 *
 * <p><b>输入只有「定义投影 + 可见计数」</b>，没有任何 Mapper、Spring 或 SQL：
 * 这样「热路径只取 version + 计数」不是一句注释，而是类型签名强制的结果——
 * 本类拿不到成员 id 列表，想展开也展开不了。</p>
 *
 * <p>判定顺序固定：<b>隔离闸门 → 显式拒绝 → 查授权 → 集合解析</b>。
 * 本类只负责最后一步；可见计数由调用方在闸门之后按可见单元算好传入。</p>
 */
public final class CollectionResolver {

    public static final String REASON_UNRESOLVED = "COLLECTION_UNRESOLVED: ";
    public static final String REASON_EMPTY = "COLLECTION_EMPTY: ";
    public static final String REASON_EMPTY_AFTER_ISOLATION = "COLLECTION_EMPTY_AFTER_ISOLATION: ";

    private CollectionResolver() {
    }

    /**
     * @param descriptor  集合定义投影；{@code null} 表示查不到
     * @param visibleCount 按可见单元（并可选按视图）过滤后的成员计数
     */
    public static CollectionResolution resolve(CollectionDescriptor descriptor, int visibleCount) {
        if (descriptor == null || !descriptor.active() || descriptor.currentVersion() <= 0) {
            // current_version=0 是「建了但没物化」：即使被策略引用也必须 DENY，
            // 否则会出现「配置看似生效、实际范围为空」的窗口（ADR-016 §7.1）。
            String id = descriptor == null ? null : descriptor.collectionId();
            int version = descriptor == null ? 0 : descriptor.currentVersion();
            return new CollectionResolution(CollectionResolution.Status.UNRESOLVED,
                    new CollectionScope(id, version, 0, 0, 0), REASON_UNRESOLVED);
        }

        int reported = Math.max(descriptor.memberCount(), 0);
        if (reported == 0) {
            return new CollectionResolution(CollectionResolution.Status.EMPTY,
                    new CollectionScope(descriptor.collectionId(), descriptor.currentVersion(), 0, 0, 0),
                    REASON_EMPTY);
        }

        // 防御：计数 SQL 与 member_count 理论上一致；若不一致，可见数不得超过报告数，
        // 否则 filtered_out_count 会变成负数（解释链自相矛盾）。
        int visible = Math.max(0, Math.min(visibleCount, reported));
        int filtered = reported - visible;
        CollectionScope scope = new CollectionScope(descriptor.collectionId(),
                descriptor.currentVersion(), reported, visible, filtered);

        if (visible == 0) {
            // 过滤而非整体拒绝（D4）：集合本身可用，只是这个主体看不到其中任何成员。
            return new CollectionResolution(CollectionResolution.Status.EMPTY_AFTER_ISOLATION,
                    scope, REASON_EMPTY_AFTER_ISOLATION);
        }
        return new CollectionResolution(CollectionResolution.Status.RESOLVED, scope, null);
    }
}
