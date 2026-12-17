package com.orgauth.authz.domain;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.TemporalEntity;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 角色-功能权限关系（{@code orgauth_authz.role_permission}）—— 双时态实体。
 *
 * <p><b>关系为什么也要走时态仓储：</b>冻结包 §3.1 把 role_permission 列为时态表。
 * "授予"永远是新版本行；"回收"是闭合旧行。即使业务列（role_id / permission_id）
 * 在关系生命周期内不可变，写入也必须经过 {@code TemporalRepository.insert}，
 * 由内核统一填写 valid/transaction 四轴与审计列——手工拼 INSERT 会绕过这层不变量。</p>
 *
 * <p>本实体只承载"新授予"一种形态；版本推进与闭合由
 * {@link com.orgauth.common.temporal.AbstractTemporalRepository} 负责。</p>
 */
public class RolePermission extends TemporalEntity {

    private String roleId;
    private String permissionId;

    /** MyBatis 需要无参构造；业务代码请用 {@link #create}。 */
    public RolePermission() {
    }

    /**
     * 新建一条授予关系（version_no 由仓储强制为 1）。
     *
     * @param id           关系 ID（雪花字符串，主键之一）
     * @param roleId       目标角色
     * @param permissionId 被授予的权限项
     */
    public static RolePermission create(String id, String roleId, String permissionId) {
        RolePermission row = new RolePermission();
        row.setId(id);
        row.roleId = roleId;
        row.permissionId = permissionId;
        row.assertInvariants();
        return row;
    }

    private void assertInvariants() {
        require(getId(), "role_permission_id");
        require(roleId, "role_id");
        require(permissionId, "permission_id");
    }

    private static void require(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, field + " 不能为空");
        }
    }

    /** 列快照：key 与 {@code orgauth.temporal.tables.role_permission.*} 配置逐列一致。 */
    @Override
    public Map<String, Object> columnSnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>(super.columnSnapshot());
        snapshot.put("role_permission_id", getId());
        snapshot.put("role_id", roleId);
        snapshot.put("permission_id", permissionId);
        return snapshot;
    }

    public String getRoleId() {
        return roleId;
    }

    public void setRoleId(String roleId) {
        this.roleId = roleId;
    }

    public String getPermissionId() {
        return permissionId;
    }

    public void setPermissionId(String permissionId) {
        this.permissionId = permissionId;
    }
}
