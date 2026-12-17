package com.orgauth.authz.infra;

/**
 * 一条字段级访问规则的读取投影（V33 {@code orgauth_authz.field_access_rule}）。
 *
 * <p>只投影判定需要的列：{@code resource_type / field_pattern / access}。
 * <b>不投影 created_by 等审计列</b>：判定热路径不需要它们，少读一列就少一次 cache miss；
 * 审计排障走管理端查询，不要塞进 /check。</p>
 *
 * <p>{@code fieldPattern} 是客户写在数据行里的字段模式，内核不解释其业务含义，
 * 只做原样回带与冲突合成。代码里不存在任何具体字段名。</p>
 */
public class FieldAccessRuleRow {

    private String resourceType;
    private String fieldPattern;
    private String access;

    public String getResourceType() {
        return resourceType;
    }

    public void setResourceType(String resourceType) {
        this.resourceType = resourceType;
    }

    public String getFieldPattern() {
        return fieldPattern;
    }

    public void setFieldPattern(String fieldPattern) {
        this.fieldPattern = fieldPattern;
    }

    public String getAccess() {
        return access;
    }

    public void setAccess(String access) {
        this.access = access;
    }
}
