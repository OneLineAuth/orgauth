package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 角色影响预览的只读计数（实现见 {@code mapper/RoleImpactMapper.xml}）。
 *
 * <p>四个指标全部只读、只算热行（{@code transaction_to = 'infinity'} 且
 * {@code valid_to = 'infinity'}），只访问 {@code orgauth_authz} 自有表，不跨 schema。</p>
 *
 * <p>快照能力边界：{@code authz_assignment_snapshot} 只覆盖 ASSIGNMENT 载体，
 * ORG_MEMBERSHIP 没有成员快照，取不到 party_id；服务层据此把人数置 null 并写 limitations。</p>
 */
@Mapper
public interface RoleImpactMapper {

    /** 已解析的 ASSIGNMENT 载体去重人数（role_assignment 热行 JOIN 任职快照热行）。 */
    long countAssignedPersons(@Param("tenantId") String tenantId,
                              @Param("roleId") String roleId);

    /** 该角色热行中 ORG_MEMBERSHIP 载体条数；大于 0 时人数指标无法完整解析。 */
    long countHotMembershipCarriers(@Param("tenantId") String tenantId,
                                    @Param("roleId") String roleId);

    /** ASSIGNMENT 载体在任职快照中缺失的条数；大于 0 时人数指标不完整。 */
    long countUnresolvedAssignedCarriers(@Param("tenantId") String tenantId,
                                         @Param("roleId") String roleId);

    /**
     * 该角色全部 ORG_TREE 范围策略覆盖的组织节点数合计。
     *
     * <p>按策略去重后再做 ltree 子树计数；同一策略被多个权限引用时只算一遍，
     * 避免节点数随绑定条数膨胀。</p>
     */
    long countScopeOrgNodes(@Param("tenantId") String tenantId,
                            @Param("roleId") String roleId);

    /** 该角色当前权限数（role_permission 热行）。 */
    long countEffectivePermissions(@Param("tenantId") String tenantId,
                                   @Param("roleId") String roleId);

    /** 范围策略指向已撤销组织的条数：ORG_TREE 锚点不在组织快照当前热行中，按策略去重。 */
    long countOrphanedScopePolicies(@Param("tenantId") String tenantId,
                                    @Param("roleId") String roleId);
}
