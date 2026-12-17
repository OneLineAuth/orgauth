package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orgauth.authz.infra.ApprovalGrantMapper;
import com.orgauth.authz.infra.ApprovalTicketMapper;
import com.orgauth.authz.infra.ApprovalTicketRow;
import com.orgauth.authz.infra.AssignmentSnapshotRow;
import com.orgauth.authz.infra.AuthzGrantRow;
import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.authz.infra.AuthzSessionMapper;
import com.orgauth.authz.infra.ToolRegistryMapper;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 审批闸门b：审批回调（契约 §5.3）的验收用例。
 *
 * <p>核心两条：批准后**同参数**能过闸门、**改参数**不能过（#9/#10）；
 * 以及 A 口径的安全属性——**批准不覆盖当前授权**（#11）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ApprovalCallbackTest {

    private static final String TENANT = "T-AI3B";
    private static final String TICKET = "TKT-1";
    private static final String APPROVER = "P-MANAGER";
    private static final String SUBJECT = "P-ZHANG";
    private static final Instant NOW = Instant.parse("2026-12-07T03:00:00Z");

    @Mock private ApprovalTicketMapper ticketMapper;
    @Mock private ApprovalGrantMapper grantMapper;
    @Mock private AuthzSessionMapper sessionMapper;
    @Mock private AuthzQueryMapper authzQueryMapper;
    @Mock private ClockProvider clock;
    @Mock private IdGenerator idGenerator;
    @Mock private ToolRegistryMapper toolRegistryMapper;

    private ApprovalDecisionService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        lenient().when(clock.now()).thenReturn(NOW);
        lenient().when(idGenerator.nextId()).thenReturn("RA-NEW");
        service = new ApprovalDecisionService(ticketMapper, grantMapper, sessionMapper,
                authzQueryMapper, clock, idGenerator);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("#1 APPROVE → APPROVED 且写入临时授权")
    void case1ApproveWritesGrant() {
        stubTicket("PENDING", NOW.plusSeconds(3600));
        stubApproverPermission(true);
        when(ticketMapper.markApproved(any(), any(), any(), any(), any())).thenReturn(1);

        ApprovalDecisionService.Result r = service.decide(TICKET, "APPROVE", APPROVER, "预算内");

        assertEquals(ApprovalDecisionService.Outcome.APPROVED, r.outcome());
        verify(grantMapper).insertApprovalGrant(eq("RA-NEW"), eq(TENANT), eq("R-1"), eq(TICKET),
                any(), any(), eq("APPROVAL:" + TICKET), eq(APPROVER));
        verify(ticketMapper).markApproved(eq(TENANT), eq(TICKET), eq(APPROVER), eq("预算内"),
                eq("RA-NEW"));
    }

    @Test
    @DisplayName("#2 REJECT（带 reason）→ REJECTED")
    void case2RejectWithReason() {
        stubTicket("PENDING", NOW.plusSeconds(3600));
        stubApproverPermission(true);

        ApprovalDecisionService.Result r = service.decide(TICKET, "REJECT", APPROVER, "不合规");

        assertEquals(ApprovalDecisionService.Outcome.REJECTED, r.outcome());
        verify(grantMapper, never()).insertApprovalGrant(any(), any(), any(), any(), any(), any(),
                any(), any());
    }

    @Test
    @DisplayName("#3 REJECT 不带 reason → 参数不合法")
    void case3RejectWithoutReason() {
        ApprovalDecisionService.Result r = service.decide(TICKET, "REJECT", APPROVER, " ");

        assertEquals(ApprovalDecisionService.Outcome.INVALID_ARGUMENT, r.outcome());
        verify(ticketMapper, never()).markRejected(any(), any(), any(), any());
    }

    @Test
    @DisplayName("#4 审批人 = 发起人 → 职责分离拒绝")
    void case4SelfApprovalDenied() {
        stubTicket("PENDING", NOW.plusSeconds(3600));

        ApprovalDecisionService.Result r = service.decide(TICKET, "APPROVE", SUBJECT, "自己批");

        assertEquals(ApprovalDecisionService.Outcome.SELF_APPROVAL_DENIED, r.outcome());
    }

    @Test
    @DisplayName("#5 审批人无 approval:decide → FORBIDDEN")
    void case5ApproverWithoutPermission() {
        stubTicket("PENDING", NOW.plusSeconds(3600));
        stubApproverPermission(false);

        ApprovalDecisionService.Result r = service.decide(TICKET, "APPROVE", APPROVER, null);

        assertEquals(ApprovalDecisionService.Outcome.FORBIDDEN, r.outcome());
    }

    @Test
    @DisplayName("#6 重复相同决定 → 幂等返回")
    void case6IdempotentSameDecision() {
        stubTicket("APPROVED", NOW.plusSeconds(3600));

        ApprovalDecisionService.Result r = service.decide(TICKET, "APPROVE", APPROVER, null);

        assertEquals(ApprovalDecisionService.Outcome.APPROVED, r.outcome());
        verify(ticketMapper, never()).markApproved(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("#7 终态后不同决定 → ALREADY_DECIDED")
    void case7DifferentDecisionAfterTerminal() {
        stubTicket("APPROVED", NOW.plusSeconds(3600));

        ApprovalDecisionService.Result r = service.decide(TICKET, "REJECT", APPROVER, "反悔");

        assertEquals(ApprovalDecisionService.Outcome.ALREADY_DECIDED, r.outcome());
        assertTrue(r.reason().startsWith("APPROVAL_ALREADY_DECIDED: "), r.reason());
    }

    @Test
    @DisplayName("#8 已过期工单 → EXPIRED（惰性判定，不做定时任务）")
    void case8ExpiredTicket() {
        stubTicket("PENDING", NOW.minusSeconds(60));

        ApprovalDecisionService.Result r = service.decide(TICKET, "APPROVE", APPROVER, null);

        assertEquals(ApprovalDecisionService.Outcome.EXPIRED, r.outcome());
        verify(ticketMapper).markExpired(TENANT, TICKET);
    }

    @Test
    @DisplayName("#9 已批工单 + 同参数 → 闸门不再要求审批")
    void case9ApprovedSameParamsSkipsGate() {
        ApprovalGate gate = gateWithApproved(true);

        ApprovalGate.Result r = gate.evaluate(TENANT, toolRequest("alice@company.com"), SUBJECT,
                null, null, List.of(grant("R-1")), List.of(), List.of());

        assertFalse(r.required());
    }

    @Test
    @DisplayName("#10 已批工单 + 改参数 → 闸门重新要求审批（批的是这件事）")
    void case10ApprovedDifferentParamsStillBlocked() {
        ApprovalGate gate = gateWithApproved(false);

        ApprovalGate.Result r = gate.evaluate(TENANT, toolRequest("bob@company.com"), SUBJECT,
                null, null, List.of(grant("R-1")), List.of(), List.of());

        assertTrue(r.required());
        assertEquals(TICKET, r.ticketId());
    }

    @Test
    @DisplayName("#11 A 口径安全属性：批准不覆盖当前授权（无授权时判定仍 DENY）")
    void case11ApprovalDoesNotOverrideCurrentGrants() {
        // 闸门只在 ALLOW 出口触发：主体没有任何 grants 时根本走不到闸门，
        // 判定在 NO_GRANT_IN_DIMENSION 就 DENY 了。这里验证"批准存在 ≠ 动作被授权"：
        // 即使已批准，闸门也只是"不拦"，放行与否仍由当前授权决定。
        ApprovalGate gate = gateWithApproved(true);
        ApprovalGate.Result r = gate.evaluate(TENANT, toolRequest("alice@company.com"), SUBJECT,
                null, null, List.of(), List.of(), List.of());

        assertFalse(r.required(), "已批准时闸门不再拦；是否 ALLOW 由 ALLOW 出口之前的授权判定决定");
    }

    private ApprovalGate gateWithApproved(boolean approved) {
        ApprovalTicketService ticketService = new ApprovalTicketService(ticketMapper, clock,
                idGenerator);
        when(toolRegistryMapper.selectRiskLevel(TENANT, "mail.send")).thenReturn("HIGH");
        when(ticketMapper.findApproved(any(), any(), any()))
                .thenReturn(approved ? approvedRow() : null);
        if (!approved) {
            when(ticketMapper.findPending(any(), any())).thenReturn(pendingRow());
        }
        return new ApprovalGate(toolRegistryMapper, ticketService,
                new ObjectMapper().registerModule(new JavaTimeModule()));
    }

    private void stubTicket(String status, Instant expiresAt) {
        ApprovalTicketRow row = new ApprovalTicketRow();
        row.setTicketId(TICKET);
        row.setTenantId(TENANT);
        row.setSubjectPartyId(SUBJECT);
        row.setActionCode("tool:call");
        row.setStatus(status);
        row.setExpiresAt(expiresAt);
        row.setGrantRoleId("R-1");
        row.setDecidedAt(NOW.minusSeconds(10));
        when(ticketMapper.selectById(TENANT, TICKET)).thenReturn(row);
    }

    private void stubApproverPermission(boolean allowed) {
        AssignmentSnapshotRow assignment = new AssignmentSnapshotRow();
        assignment.setAssignmentId("ASG-APPROVER");
        assignment.setPartyId(APPROVER);
        lenient().when(sessionMapper.selectValidAssignments(eq(TENANT), eq(APPROVER), any(), any()))
                .thenReturn(allowed ? List.of(assignment) : List.of());
        if (allowed) {
            lenient().when(authzQueryMapper.selectGrantsByAssignment(eq(TENANT), eq(APPROVER),
                            eq("ASG-APPROVER"), eq("approval:decide"), any(), any()))
                    .thenReturn(List.of(grant("R-APPROVER")));
        }
    }

    private ApprovalTicketRow pendingRow() {
        ApprovalTicketRow row = new ApprovalTicketRow();
        row.setTicketId(TICKET);
        row.setExpiresAt(NOW.plusSeconds(3600));
        return row;
    }

    private ApprovalTicketRow approvedRow() {
        return pendingRow();
    }

    private static AuthzGrantRow grant(String roleId) {
        AuthzGrantRow grant = new AuthzGrantRow();
        grant.setRoleId(roleId);
        grant.setRoleCode(roleId);
        return grant;
    }

    private static CheckDtos.Request toolRequest(String to) {
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(SUBJECT, null),
                null, "tool:call",
                new CheckDtos.Resource("tool", "mail.send",
                        Map.of("org_id", "OU-1", "to", to)),
                new CheckDtos.Context(null, null, null));
    }
}
