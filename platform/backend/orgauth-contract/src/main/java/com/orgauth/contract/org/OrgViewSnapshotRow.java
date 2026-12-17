package com.orgauth.contract.org;

/** TD-007 四步编排：org_view_definition 的 authz 本地快照行。 */
public record OrgViewSnapshotRow(
        String viewId,
        String viewCode,
        String viewName,
        boolean isActive
) {
}
