package com.orgauth.authz.infra;

import java.time.Instant;

/**
 * {@code orgauth_authz.authz_assignment_snapshot} 的行投影（任职会话解析用）。
 *
 * <p>只投影解析需要的列：双时态四列用于判定有效性，{@code legal_entity_id}/{@code org_unit_id}
 * 用于回填 {@code subject_context}。{@code version_no} 用于同任职多版本时取最新一版。</p>
 *
 * <p><b>为什么不用 {@code AuthzGrantRow} 扩展</b>：授权事实与任职会话是两类问题，
 * 混在一个投影里会让"授权查询"和"任职解析"的字段互相污染，也让 mapper 既有语义被迫改变。</p>
 */
public class AssignmentSnapshotRow {

    private String assignmentId;
    private String partyId;
    private String orgUnitId;
    private String legalEntityId;
    /** ADR-019 / V35：会话任职的岗位ID（可空）。为空 = 该任职无岗位授权来源。 */
    private String positionId;
    private boolean primary;
    private int versionNo;
    private Instant validFrom;
    private Instant validTo;
    private Instant transactionFrom;
    private Instant transactionTo;

    /**
     * 契约 v2.0 §2-P4：valid 轴与 transaction 轴必须同时成立。
     * 缺任意一条轴就会"用今天的任职判历史问题"，这是禁止回落的另一面。
     */
    public boolean effectiveAt(Instant asOf, Instant asKnownAt) {
        return validFrom != null && validTo != null && transactionFrom != null && transactionTo != null
                && !asOf.isBefore(validFrom) && asOf.isBefore(validTo)
                && !asKnownAt.isBefore(transactionFrom) && asKnownAt.isBefore(transactionTo);
    }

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

    public String getOrgUnitId() {
        return orgUnitId;
    }

    public void setOrgUnitId(String orgUnitId) {
        this.orgUnitId = orgUnitId;
    }

    public String getLegalEntityId() {
        return legalEntityId;
    }

    public void setLegalEntityId(String legalEntityId) {
        this.legalEntityId = legalEntityId;
    }

    public String getPositionId() {
        return positionId;
    }

    public void setPositionId(String positionId) {
        this.positionId = positionId;
    }

    /** 是否主职：仅代看会话在"多条有效任职"时用于确定默认任职，普通 /check 不得回落它。 */
    public boolean isPrimary() {
        return primary;
    }

    public void setPrimary(boolean primary) {
        this.primary = primary;
    }

    public int getVersionNo() {
        return versionNo;
    }

    public void setVersionNo(int versionNo) {
        this.versionNo = versionNo;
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

    public Instant getTransactionFrom() {
        return transactionFrom;
    }

    public void setTransactionFrom(Instant transactionFrom) {
        this.transactionFrom = transactionFrom;
    }

    public Instant getTransactionTo() {
        return transactionTo;
    }

    public void setTransactionTo(Instant transactionTo) {
        this.transactionTo = transactionTo;
    }
}
