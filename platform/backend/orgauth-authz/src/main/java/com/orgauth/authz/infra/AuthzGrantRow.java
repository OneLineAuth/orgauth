package com.orgauth.authz.infra;

/**
 * 一条"授权事实"的投影：某人在某时刻、因某个角色、因某条范围策略而获得某权限。
 *
 * <p>为什么用扁平行而不是嵌套对象：一次鉴权要"人员 → 任职 → 角色 → 权限 → 范围策略"
 * 五表联查，返回的本来就是笛卡尔展开后的行。在 SQL 里拼成嵌套结构会引入
 * 额外的聚合与排序成本，而 /check 的预算是 50ms。</p>
 */
public class AuthzGrantRow {

    private String roleCode;
    private String roleId;
    private String scopeType;
    private String permissionCode;
    private String permissionId;
    private String policyId;
    private String scopeRuleType;
    /** scope_policy.scope_rule_value 的原始 JSON 文本。 */
    private String scopeRuleValue;
    private String viewId;
    /** 授权关系（role_assignment）ID：时间窗规则挂在关系上，同一条关系可能展开成多行。 */
    private String roleAssignmentId;
    /** 授权关系上的周期性时间窗 JSON 原文（V32）；NULL = 无时间窗，行为同 v1.2。 */
    private String timeWindow;

    public String getRoleCode() {
        return roleCode;
    }

    public void setRoleCode(String roleCode) {
        this.roleCode = roleCode;
    }

    public String getRoleId() {
        return roleId;
    }

    public void setRoleId(String roleId) {
        this.roleId = roleId;
    }

    public String getScopeType() {
        return scopeType;
    }

    public void setScopeType(String scopeType) {
        this.scopeType = scopeType;
    }

    public String getPermissionCode() {
        return permissionCode;
    }

    public void setPermissionCode(String permissionCode) {
        this.permissionCode = permissionCode;
    }

    public String getPermissionId() {
        return permissionId;
    }

    public void setPermissionId(String permissionId) {
        this.permissionId = permissionId;
    }

    public String getPolicyId() {
        return policyId;
    }

    public void setPolicyId(String policyId) {
        this.policyId = policyId;
    }

    public String getScopeRuleType() {
        return scopeRuleType;
    }

    public void setScopeRuleType(String scopeRuleType) {
        this.scopeRuleType = scopeRuleType;
    }

    public String getScopeRuleValue() {
        return scopeRuleValue;
    }

    public void setScopeRuleValue(String scopeRuleValue) {
        this.scopeRuleValue = scopeRuleValue;
    }

    public String getViewId() {
        return viewId;
    }

    public void setViewId(String viewId) {
        this.viewId = viewId;
    }

    public String getRoleAssignmentId() {
        return roleAssignmentId;
    }

    public void setRoleAssignmentId(String roleAssignmentId) {
        this.roleAssignmentId = roleAssignmentId;
    }

    public String getTimeWindow() {
        return timeWindow;
    }

    public void setTimeWindow(String timeWindow) {
        this.timeWindow = timeWindow;
    }
}
