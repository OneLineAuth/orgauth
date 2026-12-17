package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.Instant;

/**
 * 审批临时授权的写入（审批闸门b，契约 §5.3.5）。
 *
 * <p><b>载体是 {@code role_assignment}，不新表</b>：复用双时态区间，
 * `valid_to` 到期即自然失效，不需要定时任务去清理。</p>
 *
 * <p><b>为什么 {@code carrier_type='APPROVAL_TICKET'}</b>：让"审批给的授权"与普通角色分配在
 * 数据层面可区分，审计能一眼看出这条是审批产生的；{@code source='APPROVAL:<ticket>'} 再给出处。</p>
 */
@Mapper
public interface ApprovalGrantMapper {

    @Insert("""
            INSERT INTO orgauth_authz.role_assignment
                (role_assignment_id, tenant_id, role_id, carrier_type, carrier_id,
                 record_status, version_no, valid_from, valid_to,
                 transaction_from, transaction_to, source, created_by, updated_by)
            VALUES
                (#{roleAssignmentId}, #{tenantId}, #{roleId}, 'APPROVAL_TICKET', #{ticketId},
                 'ACTIVE', 1, #{validFrom}, #{validTo},
                 #{validFrom}, 'infinity'::timestamptz, #{source}, #{createdBy}, #{createdBy})
            """)
    int insertApprovalGrant(@Param("roleAssignmentId") String roleAssignmentId,
                            @Param("tenantId") String tenantId,
                            @Param("roleId") String roleId,
                            @Param("ticketId") String ticketId,
                            @Param("validFrom") Instant validFrom,
                            @Param("validTo") Instant validTo,
                            @Param("source") String source,
                            @Param("createdBy") String createdBy);
}
