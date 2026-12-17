package com.orgauth.authz.infra;

/** 保存 POSITION 授权前的岗位校验行（ADR-013 R10，仅管理侧）。 */
public class PositionRefLookupRow {

    private String positionId;
    private String positionName;
    private String orgUnitId;
    private boolean active;

    public String getPositionId() {
        return positionId;
    }

    public void setPositionId(String positionId) {
        this.positionId = positionId;
    }

    public String getPositionName() {
        return positionName;
    }

    public void setPositionName(String positionName) {
        this.positionName = positionName;
    }

    public String getOrgUnitId() {
        return orgUnitId;
    }

    public void setOrgUnitId(String orgUnitId) {
        this.orgUnitId = orgUnitId;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }
}
