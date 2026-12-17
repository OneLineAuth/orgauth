package com.orgauth.sdk;

/**
 * 字段策略中的一个条目（契约 v1.3 S3）。
 *
 * @param field  客户声明的字段模式原文；SDK 不解释业务含义，只按字符串匹配
 * @param access 机制值；null 按 {@link FieldAccess#HIDDEN} 处理
 */
public record FieldPolicyEntry(String field, FieldAccess access) {

    public FieldPolicyEntry {
        if (field == null || field.isBlank()) {
            throw new IllegalArgumentException("field_policy.fields[].field 不能为空");
        }
        access = access == null ? FieldAccess.HIDDEN : access;
    }
}
