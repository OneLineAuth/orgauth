package com.orgauth.authz.infra;

/**
 * 管理员"切换查看身份"选择器的一行。
 *
 * <p>{@code orgUnitIdsCsv} 是该人员当前全部有效任职的组织（逗号分隔），用于
 * 服务层判断"目标是否落在管理员可见范围内"；{@code primaryOrgUnitId} 只用于展示
 * "主部门"。组织名称不在 authz 快照中镜像，由前端用组织树映射，避免跨 schema 回源。</p>
 */
public class ActAsCandidateRow {

    private String partyId;
    private String partyName;
    private String primaryOrgUnitId;
    private String orgUnitIdsCsv;
    private int assignmentCount;

    public String getPartyId() {
        return partyId;
    }

    public void setPartyId(String partyId) {
        this.partyId = partyId;
    }

    public String getPartyName() {
        return partyName;
    }

    public void setPartyName(String partyName) {
        this.partyName = partyName;
    }

    public String getPrimaryOrgUnitId() {
        return primaryOrgUnitId;
    }

    public void setPrimaryOrgUnitId(String primaryOrgUnitId) {
        this.primaryOrgUnitId = primaryOrgUnitId;
    }

    public String getOrgUnitIdsCsv() {
        return orgUnitIdsCsv;
    }

    public void setOrgUnitIdsCsv(String orgUnitIdsCsv) {
        this.orgUnitIdsCsv = orgUnitIdsCsv;
    }

    public int getAssignmentCount() {
        return assignmentCount;
    }

    public void setAssignmentCount(int assignmentCount) {
        this.assignmentCount = assignmentCount;
    }
}
