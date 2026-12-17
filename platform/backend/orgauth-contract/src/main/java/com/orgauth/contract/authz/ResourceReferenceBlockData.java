package com.orgauth.contract.authz;

/**
 * 停用资源被生效中的角色权限引用时，{@code TS-RES-1002} 的响应 {@code data}。
 *
 * <p>只给引用计数，不给 role_permission 明细：前端此步要提示"还有 N 条授权引用，
 * 请先回收"，具体是哪些角色可在角色详情里查。把整份引用列表塞进 409 会把错误体变成业务查询。</p>
 */
public record ResourceReferenceBlockData(
        /** 引用该资源下权限的、未闭合（生效中）的 role_permission 行数 */
        int rolePermissionCount
) {
}
