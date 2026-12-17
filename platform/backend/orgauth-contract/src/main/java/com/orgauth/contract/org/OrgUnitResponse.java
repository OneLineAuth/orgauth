package com.orgauth.contract.org;

import java.time.Instant;
import java.util.Map;

/**
 * 组织单元详情（GET /api/v1/org-units/{id}）。
 *
 * <p>契约 §3 只约定"节点详情 + 负责人 + 多段任职摘要 + 矩阵汇报关系（v1.0 只读）"，
 * 未冻结逐字段名。这里取 OrgTreeNode 的字段集 + 详情需要的时态/法人/负责人字段，
 * 任职摘要与矩阵汇报关系尚未建模，先留 TODO 而不塞半成品字段。
 *
 * <p>时态字段出现在<b>响应</b>是允许的（读侧事实），但请求 DTO 里一个都没有 —— 读模型与写模型有意不对称。
 * validTo 为 null 表示"至今"：不把 Instant.MAX 抛给前端（前端会渲染成 +1000000000 年）。
 */
public record OrgUnitResponse(
        String orgUnitId,
        String tenantId,
        int versionNo,

        String orgCode,
        String orgName,
        /** EMPLOYMENT / VIRTUAL / HYBRID */
        String orgNature,
        /** NORMAL / FROZEN / DISSOLVED */
        String lifecycleStatus,
        /** PLANNED / ACTIVE / SUPERSEDED */
        String recordStatus,

        /** 来自 org_hierarchy；org_unit 表本身没有该列 */
        String parentId,
        Integer depth,

        String legalEntityId,
        String legalEntityName,
        String leaderPartyId,
        String leaderName,
        Long headcount,

        Instant validFrom,
        /** null 表示"至今" */
        Instant validTo,
        Instant transactionFrom,
        Map<String, Object> ext,

        /** 历史态 / 计划态为 true，前端据此禁用操作（契约 §2 的 is_readonly） */
        boolean isReadonly
) {
}
