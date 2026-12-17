package com.orgauth.org.app;

import com.orgauth.org.infra.OrgTreeNodeRow;

/**
 * 组织树节点视图（app 层 DTO）。
 *
 * <p><b>刻意不暴露 path</b>（ADR-009）：path 的 label 是 org_unit_id，属于内部索引结构；
 * 前端按 {@code parent_id} 建树即可。把 path 放进契约会把"内部编码方案"变成对外承诺，
 * 以后想改就得做兼容。</p>
 */
public record OrgTreeNodeView(
        String orgUnitId,
        String parentId,
        int depth,
        String orgCode,
        String orgName,
        String orgNature,
        String lifecycleStatus,
        boolean hasChildren,
        boolean readonly
) {

    public static OrgTreeNodeView of(OrgTreeNodeRow row) {
        return new OrgTreeNodeView(
                row.getChildId(),
                row.getParentId(),
                row.getDepth() == null ? 1 : row.getDepth(),
                row.getOrgCode(),
                row.getOrgName(),
                row.getOrgNature(),
                row.getLifecycleStatus(),
                Boolean.TRUE.equals(row.getHasChildren()),
                // 已撤销的节点在界面上只读（前端据此置灰）
                "DISSOLVED".equals(row.getLifecycleStatus()));
    }
}
