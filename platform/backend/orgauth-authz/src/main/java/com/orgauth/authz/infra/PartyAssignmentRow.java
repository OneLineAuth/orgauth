package com.orgauth.authz.infra;

import java.time.Instant;

/**
 * {@code authz_assignment_snapshot} 的任职投影（按 party_id 查，供角色分配选任职）。
 *
 * <p>快照里只有 {@code org_unit_id}，没有组织名与岗位名；名称列在 org 域，
 * 按 TD-007 的约束 authz 不跨业务 domain 直读，因此本投影不假装有名称，
 * 由服务层明确返回 null。</p>
 */
public class PartyAssignmentRow {

    private String assignmentId;
    private String orgUnitId;
    /** ADR-019 / V35：快照镜像的岗位ID（可空）。名称由 PositionLookupMapper 按 R10 批量取。 */
    private String positionId;
    private Instant validFrom;
    private Instant validTo;

    public String getAssignmentId() {
        return assignmentId;
    }

    public void setAssignmentId(String assignmentId) {
        this.assignmentId = assignmentId;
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
