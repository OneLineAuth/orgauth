package com.orgauth.authz.infra;

/**
 * 组织节点在判定快照里的"当前隔离单元"（ADR-015 D3）。
 *
 * <p>只读 {@code orgauth_authz.authz_org_isolation_snapshot} 的当前行；
 * {@code isolationPath} 是 ltree 的文本形式，仅用于穿透授权的向下包含校验，
 * 判定路径不得据此递归组织树。</p>
 */
public class IsolationUnitRow {

    private String isolationUnitId;
    private String isolationPath;

    public String getIsolationUnitId() {
        return isolationUnitId;
    }

    public void setIsolationUnitId(String isolationUnitId) {
        this.isolationUnitId = isolationUnitId;
    }

    public String getIsolationPath() {
        return isolationPath;
    }

    public void setIsolationPath(String isolationPath) {
        this.isolationPath = isolationPath;
    }
}
