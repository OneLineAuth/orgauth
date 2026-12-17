package com.orgauth.authz.app;

import com.orgauth.authz.infra.ApprovalGrantMapper;
import com.orgauth.authz.infra.ApprovalTicketMapper;
import com.orgauth.authz.infra.ApprovalTicketRow;
import com.orgauth.authz.infra.AssignmentSnapshotRow;
import com.orgauth.authz.infra.AuthzGrantRow;
import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.authz.infra.AuthzSessionMapper;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 审批决定（审批闸门b，契约 §5.3）。
 *
 * <p><b>顺序不能改</b>：取单 → 惰性过期 → 终态幂等 → 审批人校验 → 写授权 → 落状态。
 * 特别是"写授权"必须在"落状态"之前：工单一旦 APPROVED 却没有授权，就会出现
 * "批了但永远不生效"的死状态。</p>
 *
 * <p><b>失败不改状态</b>：授权写入抛异常时整个事务回滚，工单仍是 PENDING，可以重试。</p>
 *
 * <p><b>审批人权限走同一套授权表</b>（`role_permission` + `role_assignment` + `role_scope_policy`），
 * 不新造角色体系：{@code selectGrantsByAssignment(..., "approval:decide", ...)} 有命中即通过。</p>
 */
@Service
public class ApprovalDecisionService {

    /** 临时授权上限：24 小时；与工单到期时间取小（契约 §5.3.5）。 */
    static final Duration GRANT_MAX_TTL = Duration.ofHours(24);
    private static final String APPROVER_PERMISSION = "approval:decide";

    /** 结论。HTTP 映射在 Controller 层（契约 §5.3.7）。 */
    public enum Outcome {
        APPROVED, REJECTED, EXPIRED, NOT_FOUND, ALREADY_DECIDED,
        SELF_APPROVAL_DENIED, FORBIDDEN, INVALID_ARGUMENT, GRANT_WRITE_FAILED
    }

    public record Result(Outcome outcome, String ticketId, String status, String decidedBy,
                         Instant decidedAt, Instant grantExpiresAt, String reason) {
    }

    private final ApprovalTicketMapper ticketMapper;
    private final ApprovalGrantMapper grantMapper;
    private final AuthzSessionMapper sessionMapper;
    private final AuthzQueryMapper authzQueryMapper;
    private final ClockProvider clock;
    private final IdGenerator idGenerator;

    public ApprovalDecisionService(ApprovalTicketMapper ticketMapper, ApprovalGrantMapper grantMapper,
                                   AuthzSessionMapper sessionMapper, AuthzQueryMapper authzQueryMapper,
                                   ClockProvider clock, IdGenerator idGenerator) {
        this.ticketMapper = ticketMapper;
        this.grantMapper = grantMapper;
        this.sessionMapper = sessionMapper;
        this.authzQueryMapper = authzQueryMapper;
        this.clock = clock;
        this.idGenerator = idGenerator;
    }

