package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 当前用户身份视图所需的查询（{@code GET /api/v1/auth/me}）。
 *
 * <p>为什么放在 authz：这个接口回答的是"我是谁、我能干什么"，本质是权限问题的另一面。
 * 放在 org 会让组织服务承担鉴权语义，放在 common 又没法访问这些表。</p>
 */
@Mapper
public interface AuthMeMapper {

    @Select("""
            SELECT name FROM orgauth_core.party
            WHERE tenant_id = #{tenantId} AND party_id = #{partyId}
            """)
    String selectPartyName(@Param("tenantId") String tenantId, @Param("partyId") String partyId);

    /**
     * 该人员当前所有任职载体上的角色（code + name）。
     *
     * <p>返回 Map 而不是自建投影类：只有两个字段、只在本接口用一次，
     * 为它单开一个类不值得。列别名加双引号是为了保留大小写（否则 PG 会全小写）。
     */
    @Select("""
            SELECT DISTINCT r.role_code AS "roleCode", r.role_name AS "roleName"
            FROM orgauth_authz.role_assignment ra
            JOIN orgauth_authz.role r ON r.role_id = ra.role_id AND r.tenant_id = ra.tenant_id AND r.is_active
            JOIN orgauth_authz.authz_assignment_snapshot a
              ON a.tenant_id = ra.tenant_id
             AND a.assignment_id = ra.carrier_id
            WHERE ra.tenant_id = #{tenantId}
              AND ra.carrier_type = 'ASSIGNMENT'
              AND a.party_id = #{partyId}
              AND ra.transaction_to = 'infinity'::timestamptz
              AND ra.valid_to = 'infinity'::timestamptz
              AND a.transaction_to = 'infinity'::timestamptz
              AND a.valid_to = 'infinity'::timestamptz
            UNION
            -- ADR-019 D11：/auth/me 与 /check 的能力面必须一致；岗位授权同样进入菜单/按钮。
            -- 上面 ASSIGNMENT 分支一字不改，这里只追加 POSITION 分支。
            SELECT DISTINCT r.role_code AS "roleCode", r.role_name AS "roleName"
            FROM orgauth_authz.role_assignment ra
            JOIN orgauth_authz.role r ON r.role_id = ra.role_id AND r.tenant_id = ra.tenant_id AND r.is_active
            JOIN orgauth_authz.authz_assignment_snapshot a
              ON a.tenant_id = ra.tenant_id
             AND a.position_id = ra.carrier_id
            WHERE ra.tenant_id = #{tenantId}
              AND ra.carrier_type = 'POSITION'
              AND a.party_id = #{partyId}
              AND ra.transaction_to = 'infinity'::timestamptz
              AND ra.valid_to = 'infinity'::timestamptz
              AND a.transaction_to = 'infinity'::timestamptz
              AND a.valid_to = 'infinity'::timestamptz
            ORDER BY 1
            """)
    List<java.util.Map<String, Object>> selectRoles(@Param("tenantId") String tenantId,
                                                    @Param("partyId") String partyId);

    /** 该人员当前拥有的功能权限编码（去重）。 */
    @Select("""
            SELECT DISTINCT p.permission_code
            FROM orgauth_authz.role_assignment ra
            JOIN orgauth_authz.role r ON r.role_id = ra.role_id AND r.tenant_id = ra.tenant_id AND r.is_active
            JOIN orgauth_authz.role_permission rp
              ON rp.role_id = r.role_id AND rp.tenant_id = r.tenant_id
             AND rp.transaction_to = 'infinity'::timestamptz
             AND rp.valid_to = 'infinity'::timestamptz
            JOIN orgauth_authz.permission p
              ON p.permission_id = rp.permission_id AND p.tenant_id = r.tenant_id AND p.is_active
            JOIN orgauth_authz.authz_assignment_snapshot a
              ON a.tenant_id = ra.tenant_id
             AND a.assignment_id = ra.carrier_id
             AND a.transaction_to = 'infinity'::timestamptz
             AND a.valid_to = 'infinity'::timestamptz
            WHERE ra.tenant_id = #{tenantId}
              AND ra.carrier_type = 'ASSIGNMENT'
              AND a.party_id = #{partyId}
              AND ra.transaction_to = 'infinity'::timestamptz
              AND ra.valid_to = 'infinity'::timestamptz
            UNION
            -- ADR-019 D11：岗位授权进入 /auth/me 的能力面（与 /check 一致）。
            -- 上面 ASSIGNMENT 分支一字不改，这里只追加 POSITION 分支。
            SELECT DISTINCT p.permission_code
            FROM orgauth_authz.role_assignment ra
            JOIN orgauth_authz.role r ON r.role_id = ra.role_id AND r.tenant_id = ra.tenant_id AND r.is_active
            JOIN orgauth_authz.role_permission rp
              ON rp.role_id = r.role_id AND rp.tenant_id = r.tenant_id
             AND rp.transaction_to = 'infinity'::timestamptz
             AND rp.valid_to = 'infinity'::timestamptz
            JOIN orgauth_authz.permission p
              ON p.permission_id = rp.permission_id AND p.tenant_id = r.tenant_id AND p.is_active
            JOIN orgauth_authz.authz_assignment_snapshot a
              ON a.tenant_id = ra.tenant_id
             AND a.position_id = ra.carrier_id
             AND a.transaction_to = 'infinity'::timestamptz
             AND a.valid_to = 'infinity'::timestamptz
            WHERE ra.tenant_id = #{tenantId}
              AND ra.carrier_type = 'POSITION'
              AND a.party_id = #{partyId}
              AND ra.transaction_to = 'infinity'::timestamptz
              AND ra.valid_to = 'infinity'::timestamptz
            ORDER BY 1
            """)
    List<String> selectPermissionCodes(@Param("tenantId") String tenantId, @Param("partyId") String partyId);

    /** 租户可用的架构视图（前端顶部视图切换器要用；返回 code + name）。 */
    @Select("""
            SELECT view_code AS "viewCode", view_name AS "viewName"
            FROM orgauth_authz.authz_org_view_snapshot
            WHERE tenant_id = #{tenantId} AND is_active
            ORDER BY view_code
            """)
    List<java.util.Map<String, Object>> selectViews(@Param("tenantId") String tenantId);

    @Select("""
            SELECT policy_version FROM orgauth_core.tenant WHERE tenant_id = #{tenantId}
            """)
    Integer selectPolicyVersion(@Param("tenantId") String tenantId);
}
