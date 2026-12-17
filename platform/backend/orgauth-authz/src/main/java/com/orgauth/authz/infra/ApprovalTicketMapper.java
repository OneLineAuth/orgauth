package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;

/**
 * 审批工单读写（审批闸门 / 3b，契约 §5.2 / §5.3）。
 *
 * <p><b>幂等靠数据库：</b>{@code uk_approval_ticket_pending} 是"仅 PENDING 行"的部分唯一索引，
 * 并发插入第二次返回 0，调用方读回第一张。</p>
 *
 * <p><b>状态迁移一律 CAS</b>（{@code WHERE status='PENDING'}）：过期、批准、驳回都可能与并发请求
 * 交错，用条件更新保证"同一张单只被决定一次"。</p>
 */
@Mapper
public interface ApprovalTicketMapper {

    @Select("""
            SELECT t.ticket_id AS "ticketId", t.tenant_id AS "tenantId",
                   t.request_fingerprint AS "requestFingerprint", t.param_digest AS "paramDigest",
                   t.subject_party_id AS "subjectPartyId", t.agent_id AS "agentId",
                   t.on_behalf_of AS "onBehalfOf", t.action_code AS "actionCode",
                   t.resource_type AS "resourceType", t.resource_id AS "resourceId",
                   t.org_id AS "orgId", t.risk_level AS "riskLevel", t.status AS "status",
                   t.requested_at AS "requestedAt", t.expires_at AS "expiresAt",
                   t.decided_at AS "decidedAt", t.grant_role_id AS "grantRoleId",
                   t.grant_role_assignment_id AS "grantRoleAssignmentId"
            FROM orgauth_authz.approval_ticket t
            WHERE t.tenant_id = #{tenantId}
              AND t.request_fingerprint = #{fingerprint}
              AND t.status = 'PENDING'
              AND t.expires_at > now()
            LIMIT 1
            """)
    ApprovalTicketRow findPending(@Param("tenantId") String tenantId,
                                  @Param("fingerprint") String fingerprint);

    @Select("""
            SELECT t.ticket_id AS "ticketId", t.tenant_id AS "tenantId",
                   t.request_fingerprint AS "requestFingerprint", t.param_digest AS "paramDigest",
                   t.subject_party_id AS "subjectPartyId", t.agent_id AS "agentId",
                   t.on_behalf_of AS "onBehalfOf", t.action_code AS "actionCode",
                   t.resource_type AS "resourceType", t.resource_id AS "resourceId",
                   t.org_id AS "orgId", t.risk_level AS "riskLevel", t.status AS "status",
                   t.requested_at AS "requestedAt", t.expires_at AS "expiresAt",
                   t.decided_at AS "decidedAt", t.grant_role_id AS "grantRoleId",
                   t.grant_role_assignment_id AS "grantRoleAssignmentId"
            FROM orgauth_authz.approval_ticket t
            WHERE t.tenant_id = #{tenantId} AND t.ticket_id = #{ticketId}
            """)
    ApprovalTicketRow selectById(@Param("tenantId") String tenantId,
                                 @Param("ticketId") String ticketId);

    /**
     * 判定侧：是否存在"覆盖同一请求指纹 + 参数摘要"的有效已批工单。
     *
     * <p>这是"批的是这件事、不是这个人"的落点：指纹含 action/resource/org/risk，
     * {@code param_digest} 含工具参数；两者都相等才算批准了这次调用。</p>
     */
    @Select("""
            SELECT t.ticket_id AS "ticketId", t.expires_at AS "expiresAt",
                   t.grant_role_assignment_id AS "grantRoleAssignmentId"
            FROM orgauth_authz.approval_ticket t
            WHERE t.tenant_id = #{tenantId}
              AND t.request_fingerprint = #{fingerprint}
              AND t.param_digest = #{paramDigest}
              AND t.status = 'APPROVED'
              AND t.expires_at > now()
            LIMIT 1
            """)
    ApprovalTicketRow findApproved(@Param("tenantId") String tenantId,
                                   @Param("fingerprint") String fingerprint,
                                   @Param("paramDigest") String paramDigest);

    @Insert("""
            INSERT INTO orgauth_authz.approval_ticket
                (ticket_id, tenant_id, request_fingerprint, param_digest, subject_party_id,
                 agent_id, on_behalf_of, action_code, resource_type, resource_id, org_id,
                 risk_level, status, expires_at, grant_role_id, row_filters, param_constraints)
            VALUES
                (#{ticketId}, #{tenantId}, #{fingerprint}, #{paramDigest}, #{subjectPartyId},
                 #{agentId}, #{onBehalfOf}, #{actionCode}, #{resourceType}, #{resourceId}, #{orgId},
                 #{riskLevel}, 'PENDING', #{expiresAt}, #{grantRoleId},
                 CAST(#{rowFilters} AS jsonb), CAST(#{paramConstraints} AS jsonb))
            ON CONFLICT (tenant_id, request_fingerprint) WHERE status = 'PENDING' DO NOTHING
            """)
    int insertPending(@Param("ticketId") String ticketId,
                      @Param("tenantId") String tenantId,
                      @Param("fingerprint") String fingerprint,
                      @Param("paramDigest") String paramDigest,
                      @Param("subjectPartyId") String subjectPartyId,
                      @Param("agentId") String agentId,
                      @Param("onBehalfOf") String onBehalfOf,
                      @Param("actionCode") String actionCode,
                      @Param("resourceType") String resourceType,
                      @Param("resourceId") String resourceId,
                      @Param("orgId") String orgId,
                      @Param("riskLevel") String riskLevel,
                      @Param("expiresAt") Instant expiresAt,
                      @Param("grantRoleId") String grantRoleId,
                      @Param("rowFilters") String rowFilters,
                      @Param("paramConstraints") String paramConstraints);

    /** 批准：CAS（PENDING → APPROVED），回写临时授权行 ID。 */
    @Update("""
            UPDATE orgauth_authz.approval_ticket
               SET status = 'APPROVED', decided_by = #{decidedBy}, decided_at = now(),
                   decision_reason = #{reason}, grant_role_assignment_id = #{grantRoleAssignmentId}
             WHERE tenant_id = #{tenantId} AND ticket_id = #{ticketId} AND status = 'PENDING'
            """)
    int markApproved(@Param("tenantId") String tenantId,
                     @Param("ticketId") String ticketId,
                     @Param("decidedBy") String decidedBy,
                     @Param("reason") String reason,
                     @Param("grantRoleAssignmentId") String grantRoleAssignmentId);

    /** 驳回：CAS（PENDING → REJECTED）。 */
    @Update("""
            UPDATE orgauth_authz.approval_ticket
               SET status = 'REJECTED', decided_by = #{decidedBy}, decided_at = now(),
                   decision_reason = #{reason}
             WHERE tenant_id = #{tenantId} AND ticket_id = #{ticketId} AND status = 'PENDING'
            """)
    int markRejected(@Param("tenantId") String tenantId,
                     @Param("ticketId") String ticketId,
                     @Param("decidedBy") String decidedBy,
                     @Param("reason") String reason);

    /** 惰性过期：只把"已过期且仍 PENDING"的置为 EXPIRED（不做定时任务）。 */
    @Update("""
            UPDATE orgauth_authz.approval_ticket
               SET status = 'EXPIRED', decided_at = now(), decision_reason = 'TICKET_EXPIRED'
             WHERE tenant_id = #{tenantId} AND ticket_id = #{ticketId}
               AND status = 'PENDING' AND expires_at <= now()
            """)
    int markExpired(@Param("tenantId") String tenantId,
                    @Param("ticketId") String ticketId);
}
