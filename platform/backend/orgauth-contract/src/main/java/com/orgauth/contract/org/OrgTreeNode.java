package com.orgauth.contract.org;

/**
 * 组织树节点 —— 契约 §2 冻结的 12 个字段，**一个不多一个不少，禁止 children 嵌套**。
 *
 * <p><b>为什么刻意不提供 children</b>：
 * 万级节点一次性嵌套返回会把前端 Vue 响应式对象撑爆（el-tree 会卡死，规范 §6 已明确不用它硬扛）。
 * 契约用 {@code has_children} + {@code parent_id} 支持懒加载，前端自己拼树；
 * 嵌套结构一旦进了契约，后续想改懒加载就是 breaking change。所以这里从第一天就不给。
 *
 * <p>{@code position_count} 是"在职人数"，需要跨 assign 域聚合。
 * 本骨架不实现聚合（避免跨域 JOIN，规范 §5/R3），先返回 0 并在 README 标注 TODO。
 *
 * <p>{@code is_readonly}：历史态（as_known_at 查询命中已被覆盖的认知）与计划态（PLANNED）必须为 true，
 * 前端据此禁用"编辑/撤销/发起变更"按钮。它是服务端算出来的，不能让前端自己按 record_status 推断 ——
 * 否则前端漏判一个分支就是一次越权写。
 */
public record OrgTreeNode(
        String orgUnitId,
        String orgCode,
        String orgName,
        String orgNature,
        String lifecycleStatus,
        String recordStatus,
        String parentId,
        int depth,
        boolean hasChildren,
        long positionCount,
        String legalEntityName,
        boolean isReadonly
) {
}
