package com.orgauth.assign.infra;

/** MyBatis 读模型：人员 + 当前主职。 */
public class PersonRow {

    private String partyId;
    private String partyCode;
    private String name;
    private boolean active;
    private String primaryAssignmentId;
    private String primaryOrgUnitId;
    /**
     * 主部门名称（ADR-013 R13：assign 只读 orgauth_org.org_unit 当前行，仅管理侧展示）。
     * 前端不再用“当前视图组织树”反查，切视图后也能显示名称。
     */
    private String primaryOrgUnitName;
    private String primaryAssignmentType;
    /** ADR-019：当前主职的岗位 ID（可空 = 无岗位授权来源）。 */
    private String primaryPositionId;
    /** 岗位名称（org.position 只读；仅展示，不参与判定）。 */
    private String primaryPositionName;
    /** 当前有效任职条数（valid 窗口覆盖 now 且未闭合）：含兼职，空岗位也算一条。 */
    private int activeAssignmentCount;
    /** 全部已开始的任职条数（含已结束，按 assignment 去重）：用于“任职历史”说明。 */
    private int assignmentHistoryCount;

    public String getPartyId() { return partyId; }
    public void setPartyId(String partyId) { this.partyId = partyId; }

    public String getPartyCode() { return partyCode; }
    public void setPartyCode(String partyCode) { this.partyCode = partyCode; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public boolean isActive() { return active; }
    public void setActive(boolean active) { this.active = active; }

    public String getPrimaryAssignmentId() { return primaryAssignmentId; }
    public void setPrimaryAssignmentId(String primaryAssignmentId) { this.primaryAssignmentId = primaryAssignmentId; }

    public String getPrimaryOrgUnitId() { return primaryOrgUnitId; }
    public void setPrimaryOrgUnitId(String primaryOrgUnitId) { this.primaryOrgUnitId = primaryOrgUnitId; }

    public String getPrimaryOrgUnitName() { return primaryOrgUnitName; }
    public void setPrimaryOrgUnitName(String primaryOrgUnitName) { this.primaryOrgUnitName = primaryOrgUnitName; }

    public String getPrimaryAssignmentType() { return primaryAssignmentType; }
    public void setPrimaryAssignmentType(String primaryAssignmentType) { this.primaryAssignmentType = primaryAssignmentType; }

    public String getPrimaryPositionId() { return primaryPositionId; }
    public void setPrimaryPositionId(String primaryPositionId) { this.primaryPositionId = primaryPositionId; }

    public String getPrimaryPositionName() { return primaryPositionName; }
    public void setPrimaryPositionName(String primaryPositionName) { this.primaryPositionName = primaryPositionName; }

    public int getActiveAssignmentCount() { return activeAssignmentCount; }
    public void setActiveAssignmentCount(int activeAssignmentCount) { this.activeAssignmentCount = activeAssignmentCount; }

    public int getAssignmentHistoryCount() { return assignmentHistoryCount; }
    public void setAssignmentHistoryCount(int assignmentHistoryCount) { this.assignmentHistoryCount = assignmentHistoryCount; }
}
