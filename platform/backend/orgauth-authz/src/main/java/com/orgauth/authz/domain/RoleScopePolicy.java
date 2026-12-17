package com.orgauth.authz.domain;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.TemporalEntity;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 角色-数据范围策略关系（{@code orgauth_authz.role_scope_policy}）—— 双时态实体。
 *
 * <p>{@code permissionId} 可空：为空表示该策略作用于角色的全部权限（冻结包 AUTHZ-06）。
 * 复制角色时必须原样保留这个"空 = 全部"的语义，不能因为方便而补一个具体权限，
 * 否则复制后的角色会从"全部权限受限"悄悄变成"仅某权限受限"。</p>
 */
public class RoleScopePolicy extends TemporalEntity {

    private String roleId;
    private String policyId;
    private String permissionId;

    /** MyBatis 需要无参构造；业务代码请用 {@link #create}。 */
    public RoleScopePolicy() {
    }

    /**
     * 新建一条角色-策略绑定（version_no 由仓储强制为 1）。
     *
     * @param permissionId 可空，空表示作用于该角色全部权限
     */
    public static RoleScopePolicy create(String id, String roleId, String policyId, String permissionId) {
        RoleScopePolicy row = new RoleScopePolicy();
        row.setId(id);
        row.roleId = roleId;
        row.policyId = policyId;
        row.permissionId = permissionId;
        row.assertInvariants();
        return row;
    }

    private void assertInvariants() {
        require(getId(), "role_scope_policy_id");
        require(roleId, "role_id");
        require(policyId, "policy_id");
    }

    private static void require(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, field + " 不能为空");
        }
    }

    /** 列快照：key 与 {@code orgauth.temporal.tables.role_scope_policy.*} 配置逐列一致。 */
    @Override
    public Map<String, Object> columnSnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>(super.columnSnapshot());
        snapshot.put("role_scope_policy_id", getId());
        snapshot.put("role_id", roleId);
        snapshot.put("policy_id", policyId);
        snapshot.put("permission_id", permissionId);
        return snapshot;
    }

    public String getRoleId() {
        return roleId;
    }

    public void setRoleId(String roleId) {
        this.roleId = roleId;
    }

    public String getPolicyId() {
        return policyId;
    }

    public void setPolicyId(String policyId) {
        this.policyId = policyId;
    }

    public String getPermissionId() {
        return permissionId;
    }

    public void setPermissionId(String permissionId) {
        this.permissionId = permissionId;
    }
}
