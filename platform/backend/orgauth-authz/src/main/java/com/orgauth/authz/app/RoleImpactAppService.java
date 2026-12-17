package com.orgauth.authz.app;

import com.orgauth.authz.infra.RoleAdminMapper;
import com.orgauth.authz.infra.RoleImpactMapper;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.tenant.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

/**
 * 角色影响预览（只读）。
 *
 * <p>用于策略保存前给管理员看"这个角色一动会波及多少人、多少组织节点、多少权限"。
 * 四个指标全部来自 {@link RoleImpactMapper} 的只读计数，方法本身不写库，也不递增
 * {@code policy_version}——预览不是变更。</p>
 *
 * <p>只读 authz 自有快照：人数只能解析 ASSIGNMENT 载体；ORG_MEMBERSHIP 没有成员快照，
 * 或 ASSIGNMENT 在快照中缺失时，人数置 null 并在 {@code limitations} 里说明，不跨 schema 凑数。</p>
 */
@Service
public class RoleImpactAppService {

    private final RoleAdminMapper roleAdminMapper;
    private final RoleImpactMapper impactMapper;

    public RoleImpactAppService(RoleAdminMapper roleAdminMapper, RoleImpactMapper impactMapper) {
        this.roleAdminMapper = roleAdminMapper;
        this.impactMapper = impactMapper;
    }

    /**
     * 计算角色影响面。
     *
     * <p>角色按启用态解析：停用角色不再产生新授权，预览直接按不存在处理，
     * 与写路径的 {@code requireRole} 口径保持一致。</p>
     */
    @Transactional(readOnly = true)
    public RoleImpactView impact(String roleCode) {
        String tenantId = TenantContext.require();
        String roleId = roleAdminMapper.selectRoleIdByCode(tenantId, roleCode);
        if (roleId == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "角色不存在或已停用：" + roleCode);
        }

        Long assignedPersonCount = impactMapper.countAssignedPersons(tenantId, roleId);
        List<String> limitations = new ArrayList<>();

        long membershipCarriers = impactMapper.countHotMembershipCarriers(tenantId, roleId);
        if (membershipCarriers > 0) {
            assignedPersonCount = null;
            limitations.add("ORG_MEMBERSHIP 载体缺少成员快照，assigned_person_count 无法解析 party_id（"
                    + membershipCarriers + " 条热分配未计入）");
        }

        long unresolvedAssignments = impactMapper.countUnresolvedAssignedCarriers(tenantId, roleId);
        if (unresolvedAssignments > 0) {
            assignedPersonCount = null;
            limitations.add("有 " + unresolvedAssignments
                    + " 个 ASSIGNMENT 载体不在任职快照中，assigned_person_count 不完整");
        }

        return new RoleImpactView(
                roleCode,
                assignedPersonCount,
                impactMapper.countScopeOrgNodes(tenantId, roleId),
                impactMapper.countEffectivePermissions(tenantId, roleId),
                impactMapper.countOrphanedScopePolicies(tenantId, roleId),
                List.copyOf(limitations));
    }

    /**
     * 影响预览视图。
     *
     * @param assignedPersonCount 当前持有该角色的去重人数；快照缺数据时为 null
     * @param scopeOrgNodeCount   ORG_TREE 范围策略覆盖的组织节点数合计
     * @param permissionCount     当前权限数
     * @param scopeOrphanedCount  范围策略指向已撤销组织的条数
     * @param limitations         指标降级说明；为空表示四个指标均可完整计算
     */
    public record RoleImpactView(String roleCode, Long assignedPersonCount, Long scopeOrgNodeCount,
                                 Long permissionCount, Long scopeOrphanedCount, List<String> limitations) {
    }
}
