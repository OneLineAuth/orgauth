package com.orgauth.authz.infra;

/** 组织节点 → 隔离单元 的物化对（只读 {@code authz_org_isolation_snapshot}）。 */
public class OrgIsolationRow {

    private String orgUnitId;
    private String isolationUnitId;

    public String getOrgUnitId() {
        return orgUnitId;
    }

    public void setOrgUnitId(String orgUnitId) {
        this.orgUnitId = orgUnitId;
    }

    public String getIsolationUnitId() {
        return isolationUnitId;
    }

    public void setIsolationUnitId(String isolationUnitId) {
        this.isolationUnitId = isolationUnitId;
    }
}
