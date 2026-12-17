package com.orgauth.authz.infra;

import java.time.Instant;

/**
 * {@code role_assignment} 的列表 / 回收投影。
 *
 * <p>只投影控制台需要的列：载体、双时态四列中的业务时间与认知时间、创建时间。
 * {@code valid_to} / {@code transaction_to} 的 {@code 'infinity'} 由
 * {@code TemporalInstantTypeHandler} 还原成 {@link Instant#MAX}，服务层据此判断是否闭合；
 * 不要在这里提前把 infinity 变成 null，否则"未闭合"与"没查到"会混为一谈。</p>
 *
 * <p>party/org 的名称不来自本表：它们是快照字段或共享平台表，SQL 里已做 LEFT JOIN，
 * 取不到就是 null，不做任何编造。</p>
 */
public class RoleAssignmentRow {

    private String assignmentId;
    private String carrierType;
    private String carrierId;
    private String partyId;
    private String partyName;
    private String orgUnitId;
    private Instant effectiveFrom;
    private Instant effectiveTo;
    private Instant transactionTo;
    private Instant createdAt;

    public String getAssignmentId() {
        return assignmentId;
    }

    public void setAssignmentId(String assignmentId) {
        this.assignmentId = assignmentId;
    }

    public String getCarrierType() {
        return carrierType;
    }

    public void setCarrierType(String carrierType) {
        this.carrierType = carrierType;
    }

    public String getCarrierId() {
        return carrierId;
    }

    public void setCarrierId(String carrierId) {
        this.carrierId = carrierId;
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

    public Instant getEffectiveFrom() {
        return effectiveFrom;
    }

    public void setEffectiveFrom(Instant effectiveFrom) {
        this.effectiveFrom = effectiveFrom;
    }

    public Instant getEffectiveTo() {
        return effectiveTo;
    }

    public void setEffectiveTo(Instant effectiveTo) {
        this.effectiveTo = effectiveTo;
    }

    public Instant getTransactionTo() {
        return transactionTo;
    }

    public void setTransactionTo(Instant transactionTo) {
        this.transactionTo = transactionTo;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
