package com.orgauth.contract.org;

/**
 * 编码冲突时 409 响应体 {@code data} 的内容 —— 契约 §3：
 * {@code { "conflict_field": "org_code", "existing_org_name": "..." }}。
 *
 * <p>为什么给 existing_org_name 而不只是给 id：
 * HR 建部门时看到"OU-001 已存在"是没法判断的 —— 是历史撤销的？还是别的部门的？
 * 给出既有名称，才能在表单里直接内联提示"该编码已被『研发一部』占用"。
 */
public record OrgConflictData(
        /** 冲突字段，目前只有 org_code */
        String conflictField,
        /** 已占用该编码的组织名称（用于表单内联提示） */
        String existingOrgName
) {
}
