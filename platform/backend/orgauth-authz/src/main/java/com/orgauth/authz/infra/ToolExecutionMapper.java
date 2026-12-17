package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 工具执行台账（四步编排，契约 §9.1）。
 *
 * <p><b>主键即幂等键</b> {@code (tenant_id, request_id)}：{@link #reserve} 用
 * {@code ON CONFLICT DO NOTHING}，返回 0 表示"这个 request_id 已经存在"，调用方必须读回
 * 并按其状态决定——**不能**把它当错误，重试是合法行为。</p>
 *
 * <p><b>状态迁移一律带旧状态条件（CAS）</b>，避免并发下把 SUCCEEDED 改回 FAILED。</p>
 */
@Mapper
public interface ToolExecutionMapper {

    /** 预占：必须先于执行写入（契约 §9.1 H5）。返回 0 = 已存在同 request_id。 */
    @Insert("""
            INSERT INTO orgauth_authz.tool_execution
                (tenant_id, request_id, tool_name, action_code, principal, status, decision,
                 approval_ticket_id, quota_used_after)
            VALUES
                (#{tenantId}, #{requestId}, #{toolName}, #{actionCode}, #{principal}, 'RESERVED',
                 'ALLOW', #{approvalTicketId}, #{quotaUsedAfter})
            ON CONFLICT (tenant_id, request_id) DO NOTHING
            """)
    int reserve(@Param("tenantId") String tenantId,
                @Param("requestId") String requestId,
                @Param("toolName") String toolName,
                @Param("actionCode") String actionCode,
                @Param("principal") String principal,
                @Param("approvalTicketId") String approvalTicketId,
                @Param("quotaUsedAfter") Long quotaUsedAfter);

    @Select("""
            SELECT e.tenant_id AS "tenantId", e.request_id AS "requestId",
                   e.tool_name AS "toolName", e.action_code AS "actionCode",
                   e.principal AS "principal", e.status AS "status",
                   e.approval_ticket_id AS "approvalTicketId",
                   e.quota_used_after AS "quotaUsedAfter",
                   e.result_json AS "resultJson", e.result_omitted AS "resultOmitted",
                   e.error_digest AS "errorDigest",
                   e.created_at AS "createdAt", e.updated_at AS "updatedAt"
            FROM orgauth_authz.tool_execution e
            WHERE e.tenant_id = #{tenantId} AND e.request_id = #{requestId}
            """)
    ToolExecutionRow find(@Param("tenantId") String tenantId,
                          @Param("requestId") String requestId);

    /** 成功：CAS 仅从 RESERVED 迁移；结果超限时置 result_omitted。 */
    @Update("""
            UPDATE orgauth_authz.tool_execution
               SET status = 'SUCCEEDED', result_json = #{resultJson},
                   result_omitted = #{resultOmitted}, updated_at = now()
             WHERE tenant_id = #{tenantId} AND request_id = #{requestId}
               AND status = 'RESERVED'
            """)
    int markSucceeded(@Param("tenantId") String tenantId,
                      @Param("requestId") String requestId,
                      @Param("resultJson") String resultJson,
                      @Param("resultOmitted") boolean resultOmitted);

    /** 失败：CAS 仅从 RESERVED 迁移；只存摘要，不存堆栈。 */
    @Update("""
            UPDATE orgauth_authz.tool_execution
               SET status = 'FAILED', error_digest = #{errorDigest}, updated_at = now()
             WHERE tenant_id = #{tenantId} AND request_id = #{requestId}
               AND status = 'RESERVED'
            """)
    int markFailed(@Param("tenantId") String tenantId,
                   @Param("requestId") String requestId,
                   @Param("errorDigest") String errorDigest);

    /** 工具是否在目录里且启用（契约 §9.1-四：fail-closed）。 */
    @Select("""
            SELECT count(*) FROM orgauth_authz.tool_registry r
             WHERE r.tenant_id = #{tenantId} AND r.tool_name = #{toolName} AND r.is_active
            """)
    int countActiveTool(@Param("tenantId") String tenantId,
                        @Param("toolName") String toolName);
}