    /**
     * 审批决定。
     *
     * @param decision  {@code APPROVE} / {@code REJECT}
     * @param decidedBy 审批人 party_id
     * @param reason    驳回必填，通过可选
     */
    @Transactional
    public Result decide(String ticketId, String decision, String decidedBy, String reason) {
        String tenantId = TenantContext.require();
        boolean approve = "APPROVE".equalsIgnoreCase(decision);
        boolean reject = "REJECT".equalsIgnoreCase(decision);
        if (!approve && !reject) {
            return new Result(Outcome.INVALID_ARGUMENT, ticketId, null, decidedBy, null, null,
                    "decision 只允许 APPROVE / REJECT");
        }
        if (reject && (reason == null || reason.isBlank())) {
            return new Result(Outcome.INVALID_ARGUMENT, ticketId, null, decidedBy, null, null,
                    "REJECT 必须给 reason");
        }
        if (reason != null && reason.length() > 200) {
            return new Result(Outcome.INVALID_ARGUMENT, ticketId, null, decidedBy, null, null,
                    "reason 不能超过 200 字");
        }
        if (decidedBy == null || decidedBy.isBlank()) {
            return new Result(Outcome.INVALID_ARGUMENT, ticketId, null, null, null, null,
                    "decided_by 必填");
        }

        // ① 取单
        ApprovalTicketRow ticket = ticketMapper.selectById(tenantId, ticketId);
        if (ticket == null) {
            return new Result(Outcome.NOT_FOUND, ticketId, null, decidedBy, null, null,
                    "APPROVAL_TICKET_NOT_FOUND");
        }

        // ② 惰性过期（不做定时任务）
        Instant now = clock.now();
        if ("PENDING".equals(ticket.getStatus()) && !now.isBefore(ticket.getExpiresAt())) {
            ticketMapper.markExpired(tenantId, ticketId);
            return new Result(Outcome.EXPIRED, ticketId, "EXPIRED", decidedBy, now, null,
                    "APPROVAL_TICKET_EXPIRED");
        }

        // ③ 终态幂等 / 冲突
        String status = ticket.getStatus();
        if (!"PENDING".equals(status)) {
            boolean sameDecision = ("APPROVED".equals(status) && approve)
                    || ("REJECTED".equals(status) && reject);
            if (sameDecision) {
                return new Result(approve ? Outcome.APPROVED : Outcome.REJECTED, ticketId, status,
                        decidedBy, ticket.getDecidedAt(), null, null);
            }
            return new Result(Outcome.ALREADY_DECIDED, ticketId, status, decidedBy, null, null,
                    "APPROVAL_ALREADY_DECIDED: " + status);
        }

        // ④a 审批人不能是发起人（职责分离最小实现）
        if (decidedBy.equals(ticket.getSubjectPartyId())
                || decidedBy.equals(ticket.getAgentId())) {
            return new Result(Outcome.SELF_APPROVAL_DENIED, ticketId, status, decidedBy, null, null,
                    "APPROVAL_SELF_APPROVAL_DENIED");
        }

        // ④b 审批人必须有 approval:decide（走同一套授权表，不新造角色体系）
        if (!hasApproverPermission(tenantId, decidedBy, now)) {
            return new Result(Outcome.FORBIDDEN, ticketId, status, decidedBy, null, null,
                    "审批人缺少 " + APPROVER_PERMISSION + " 权限");
        }

        // ⑤ 驳回：直接落状态
        if (reject) {
            ticketMapper.markRejected(tenantId, ticketId, decidedBy, reason);
            return new Result(Outcome.REJECTED, ticketId, "REJECTED", decidedBy, now, null, null);
        }

        // ⑤ 批准：先写临时授权，再落状态（顺序不能反，见类注释）
        Instant grantTo = min(ticket.getExpiresAt(), now.plus(GRANT_MAX_TTL));
        if (ticket.getGrantRoleId() == null || ticket.getGrantRoleId().isBlank()) {
            // 建单时没定角色（历史工单）：无法写授权 → 不能批准。
            return new Result(Outcome.GRANT_WRITE_FAILED, ticketId, status, decidedBy, null, null,
                    "APPROVAL_GRANT_WRITE_FAILED: 工单缺少 grant_role_id（请在 V41 前建的工单上重新 /check）");
        }
        String grantRoleAssignmentId = idGenerator.nextId();
        try {
            grantMapper.insertApprovalGrant(grantRoleAssignmentId, tenantId,
                    ticket.getGrantRoleId(), ticketId, now, grantTo,
                    "APPROVAL:" + ticketId, decidedBy);
        } catch (RuntimeException e) {
            // 失败不改状态：事务回滚，工单仍 PENDING
            throw new GrantWriteException(ticketId, e);
        }

        int updated = ticketMapper.markApproved(tenantId, ticketId, decidedBy, reason,
                grantRoleAssignmentId);
        if (updated == 0) {
            // 并发：另一个审批人先落了终态。回滚本次的授权写入（事务会随异常回滚）。
            throw new GrantWriteException(ticketId,
                    new IllegalStateException("工单状态已被并发修改"));
        }
        return new Result(Outcome.APPROVED, ticketId, "APPROVED", decidedBy, now, grantTo, null);
    }

    /** 审批人权限：任一有效任职上存在 {@code approval:decide} 的授权即可。 */
    private boolean hasApproverPermission(String tenantId, String partyId, Instant now) {
        List<AssignmentSnapshotRow> assignments =
                sessionMapper.selectValidAssignments(tenantId, partyId, now, now);
        if (assignments == null || assignments.isEmpty()) {
            return false;
        }
        for (AssignmentSnapshotRow assignment : assignments) {
            List<AuthzGrantRow> grants = authzQueryMapper.selectGrantsByAssignment(
                    tenantId, partyId, assignment.getAssignmentId(), APPROVER_PERMISSION, now, now);
            if (grants != null && !grants.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static Instant min(Instant left, Instant right) {
        return left.isBefore(right) ? left : right;
    }

    /** 授权写入失败：由 Controller 映射为 500 + APPROVAL_GRANT_WRITE_FAILED。 */
    public static class GrantWriteException extends RuntimeException {
        private final String ticketId;

        public GrantWriteException(String ticketId, Throwable cause) {
            super("审批临时授权写入失败：" + ticketId, cause);
            this.ticketId = ticketId;
        }

        public String ticketId() {
            return ticketId;
        }
    }
}
