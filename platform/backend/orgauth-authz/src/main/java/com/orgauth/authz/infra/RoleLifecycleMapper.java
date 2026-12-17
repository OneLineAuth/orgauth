package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 角色生命周期的写入与"复制源"读取。
 *
 * <p><b>边界</b>：{@code role} 是非时态表，新增角色直接 INSERT 是允许的；
 * {@code role_permission / role_scope_policy} 是时态表，本 Mapper 只提供
 * <b>只读</b>热行查询，写入一律走 {@code RolePermissionRepository#insert} /
 * {@code RoleScopePolicyRepository#insert}——不在这里手写时态 INSERT。</p>
 *
 * <p><b>为什么热行查询要同时判两列</b>：{@code transaction_to} 未闭合表示系统当前仍认为
 * 这条关系存在，{@code valid_to} 未闭合表示业务上尚未失效。只判一列会把"业务上已失效
 * 但尚未被系统闭合"的历史行复制到新角色，造成复制后权限数多于源角色。</p>
 */
@Mapper
public interface RoleLifecycleMapper {

    /** 编码是否已被占用（含已停用角色：唯一约束是永久的，编码不可回收）。 */
    @Select("""
            SELECT count(1) FROM orgauth_authz.role
            WHERE tenant_id = #{tenantId} AND role_code = #{roleCode}
            """)
    int countRoleByCode(@Param("tenantId") String tenantId, @Param("roleCode") String roleCode);

    /** 新增角色：默认启用（{@code is_active = TRUE}），不自动授予任何权限。 */
    @Insert("""
            INSERT INTO orgauth_authz.role
                (role_id, tenant_id, role_code, role_name, scope_type, is_active,
                 created_by, created_at, updated_by, updated_at)
            VALUES
                (#{id}, #{tenantId}, #{roleCode}, #{roleName}, #{scopeType}, TRUE,
                 #{actorId}, #{now}, #{actorId}, #{now})
            """)
    int insertRole(@Param("id") String id,
                   @Param("tenantId") String tenantId,
                   @Param("roleCode") String roleCode,
                   @Param("roleName") String roleName,
                   @Param("scopeType") String scopeType,
                   @Param("actorId") String actorId,
                   @Param("now") Instant now);

    /**
     * 源角色当前生效的权限 ID 列表（只取热行）。
     *
     * <p>不返回版本号/历史行：复制语义是"当前权限集合"，不是"版本链搬家"。</p>
     */
    @Select("""
            SELECT rp.permission_id
              FROM orgauth_authz.role_permission rp
             WHERE rp.tenant_id = #{tenantId}
               AND rp.role_id = #{roleId}
               AND rp.transaction_to = 'infinity'::timestamptz
               AND rp.valid_to = 'infinity'::timestamptz
             ORDER BY rp.permission_id
            """)
    List<String> selectCurrentPermissionIds(@Param("tenantId") String tenantId,
                                            @Param("roleId") String roleId);

    /**
     * 源角色当前生效的范围策略绑定（只取热行）。
     *
     * <p>{@code permissionId} 可能为 null，调用方必须原样传给新绑定，
     * 不能补成具体权限（见 {@code RoleScopePolicy} 的语义说明）。</p>
     */
    @Select("""
            SELECT rsp.policy_id     AS "policyId",
                   rsp.permission_id AS "permissionId"
              FROM orgauth_authz.role_scope_policy rsp
             WHERE rsp.tenant_id = #{tenantId}
               AND rsp.role_id = #{roleId}
               AND rsp.transaction_to = 'infinity'::timestamptz
               AND rsp.valid_to = 'infinity'::timestamptz
             ORDER BY rsp.policy_id, rsp.permission_id
            """)
    List<Map<String, Object>> selectCurrentScopePolicies(@Param("tenantId") String tenantId,
                                                         @Param("roleId") String roleId);
}
