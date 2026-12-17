package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/** 权限体检只读查询：只读 authz 自己的表 + 快照。 */
@Mapper
public interface PermissionHealthMapper {

    @Select("""
            SELECT
              (SELECT count(*) FROM orgauth_authz.role WHERE tenant_id=#{tenantId} AND is_active) AS role_count,
              (SELECT count(*) FROM orgauth_authz.permission WHERE tenant_id=#{tenantId} AND is_active) AS permission_count,
              (SELECT count(*) FROM orgauth_authz.role_assignment
                WHERE tenant_id=#{tenantId} AND transaction_to='infinity'::timestamptz
                  AND valid_to='infinity'::timestamptz AND record_status='ACTIVE') AS assignment_count,
              (SELECT count(*) FROM orgauth_authz.role_scope_policy
                WHERE tenant_id=#{tenantId} AND transaction_to='infinity'::timestamptz
                  AND valid_to='infinity'::timestamptz AND record_status='ACTIVE') AS scope_policy_count
            """)
    Map<String, Object> counts(@Param("tenantId") String tenantId);

    @Select("""
            SELECT r.role_code, r.role_name, sp.policy_name,
                   sp.scope_rule_value ->> 'org_unit_id' AS org_unit_id
            FROM orgauth_authz.role_scope_policy rsp
            JOIN orgauth_authz.role r
              ON r.role_id = rsp.role_id AND r.tenant_id = rsp.tenant_id AND r.is_active
            JOIN orgauth_authz.scope_policy sp
              ON sp.policy_id = rsp.policy_id AND sp.tenant_id = rsp.tenant_id AND sp.is_active
            WHERE rsp.tenant_id = #{tenantId}
              AND rsp.transaction_to = 'infinity'::timestamptz
              AND rsp.valid_to = 'infinity'::timestamptz
              AND rsp.record_status = 'ACTIVE'
              AND sp.scope_rule_type = 'ORG_TREE'
              AND NOT EXISTS (
                SELECT 1 FROM orgauth_authz.authz_org_path_snapshot h
                WHERE h.tenant_id = sp.tenant_id
                  AND h.child_id = sp.scope_rule_value ->> 'org_unit_id'
                  AND h.transaction_to = 'infinity'::timestamptz
                  AND h.valid_to = 'infinity'::timestamptz
              )
            ORDER BY r.role_code, sp.policy_name
            LIMIT 100
            """)
    List<Map<String, Object>> orphanedPolicies(@Param("tenantId") String tenantId);

    @Select("""
            SELECT r.role_code, r.role_name, sp.policy_name
            FROM orgauth_authz.role_scope_policy rsp
            JOIN orgauth_authz.role r
              ON r.role_id = rsp.role_id AND r.tenant_id = rsp.tenant_id AND r.is_active
            JOIN orgauth_authz.scope_policy sp
              ON sp.policy_id = rsp.policy_id AND sp.tenant_id = rsp.tenant_id AND sp.is_active
            WHERE rsp.tenant_id = #{tenantId}
              AND rsp.transaction_to = 'infinity'::timestamptz
              AND rsp.valid_to = 'infinity'::timestamptz
              AND rsp.record_status = 'ACTIVE'
              AND sp.scope_rule_type = 'ALL'
            ORDER BY r.role_code
            LIMIT 100
            """)
    List<Map<String, Object>> allScopeRoles(@Param("tenantId") String tenantId);

    @Select("""
            SELECT r.role_code, r.role_name
            FROM orgauth_authz.role r
            WHERE r.tenant_id = #{tenantId} AND r.is_active
              AND NOT EXISTS (
                SELECT 1 FROM orgauth_authz.role_assignment ra
                WHERE ra.tenant_id = r.tenant_id AND ra.role_id = r.role_id
                  AND ra.transaction_to = 'infinity'::timestamptz
                  AND ra.valid_to = 'infinity'::timestamptz
                  AND ra.record_status = 'ACTIVE'
              )
            ORDER BY r.role_code
            LIMIT 100
            """)
    List<Map<String, Object>> unusedRoles(@Param("tenantId") String tenantId);

    @Select("""
            SELECT decision, count(*) AS count
            FROM orgauth_authz.authz_decision_log
            WHERE tenant_id = #{tenantId}
              AND created_at >= now() - (#{days} || ' days')::interval
            GROUP BY decision
            """)
    List<Map<String, Object>> decisionStats(@Param("tenantId") String tenantId, @Param("days") int days);

    @Select("""
            SELECT coalesce(party_id, 'UNKNOWN') AS party_id, count(*) AS count
            FROM orgauth_authz.authz_decision_log
            WHERE tenant_id = #{tenantId}
              AND created_at >= now() - (#{days} || ' days')::interval
              AND decision = 'DENY'
            GROUP BY party_id
            ORDER BY count DESC
            LIMIT 5
            """)
    List<Map<String, Object>> topDeniedParties(@Param("tenantId") String tenantId, @Param("days") int days);

    @Select("""
            SELECT coalesce(request_payload ->> 'action', 'UNKNOWN') AS action, count(*) AS count
            FROM orgauth_authz.authz_decision_log
            WHERE tenant_id = #{tenantId}
              AND created_at >= now() - (#{days} || ' days')::interval
              AND decision = 'DENY'
            GROUP BY request_payload ->> 'action'
            ORDER BY count DESC
            LIMIT 5
            """)
    List<Map<String, Object>> topDeniedActions(@Param("tenantId") String tenantId, @Param("days") int days);
}
