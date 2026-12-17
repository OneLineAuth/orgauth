package com.orgauth.contract.org;

/** 组织层级快照的一行版本（path/depth + 双时态四列）。 */
public record OrgHierarchySnapshotRow(
        int versionNo,
        String hierarchyId,
        String viewId,
        String parentId,
        String childId,
        String path,
        int depth,
        String recordStatus,
        String validFrom,
        String validTo,
        String transactionFrom,
        String transactionTo
) {
}
