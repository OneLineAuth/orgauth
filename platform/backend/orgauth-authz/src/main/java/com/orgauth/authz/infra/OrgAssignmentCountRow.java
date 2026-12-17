package com.orgauth.authz.infra;

/**
 * 按组织批量计数的投影：{@code org_unit_id → 当前有效任职数}。
 *
 * <p>计数口径与 {@link OrgAssignmentMapper#selectActiveByOrgUnit} 完全一致：
 * 同一 assignment 只算一次（{@code COUNT(DISTINCT assignment_id)}），避免改岗产生
 * 多版快照行时把一个人算成两个人。</p>
 */
public class OrgAssignmentCountRow {

    private String orgUnitId;
    private Long headcount;

    public String getOrgUnitId() {
        return orgUnitId;
    }

    public void setOrgUnitId(String orgUnitId) {
        this.orgUnitId = orgUnitId;
    }

    public Long getHeadcount() {
        return headcount;
    }

    public void setHeadcount(Long headcount) {
        this.headcount = headcount;
    }
}
