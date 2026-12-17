package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orgauth.authz.infra.AgentDelegationMapper;
import com.orgauth.authz.infra.AgentDelegationRow;
import com.orgauth.authz.infra.ApprovalTicketMapper;
import com.orgauth.authz.infra.ApprovalTicketRow;
import com.orgauth.authz.infra.AssignmentSnapshotRow;
import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.AuthzGrantRow;
import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.authz.infra.AuthzSessionMapper;
import com.orgauth.authz.infra.CollectionMapper;
import com.orgauth.authz.infra.ExplicitDenyMapper;
import com.orgauth.authz.infra.IsolationMapper;
import com.orgauth.authz.infra.ParamConstraintMapper;
import com.orgauth.authz.infra.ResourceOwnershipMapper;
import com.orgauth.authz.infra.ToolRegistryMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 审批闸门：审批中断（契约 §5.2）的验收用例。
 *
 * <p><b>四个必须被锁住的点</b>：
 * <ol>
 *   <li>只有 {@code risk_level=HIGH} 的工具调用才产生 {@code REQUIRE_APPROVAL}；
 *       MEDIUM/LOW、非工具动作一律不受影响（否则存量行为被悄悄改掉）。</li>
 *   <li>{@code REQUIRE_APPROVAL} 必须带着"若批准后"的 {@code row_filters} / {@code scope_policy_hash}
 *       ——否则批准了也不知道能看什么。</li>
 *   <li>幂等：未决期间复用同一张工单（Agent 重试会刷单，这是真实故障模式）。</li>
 *   <li>拿不到工单号时必须 DENY，不能"没单也放行"（那就是绕过审批）。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ApprovalGateTest {

    private static final String TENANT = "T-AI3";
    private static final String ZHANG_ID = "P-ZHANG";
    private static final String ZHANG_ASG = "ASG-ZHANG";
    private static final String AGENT_ID = "P-AGENT1";
    private static final String AGENT_ASG = "ASG-AGENT";
    private static final String TOOL = "mail.send";
    private static final String TICKET = "TKT-1";
    private static final String VIEW = "VIEW-ADMIN";
    private static final Instant NOW = Instant.parse("2026-12-07T02:00:00Z");

    private static final ObjectMapper WIRE = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    @Mock private AuthzQueryMapper mapper;
    @Mock private ClockProvider clock;
    @Mock private AuthzDecisionLogMapper logMapper;
    @Mock private IdGenerator idGenerator;
    @Mock private ResourceOwnershipMapper ownershipMapper;
    @Mock private ExplicitDenyMapper explicitDenyMapper;
    @Mock private AuthzSessionMapper sessionMapper;
    @Mock private IsolationMapper isolationMapper;
    @Mock private AuditTrail auditTrail;
    @Mock private CollectionMapper collectionMapper;
    @Mock private AgentDelegationMapper agentDelegationMapper;
    @Mock private ParamConstraintMapper paramConstraintMapper;
    @Mock private ToolRegistryMapper toolRegistryMapper;
    @Mock private ApprovalTicketMapper approvalTicketMapper;

    private AuthorizationAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        lenient().when(clock.now()).thenReturn(NOW);
        lenient().when(mapper.selectPolicyVersion(TENANT)).thenReturn(31);
        lenient().when(idGenerator.nextId()).thenReturn(TICKET);

        lenient().when(sessionMapper.selectValidAssignments(eq(TENANT), eq(ZHANG_ID), any(), any()))
                .thenReturn(List.of(assignment(ZHANG_ASG, ZHANG_ID, "OU-HD")));
        lenient().when(sessionMapper.selectAssignmentHistory(eq(TENANT), eq(ZHANG_ASG)))
                .thenReturn(List.of(assignment(ZHANG_ASG, ZHANG_ID, "OU-HD")));
        lenient().when(sessionMapper.selectValidAssignments(eq(TENANT), eq(AGENT_ID), any(), any()))
                .thenReturn(List.of(assignment(AGENT_ASG, AGENT_ID, "OU-AGENT")));
        IsolationTestSupport.stubSameUnit(isolationMapper, "IU-1");

        lenient().when(mapper.selectGrantsByAssignment(
                        eq(TENANT), eq(ZHANG_ID), eq(ZHANG_ASG), any(), any(), any()))
                .thenReturn(List.of(grant("R-HD")));
        lenient().when(mapper.selectGrantsByAssignment(
                        eq(TENANT), eq(AGENT_ID), eq(AGENT_ASG), any(), any(), any()))
                .thenReturn(List.of(grant("R-Admin")));
        lenient().when(mapper.selectOrgPath(eq(TENANT), eq(VIEW), eq("OU-HD"), any(), any()))
                .thenReturn("ROOT.HD");
        lenient().when(agentDelegationMapper.selectCandidates(eq(TENANT), eq(AGENT_ID), eq(ZHANG_ID), any()))
                .thenReturn(List.of(delegation()));
        lenient().when(paramConstraintMapper.selectApplicable(any(), any(), any(), any()))
                .thenReturn(List.of());

        ApprovalTicketService ticketService =
                new ApprovalTicketService(approvalTicketMapper, clock, idGenerator);
        ApprovalGate gate = new ApprovalGate(toolRegistryMapper, ticketService,
                new ObjectMapper().registerModule(new JavaTimeModule()));
        service = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                collectionMapper, null, agentDelegationMapper, paramConstraintMapper, gate,
                QuotaService.disabled());
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ==================== 用例 1：高风险 → REQUIRE_APPROVAL ====================

    @Test
    @DisplayName("#1 高风险工具 + 有权限 → REQUIRE_APPROVAL，且带工单号与“若批准后”的范围")
    void case1HighRiskGetsApproval() {
        when(toolRegistryMapper.selectRiskLevel(TENANT, TOOL)).thenReturn("HIGH");
        when(approvalTicketMapper.findPending(any(), any())).thenReturn(null);
        when(approvalTicketMapper.insertPending(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);

        CheckDtos.Response response = service.check(plainRequest());

        assertEquals("REQUIRE_APPROVAL", response.decision());
        assertEquals(TICKET, response.approvalTicketId());
        assertEquals(NOW.plus(ApprovalTicketService.DEFAULT_TTL), response.approvalExpiresAt());
        assertTrue(response.reason().startsWith("APPROVAL_REQUIRED: HIGH / " + TICKET), response.reason());
        // "若批准后"的范围必须原样带出，否则批完不知道能看什么
        assertNotNull(response.rowFilters());
        assertFalse(response.rowFilters().isEmpty());
        assertNotNull(response.scopePolicyHash());
    }

    // ==================== 用例 2：Agent 场景同样适用 ====================

    @Test
    @DisplayName("#2 Agent 场景同样适用（风险判定不因调用者是 Agent 而改变）")
    void case2AgentAlsoRequiresApproval() {
        when(toolRegistryMapper.selectRiskLevel(TENANT, TOOL)).thenReturn("HIGH");
        when(approvalTicketMapper.findPending(any(), any())).thenReturn(null);
        when(approvalTicketMapper.insertPending(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);

        CheckDtos.Response response = service.check(agentRequest());

        assertEquals("REQUIRE_APPROVAL", response.decision());
        assertEquals(TICKET, response.approvalTicketId());
    }

    // ============ 用例 3：MEDIUM / 未登记 → 行为不变（ALLOW，无审批键） ============

    @Test
    @DisplayName("#3 非 HIGH（MEDIUM / 未登记）→ 仍是 ALLOW，且不含审批字段")
    void case3NonHighUnchanged() throws Exception {
        when(toolRegistryMapper.selectRiskLevel(TENANT, TOOL)).thenReturn("MEDIUM");

        CheckDtos.Response response = service.check(plainRequest());

        assertEquals("ALLOW", response.decision());
        assertNull(response.approvalTicketId());
        assertNull(response.approvalExpiresAt());
        JsonNode json = WIRE.readTree(WIRE.writeValueAsString(response));
        assertFalse(json.has("approval_ticket_id"), "非审批场景不得多出该键");
        assertFalse(json.has("approval_expires_at"));
        verify(approvalTicketMapper, never()).insertPending(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    // ============ 用例 4：非工具动作即使登记为 HIGH 也不过闸门 ============

    @Test
    @DisplayName("#4 非 tool:* 动作不过闸门（审批只作用于工具调用）")
    void case4NonToolActionBypassesGate() {
        CheckDtos.Request request = new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(ZHANG_ID, null),
                null, "order:read",
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-HD")),
                new CheckDtos.Context(null, null, null));

        CheckDtos.Response response = service.check(request);

        assertEquals("ALLOW", response.decision(), response.reason());
        verify(toolRegistryMapper, never()).selectRiskLevel(any(), any());
    }

    // ==================== 用例 5：幂等（未决期间复用） ====================

    @Test
    @DisplayName("#5 已有未决工单 → 复用同一张，不新建")
    void case5ReusesPendingTicket() {
        when(toolRegistryMapper.selectRiskLevel(TENANT, TOOL)).thenReturn("HIGH");
        ApprovalTicketRow existing = new ApprovalTicketRow();
        existing.setTicketId("TKT-OLD");
        existing.setStatus("PENDING");
        existing.setExpiresAt(NOW.plusSeconds(600));
        when(approvalTicketMapper.findPending(any(), any())).thenReturn(existing);

        CheckDtos.Response response = service.check(plainRequest());

        assertEquals("REQUIRE_APPROVAL", response.decision());
        assertEquals("TKT-OLD", response.approvalTicketId());
        assertEquals(NOW.plusSeconds(600), response.approvalExpiresAt());
        verify(approvalTicketMapper, never()).insertPending(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    // ============ 用例 6：并发插入冲突 → 读回别人的单 ============

    @Test
    @DisplayName("#6 插入时被并发抢先（返回 0）→ 读回别人的工单，而不是报错")
    void case6LosesInsertRaceAndReadsBack() {
        when(toolRegistryMapper.selectRiskLevel(TENANT, TOOL)).thenReturn("HIGH");
        ApprovalTicketRow raced = new ApprovalTicketRow();
        raced.setTicketId("TKT-RACE");
        raced.setStatus("PENDING");
        raced.setExpiresAt(NOW.plusSeconds(900));
        // 第一次查不到 → 插入返回 0（冲突）→ 第二次读到别人的单
        when(approvalTicketMapper.findPending(any(), any())).thenReturn(null, raced);

        CheckDtos.Response response = service.check(plainRequest());

        assertEquals("REQUIRE_APPROVAL", response.decision());
        assertEquals("TKT-RACE", response.approvalTicketId());
    }

    // ============ 用例 7：拿不到工单 → DENY（不能绕过审批） ============

    @Test
    @DisplayName("#7 建单失败且读不到 → DENY APPROVAL_TICKET_UNAVAILABLE（不放行）")
    void case7NoTicketMeansDeny() {
        when(toolRegistryMapper.selectRiskLevel(TENANT, TOOL)).thenReturn("HIGH");
        when(approvalTicketMapper.findPending(any(), any())).thenReturn(null);
        when(approvalTicketMapper.insertPending(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(0);
        when(approvalTicketMapper.findPending(any(), any())).thenReturn(null, null);

        CheckDtos.Response response = service.check(plainRequest());

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("APPROVAL_TICKET_UNAVAILABLE"),
                response.reason());
        assertNull(response.approvalTicketId());
    }

    // ============ 用例 8：日志列 decision + approval_ticket_id ============

    @Test
    @DisplayName("#8 决策日志：decision=REQUIRE_APPROVAL，approval_ticket_id 单列写入")
    void case8LogsDecisionAndTicketColumn() {
        when(toolRegistryMapper.selectRiskLevel(TENANT, TOOL)).thenReturn("HIGH");
        when(approvalTicketMapper.findPending(any(), any())).thenReturn(null);
        when(approvalTicketMapper.insertPending(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);

        service.check(plainRequest());

        ArgumentCaptor<String> decisionCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> ticketCaptor = ArgumentCaptor.forClass(String.class);
        verify(logMapper).insert(
                any(), any(), any(), any(), decisionCaptor.capture(),
                nullable(Integer.class), nullable(Long.class),
                any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), ticketCaptor.capture());
        assertEquals("REQUIRE_APPROVAL", decisionCaptor.getValue());
        assertEquals(TICKET, ticketCaptor.getValue());
    }

    // ============================== 夹具 ==============================

    private static AgentDelegationRow delegation() {
        AgentDelegationRow row = new AgentDelegationRow();
        row.setDelegationId("DLG-1");
        row.setAgentId(AGENT_ID);
        row.setOnBehalfOf(ZHANG_ID);
        row.setActingAssignmentId(ZHANG_ASG);
        row.setGrantedBy("P-ADMIN");
        row.setStatus("ACTIVE");
        row.setValidFrom(Instant.parse("2025-01-01T00:00:00Z"));
        row.setValidTo(Instant.parse("9999-12-31T00:00:00Z"));
        row.setTransactionFrom(Instant.parse("2025-01-01T00:00:00Z"));
        row.setTransactionTo(Instant.parse("9999-12-31T00:00:00Z"));
        return row;
    }

    private static AssignmentSnapshotRow assignment(String assignmentId, String partyId, String orgUnitId) {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId(assignmentId);
        row.setPartyId(partyId);
        row.setOrgUnitId(orgUnitId);
        row.setVersionNo(1);
        row.setValidFrom(Instant.parse("2025-01-01T00:00:00Z"));
        row.setValidTo(Instant.parse("2027-01-01T00:00:00Z"));
        row.setTransactionFrom(Instant.parse("2025-01-01T00:00:00Z"));
        row.setTransactionTo(Instant.parse("9999-12-31T00:00:00Z"));
        return row;
    }

    private static AuthzGrantRow grant(String roleCode) {
        AuthzGrantRow grant = new AuthzGrantRow();
        grant.setRoleAssignmentId("RA-" + roleCode);
        grant.setRoleCode(roleCode);
        grant.setRoleId("RID-" + roleCode);
        grant.setPolicyId("SP-" + roleCode);
        grant.setScopeType("ORG");
        grant.setScopeRuleType("ORG_TREE");
        grant.setScopeRuleValue("{\"org_unit_id\":\"OU-HD\"}");
        grant.setViewId(VIEW);
        return grant;
    }

    private static CheckDtos.Request plainRequest() {
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(ZHANG_ID, null),
                null, "tool:call",
                new CheckDtos.Resource("tool", TOOL, Map.of("org_id", "OU-HD")),
                new CheckDtos.Context(null, null, null));
    }

    private static CheckDtos.Request agentRequest() {
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(AGENT_ID, null, AGENT_ID, ZHANG_ID),
                null, "tool:call",
                new CheckDtos.Resource("tool", TOOL, Map.of("org_id", "OU-HD")),
                new CheckDtos.Context(null, null, null));
    }
}
