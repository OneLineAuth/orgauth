package com.orgauth.authz.infra;

import java.time.Instant;

/**
 * {@code authz_assignment_snapshot} 的"按组织查当前任职"投影。
 *
 * <p>人员姓名从 {@code orgauth_core.party} 取——core 是平台共享内核，authz 已有读
 * {@code orgauth_core.tenant} 的先例；岗位只取快照镜像的 {@code position_id}，
 * 名称由服务层按 ADR-013 R10 管理侧只读补齐。组织名仍不跨业务 domain 直读。</p>
 */
public class OrgAssignmentRow {

    private String assignmentId;
    private String partyId;
    private String partyName;
    private String orgUnitId;
    /**
     * 岗位 ID（快照只镜像此字段，名称由服务层按 ADR-013 R10 批量补齐）。
     * 空岗位授权时为 null。
     */
    private String positionId;
    private boolean primary;
    private Instant validFrom;
    private Instant validTo;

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

    public String getPositionId() {
        return positionId;
    }

    public void setPositionId(String positionId) {
        this.positionId = positionId;
    }

    public boolean isPrimary() {
        return primary;
    }

    public void setPrimary(boolean primary) {
        this.primary = primary;
    }

    public Instant getValidFrom() {
        return validFrom;
    }

    public void setValidFrom(Instant validFrom) {
        this.validFrom = validFrom;
    }

    public Instant getValidTo() {
        return validTo;
    }

    public void setValidTo(Instant validTo) {
        this.validTo = validTo;
    }
}
