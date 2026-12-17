package com.orgauth.authz.infra;

/**
 * 岗位只读投影（ADR-013 R10，仅管理侧展示）：
 * id → 编码 / 名称 / 所属组织。
 */
public class PositionNameRow {

    private String positionId;
    private String positionCode;
    private String positionName;
    private String orgUnitId;

    public String getPositionId() {
        return positionId;
    }

    public void setPositionId(String positionId) {
        this.positionId = positionId;
    }

    public String getPositionCode() {
        return positionCode;
    }

    public void setPositionCode(String positionCode) {
        this.positionCode = positionCode;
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
}
