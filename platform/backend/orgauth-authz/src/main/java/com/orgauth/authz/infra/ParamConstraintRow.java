package com.orgauth.authz.infra;

/**
 * {@code orgauth_authz.param_constraint} 的行投影（参数约束）。
 *
 * <p><b>为什么把 {@code value_json} 原样取成字符串</b>：约束值的合法形态只有两种
 * （字符串 / 字符串数组），但"形态不对"本身就是要 fail-closed 的情形之一。在 SQL 层
 * 用 {@code jsonb_typeof} 过滤掉非法行，等于把"配置错误"静默变成"没有约束"——
 * 那正好是红线（只能变严）的反面。所以取原文，由
 * {@code ParamConstraintResolver} 判断并给出可解释的拒绝理由。</p>
 */
public class ParamConstraintRow {

    private String constraintId;
    private String policyId;
    private String paramName;
    private String op;
    private String valueJson;

    public String getConstraintId() { return constraintId; }
    public void setConstraintId(String v) { this.constraintId = v; }

    public String getPolicyId() { return policyId; }
    public void setPolicyId(String v) { this.policyId = v; }

    public String getParamName() { return paramName; }
    public void setParamName(String v) { this.paramName = v; }

    public String getOp() { return op; }
    public void setOp(String v) { this.op = v; }

    public String getValueJson() { return valueJson; }
    public void setValueJson(String v) { this.valueJson = v; }
}
