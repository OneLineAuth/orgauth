package com.orgauth.authz.infra;

/**
 * {@code authz_collection_rule} 当前行投影。
 *
 * <p>{@code ruleType} 只有两个机制值（{@code ORG_VIEW_SUBTREE} / {@code ORG_VIEW_DEPTH}）；
 * 业务分类永远进不了这一列（ADR-014 R4 / ADR-016 D1）。</p>
 */
public class CollectionRuleRow {

    private String ruleId;
    private String ruleType;
    private String orgUnitId;
    private String viewId;
    private Integer depth;
    private String ruleValue;

    public String getRuleId() {
        return ruleId;
    }

    public void setRuleId(String ruleId) {
        this.ruleId = ruleId;
    }

    public String getRuleType() {
        return ruleType;
    }

    public void setRuleType(String ruleType) {
        this.ruleType = ruleType;
    }

    public String getOrgUnitId() {
        return orgUnitId;
    }

    public void setOrgUnitId(String orgUnitId) {
        this.orgUnitId = orgUnitId;
    }

    public String getViewId() {
        return viewId;
    }

    public void setViewId(String viewId) {
        this.viewId = viewId;
    }

    public Integer getDepth() {
        return depth;
    }

    public void setDepth(Integer depth) {
        this.depth = depth;
    }

    public String getRuleValue() {
        return ruleValue;
    }

    public void setRuleValue(String ruleValue) {
        this.ruleValue = ruleValue;
    }
}
