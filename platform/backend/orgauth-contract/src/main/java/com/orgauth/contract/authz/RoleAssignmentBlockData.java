package com.orgauth.contract.authz;

/**
 * 停用角色被未闭合分配关系阻断时，{@code TS-ROLE-1001} 的响应 {@code data}。
 *
 * <p>只给计数，不给载体明细：前端此时要做的是提示"还有 N 条分配没回收"，
 * 具体是哪些任职可在角色详情里查看；把整份载体列表塞进 409 会让错误体变成业务查询。</p>
 */
public record RoleAssignmentBlockData(
        /** 该角色当前未闭合的 role_assignment 行数 */
        int assignmentCount
) {
}
