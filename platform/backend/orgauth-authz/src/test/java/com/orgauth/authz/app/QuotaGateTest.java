package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orgauth.authz.infra.AgentDelegationMapper;
import com.orgauth.authz.infra.AssignmentSnapshotRow;
import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.AuthzGrantRow;
import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.authz.infra.AuthzSessionMapper;
import com.orgauth.authz.infra.CollectionMapper;
import com.orgauth.authz.infra.ExplicitDenyMapper;
import com.orgauth.authz.infra.IsolationMapper;
import com.orgauth.authz.infra.ParamConstraintMapper;
import com.orgauth.authz.infra.QuotaMapper;
import com.orgauth.authz.infra.QuotaRows;
import com.orgauth.authz.infra.ResourceOwnershipMapper;
import com.orgauth.common.audit.AuditTrail;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * 配额闸门（契约 §5.4.3 / §5.4.11）——**第一阶段：只拦不报**。
 *
 * <p>三条用例正好覆盖这次切分的边界：</p>
 * <ol>
 *   <li>Agent 分支超限 → DENY（真拦，不是"回个 remaining 就算"）；</li>
 *   <li>普通请求超限 → 同样 DENY（§5.4.11：去掉 agent_id 不能绕过）；</li>
 *   <li>未配置配额 → 原样放行（不得 DENY，也不得加字段）。</li>
 * </ol>
 * <p>本期**不**断言 `quota` 字段——它还没接进响应，这是刻意的（避免"回了 remaining 却不拦"的中间态）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class QuotaGateTest {

    private static final String TENANT = "T-AI4";
    private static final String ZHANG = "P-ASOF2";
    private static final String ZHANG_ASG = "ASG_ASOF_2";
    private static final String AGENT = "P-AGENT1";
    private static final String AGENT_ASG = "ASG_AGENT1";
    private static final String VIEW = "VIEW-ADMIN";
    private static final String TOOL = "mail.send";
    private static final Instant NOW = Instant.parse("2026-12-07T04:00:00Z");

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
    @Mock private QuotaMapper quotaMapper;

    private AuthorizationAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        lenient().when(clock.now()).thenReturn(NOW);
        lenient().when(mapper.selectPolicyVersion(TENANT)).thenReturn(7);
        lenient().when(sessionMapper.selectValidAssignments(eq(TENANT), eq(ZHANG), any(), any()))
                .thenReturn(List.of(assignment(ZHANG_ASG, ZHANG)));
        lenient().when(sessionMapper.selectAssignmentHistory(eq(TENANT), eq(ZHANG_ASG)))
                .thenReturn(List.of(assignment(ZHANG_ASG, ZHANG)));
        lenient().when(sessionMapper.selectValidAssignments(eq(TENANT), eq(AGENT), any(), any()))
                .thenReturn(List.of(assignment(AGENT_ASG, AGENT)));
        IsolationTestSupport.stubSameUnit(isolationMapper, "IU-1");
        lenient().when(mapper.selectGrantsByAssignment(eq(TENANT), eq(ZHANG), eq(ZHANG_ASG),
                any(), any(), any())).thenReturn(List.of(grant("R-DEPT1")));
        lenient().when(mapper.selectGrantsByAssignment(eq(TENANT), eq(AGENT), eq(AGENT_ASG),
                any(), any(), any())).thenReturn(List.of(grant("R-ADMIN")));
        lenient().when(mapper.selectOrgPath(eq(TENANT), eq(VIEW), any(), any(), any()))
                .thenReturn("ROOT.HD");
        lenient().when(agentDelegationMapper.selectCandidates(eq(TENANT), eq(AGENT), eq(ZHANG),
                any())).thenReturn(List.of(delegation()));
        lenient().when(paramConstraintMapper.selectApplicable(any(), any(), any(), any()))
                .thenReturn(List.of());

        service = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                collectionMapper, null, agentDelegationMapper, paramConstraintMapper, null,
                new QuotaService(quotaMapper, clock, new QuotaWindowResolver(quotaMapper)));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("#1 Agent 分支超限 → DENY + QUOTA_EXCEEDED（真拦）")
    void agentExceededIsDenied() {
        stubPolicyAndBucket(3, 3, false);

        CheckDtos.Response r = service.check(agentRequest());

        assertEquals("DENY", r.decision());
        assertTrue(r.reason().startsWith("QUOTA_EXCEEDED: "), r.reason());
    }

    @Test
    @DisplayName("#2 普通请求超限 → 同样 DENY（去掉 agent_id 不能绕过，§5.4.11）")
    void plainRequestExceededIsDenied() {
        stubPolicyAndBucket(3, 3, false);

        CheckDtos.Response r = service.check(plainRequest());

        assertEquals("DENY", r.decision());
        assertTrue(r.reason().startsWith("QUOTA_EXCEEDED: "), r.reason());
    }

    @Test
    @DisplayName("#3 未配置配额 → 原样放行（未配置=无限制，绝不 DENY）")
    void noPolicyAllows() {
        // 两个窗口都没有 policy
        CheckDtos.Response r = service.check(plainRequest());

        assertEquals("ALLOW", r.decision(), r.reason());
    }

    @Test
    @DisplayName("#4 未装配配额能力 + tool:* → DENY + QUOTA_UNSUPPORTED（fail-closed，不是 EXCEEDED）")
    void unsupportedQuotaDeniesToolActions() {
        AuthorizationAppService withoutQuota = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                collectionMapper, null, agentDelegationMapper, paramConstraintMapper, null, null);

        CheckDtos.Response r = withoutQuota.check(plainRequest());

        assertEquals("DENY", r.decision());
        assertTrue(r.reason().startsWith("QUOTA_UNSUPPORTED: "), r.reason());
        assertTrue(!r.reason().startsWith("QUOTA_EXCEEDED"), "没装配不是用完，前缀不能混");
    }

    @Test
    @DisplayName("#5 未装配配额能力 + 非 tool:* → 照旧 ALLOW（不能把整个判定拖死）")
    void unsupportedQuotaDoesNotAffectOtherActions() {
        AuthorizationAppService withoutQuota = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                collectionMapper, null, agentDelegationMapper, paramConstraintMapper, null, null);
        CheckDtos.Request orderRead = new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(ZHANG, null),
                null, "order:read",
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU_HD")),
                new CheckDtos.Context(null, null, null));

        CheckDtos.Response r = withoutQuota.check(orderRead);

        assertEquals("ALLOW", r.decision(), r.reason());
    }

    @Test
    @DisplayName("#6 Agent 有配额未超 → 响应带 quota，remaining 正确，decision 仍是 ALLOW")
    void agentWithinQuotaReportsQuota() {
        stubPolicyAndBucket(10, 3, false);

        CheckDtos.Response r = service.check(agentRequest());

        assertEquals("ALLOW", r.decision(), r.reason());
        assertEquals(7, r.quota().remaining());
        assertEquals(10, r.quota().limit());
        assertEquals(false, r.quota().wouldExceed());
    }

    @Test
    @DisplayName("#7 Agent 超限 → DENY 且 quota.remaining=0（报与拦同时成立）")
    void agentExceededReportsZeroRemaining() {
        stubPolicyAndBucket(3, 3, false);

        CheckDtos.Response r = service.check(agentRequest());

        assertEquals("DENY", r.decision());
        assertTrue(r.reason().startsWith("QUOTA_EXCEEDED: "), r.reason());
        assertEquals(0, r.quota().remaining());
        assertTrue(r.quota().wouldExceed());
    }

    @Test
    @DisplayName("#8 普通请求超限 → DENY + QUOTA_EXCEEDED，但响应**无** quota 键（§5.4.11）")
    void plainRequestExceededHasNoQuotaField() throws Exception {
        stubPolicyAndBucket(3, 3, false);

        CheckDtos.Response r = service.check(plainRequest());

        assertEquals("DENY", r.decision());
        assertTrue(r.reason().startsWith("QUOTA_EXCEEDED: "), r.reason());
        assertEquals(null, r.quota(), "普通请求不得出现 quota 字段");
        String json = new ObjectMapper().registerModule(new JavaTimeModule())
                .writeValueAsString(r);
        assertTrue(!json.contains("\"quota\""), "键集不能变：" + json.substring(0, Math.min(200, json.length())));
    }

    // ---------------------------------------------------------------- 夹具

    private void stubPolicyAndBucket(long limit, long used, boolean ambiguous) {
        QuotaRows.Policy policy = new QuotaRows.Policy();
        policy.setQuotaPolicyId("QP-1");
        policy.setActionCode("tool:call");
        policy.setToolName(TOOL);
        policy.setWindowKind(QuotaWindow.DAY);
        policy.setLimitAmount(limit);
        lenient().when(quotaMapper.selectPolicyExact(any(), any(), eq("tool:call"), eq(TOOL),
                eq(QuotaWindow.DAY))).thenReturn(policy);
        if (ambiguous) {
            lenient().when(quotaMapper.selectPolicyExact(any(), any(), eq("tool:call"), eq(TOOL),
                    eq(QuotaWindow.MONTH))).thenReturn(policy);
        }
        QuotaRows.Bucket bucket = new QuotaRows.Bucket();
        bucket.setUsed(used);
        bucket.setLimitAmount(limit);
        lenient().when(quotaMapper.selectBucket(any(), any(), any(), any(), any(), any()))
                .thenReturn(bucket);
    }

    private static com.orgauth.authz.infra.AgentDelegationRow delegation() {
        com.orgauth.authz.infra.AgentDelegationRow row =
                new com.orgauth.authz.infra.AgentDelegationRow();
        row.setDelegationId("DLG-1");
        row.setAgentId(AGENT);
        row.setOnBehalfOf(ZHANG);
        row.setActingAssignmentId(ZHANG_ASG);
        row.setGrantedBy("P-ADMIN");
        row.setStatus("ACTIVE");
        row.setValidFrom(Instant.parse("2025-01-01T00:00:00Z"));
        row.setValidTo(Instant.parse("9999-12-31T00:00:00Z"));
        row.setTransactionFrom(Instant.parse("2025-01-01T00:00:00Z"));
        row.setTransactionTo(Instant.parse("9999-12-31T00:00:00Z"));
        return row;
    }

    private static AssignmentSnapshotRow assignment(String id, String party) {        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId(id);
        row.setPartyId(party);
        row.setOrgUnitId("OU_HD");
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
        grant.setScopeRuleValue("{\"org_unit_id\":\"OU_HD\"}");
        grant.setViewId(VIEW);
        return grant;
    }

    private static CheckDtos.Request plainRequest() {
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(ZHANG, null),
                null, "tool:call",
                new CheckDtos.Resource("tool", TOOL, Map.of("org_id", "OU_HD")),
                new CheckDtos.Context(null, null, null));
    }

    private static CheckDtos.Request agentRequest() {
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(AGENT, null, AGENT, ZHANG),
                null, "tool:call",
                new CheckDtos.Resource("tool", TOOL, Map.of("org_id", "OU_HD")),
                new CheckDtos.Context(null, null, null));
    }
}
