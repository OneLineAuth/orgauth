package com.orgauth.org.infra;

/**
 * 组织树查询的行投影（infra 层内部用）。
 *
 * <p>为什么不直接用 {@code OrgUnit} 领域实体：树接口需要的是"层级 + 节点摘要"的联表结果，
 * 拼成领域实体会让 org_unit 的时态语义泄漏到层级查询里（两个实体各有自己的 valid 窗口）。
 * 投影只承载"这一层要展示什么"，由 app 层再转成对外视图。</p>
 */
public class OrgTreeNodeRow {

    private String childId;
    private String parentId;
    private String path;
    private Integer depth;
    private String orgCode;
    private String orgName;
    private String orgNature;
    private String lifecycleStatus;
    private Boolean hasChildren;

    public String getChildId() {
        return childId;
    }

    public void setChildId(String childId) {
        this.childId = childId;
    }

    public String getParentId() {
        return parentId;
    }

    public void setParentId(String parentId) {
        this.parentId = parentId;
    }

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public Integer getDepth() {
        return depth;
    }

    public void setDepth(Integer depth) {
        this.depth = depth;
    }

    public String getOrgCode() {
        return orgCode;
    }

    public void setOrgCode(String orgCode) {
        this.orgCode = orgCode;
    }

    public String getOrgName() {
        return orgName;
    }

    public void setOrgName(String orgName) {
        this.orgName = orgName;
    }

    public String getOrgNature() {
        return orgNature;
    }

    public void setOrgNature(String orgNature) {
        this.orgNature = orgNature;
    }

    public String getLifecycleStatus() {
        return lifecycleStatus;
    }

    public void setLifecycleStatus(String lifecycleStatus) {
        this.lifecycleStatus = lifecycleStatus;
    }

    public Boolean getHasChildren() {
        return hasChildren;
    }

    public void setHasChildren(Boolean hasChildren) {
        this.hasChildren = hasChildren;
    }
}
