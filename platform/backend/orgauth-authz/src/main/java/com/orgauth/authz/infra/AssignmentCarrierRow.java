package com.orgauth.authz.infra;

/**
 * 角色分配列表里 {@code carrier_type=ASSIGNMENT} 行的载体投影。
 *
 * <p>数据只来自 authz 本域 {@code authz_assignment_snapshot}；人员姓名再经
 * ADR-013 R1 登记的共享平台读 {@code orgauth_core.party} 补齐。
 * 不跨业务 domain 直读 org/assign schema。</p>
 */
public class AssignmentCarrierRow {

    private String assignmentId;
    private String partyId;
    private String partyName;
    private String orgUnitId;

    public String getAssignmentId() {
        return assignmentId;
    }

    public void setAssignmentId(String assignmentId) {
        this.assignmentId = assignmentId;
    }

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

    public String getOrgUnitId() {
        return orgUnitId;
    }

    public void setOrgUnitId(String orgUnitId) {
        this.orgUnitId = orgUnitId;
    }
}
