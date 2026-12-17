package com.orgauth.authz.infra;

/**
 * 组织节点只读投影（ADR-013 R12，仅管理侧展示）：
 * id → 编码 / 名称。
 *
 * <p>快照只镜像 {@code org_unit_id}，名称在 org 域；人员任职历史要显示
 * “电厂B检修部”而不是 {@code OU-PLANTB-MAINT}。本投影<b>不得</b>进入判定路径。</p>
 */
public class OrgUnitNameRow {

    private String orgUnitId;
    private String orgCode;
    private String orgName;

    public String getOrgUnitId() {
        return orgUnitId;
    }

    public void setOrgUnitId(String orgUnitId) {
        this.orgUnitId = orgUnitId;
    }

    public String getOrgCode() {
        return orgCode;
    }

    public void setOrgCode(String orgCode) {
        this.orgCode = orgCode;
    }

    public String getOrgName() {
        return orgName;
    }

    public void setOrgName(String orgName) {
        this.orgName = orgName;
    }
}
