package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orgauth.authz.infra.AssignmentSnapshotRow;
import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.AuthzGrantRow;
import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.authz.infra.AuthzSessionMapper;
import com.orgauth.authz.infra.ExplicitDenyMapper;
import com.orgauth.authz.infra.IsolationMapper;
import com.orgauth.authz.infra.IsolationUnitRow;
import com.orgauth.authz.infra.PenetrationGrantRow;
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
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADR-015 D4/D5/D7/D8：隔离闸门的六条必测行为。
 *
 * <p><b>为什么每条 DENY 都要断言 {@code selectGrantsByAssignment} 从未被调用</b>：
 * 只断言 {@code decision=DENY} 无法区分"读了全部授权后恰好拒绝"与"根本没读授权"，
 * 前者在授权数据稍有变化时就会变成 ALLOW——这正是 v1.1 fail-open 的根因。
 * G6 判据要求用 mapper 调用证明"在查授权之前切断"。</p>
 */
@ExtendWith(MockitoExtension.class)
class AuthorizationIsolationGateTest {

    private static final String TENANT = "T-ISO";
    private static final String PARTY = "P-ISO";
    private static final String ACTION = "order:read";
    private static final Instant NOW = Instant.parse("2026-11-16T03:00:00Z");

    private static final String SUBJECT_ORG = "OU-SUBJ";
    private static final String RESOURCE_ORG = "OU-RES";
    private static final String UNIT_A = "IU-A";
    private static final String UNIT_B = "IU-B";

    @Mock
    private AuthzQueryMapper mapper;
    @Mock
    private ClockProvider clock;
    @Mock
    private AuthzDecisionLogMapper logMapper;
    @Mock
    private IdGenerator idGenerator;
    @Mock
    private ResourceOwnershipMapper ownershipMapper;
    @Mock
    private ExplicitDenyMapper explicitDenyMapper;
    @Mock
    private AuthzSessionMapper sessionMapper;
    @Mock
    private IsolationMapper isolationMapper;
    @Mock
    private AuditTrail auditTrail;

    private AuthorizationAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        lenient().when(clock.now()).thenReturn(NOW);
        lenient().when(idGenerator.nextId()).thenReturn("LOG-ISO");
        lenient().when(sessionMapper.selectValidAssignments(anyString(), anyString(), any(), any()))
                .thenReturn(List.of(assignment()));
        lenient().when(sessionMapper.selectDimensions(anyString())).thenReturn(List.of());
        lenient().when(mapper.selectPolicyVersion(TENANT)).thenReturn(7);
        lenient().when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-ISO"),
                eq(ACTION), any(), any())).thenReturn(List.of(allGrant()));

        service = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                org.mockito.Mockito.mock(com.orgauth.authz.infra.CollectionMapper.class));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("1 同单元：闸门放行，正常走授权判定（ALLOW）")
    void sameUnitPassesGateAndEvaluatesNormally() {
        stubUnits(UNIT_A, "ROOT.A", UNIT_A, "ROOT.A");
        lenient().when(isolationMapper.selectTenantIsolationUnitCount(TENANT)).thenReturn(1);

        CheckDtos.Response response = service.check(request());

        assertEquals("ALLOW", response.decision());
        assertEquals("ALL", response.rowFilters().get(0).op(), "单单元租户仍下发裸 ALL（回归）");
        verify(mapper).selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-ISO"),
                eq(ACTION), eq(NOW), eq(NOW));
        verifyLoggedIsolation(UNIT_A, UNIT_A, null);
    }

    @Test
    @DisplayName("2 跨单元无穿透：就地 DENY ISOLATION_CROSS_UNIT，且从未查授权")
    void crossUnitWithoutPenetrationDeniesBeforeReadingGrants() {
        stubUnits(UNIT_A, "ROOT.A", UNIT_B, "ROOT.B");
        when(isolationMapper.selectPenetrationGrant(eq(TENANT), eq(PARTY), eq("ROOT.B"),
                eq("order"), eq(NOW))).thenReturn(null);

        CheckDtos.Response response = service.check(request());

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("ISOLATION_CROSS_UNIT:"), response.reason());
        assertTrue(response.rowFilters().isEmpty());
        // 核心断言：DENY 路径上不得读授权表，也不得读显式拒绝（闸门在两者之前）
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
        verify(explicitDenyMapper, never()).match(any(), any(), any(), any(), any());
        verifyLoggedIsolation(UNIT_A, UNIT_B, null);
    }

    @Test
    @DisplayName("3 跨单元有穿透：放行；日志带 penetration_grant_id；审计有独立事件与理由/批准人")
    void crossUnitWithPenetrationAllowsAndLeavesTrace() {
        stubUnits(UNIT_A, "ROOT.A", UNIT_B, "ROOT.B");
        PenetrationGrantRow grant = new PenetrationGrantRow();
        grant.setGrantId("IPG-1");
        grant.setFromIsolationUnitId(UNIT_A);
        grant.setTargetIsolationUnitId(UNIT_B);
        grant.setReason("集团审计临时调阅");
        grant.setApprovedBy("APPROVER-1");
        when(isolationMapper.selectPenetrationGrant(eq(TENANT), eq(PARTY), eq("ROOT.B"),
                eq("order"), eq(NOW))).thenReturn(grant);
        lenient().when(isolationMapper.selectTenantIsolationUnitCount(TENANT)).thenReturn(2);

        CheckDtos.Response response = service.check(request());

        assertEquals("ALLOW", response.decision());
        // 穿透就是穿透：授权判定仍然必须执行（不是跳过授权）
        verify(mapper).selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-ISO"),
                eq(ACTION), eq(NOW), eq(NOW));
        verifyLoggedIsolation(UNIT_A, UNIT_B, "IPG-1");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> diff =
                ArgumentCaptor.forClass((Class<Map<String, Object>>) (Class<?>) Map.class);
        verify(auditTrail).recordAs(eq(PARTY), eq("ISOLATION_PENETRATION"),
                eq("ISOLATION_UNIT"), eq(UNIT_B), isNull(), isNull(), diff.capture());
        assertEquals("IPG-1", diff.getValue().get("grant_id"));
        assertEquals(UNIT_A, diff.getValue().get("from_unit"));
        assertEquals(UNIT_B, diff.getValue().get("to_unit"));
        assertEquals("集团审计临时调阅", diff.getValue().get("reason"), "R2：审计必须带理由");
        assertEquals("APPROVER-1", diff.getValue().get("approved_by"), "R2：审计必须带批准人");
    }

    @Test
    @DisplayName("4 主体无归属：DENY ISOLATION_UNRESOLVED，不查显式拒绝/授权/穿透")
    void unresolvedSubjectUnitDeniesWithoutReadingAnything() {
        when(isolationMapper.selectCurrentIsolationUnit(TENANT, SUBJECT_ORG)).thenReturn(null);
        when(isolationMapper.selectCurrentIsolationUnit(TENANT, RESOURCE_ORG))
                .thenReturn(IsolationTestSupport.unit(UNIT_B, "ROOT.B"));

        CheckDtos.Response response = service.check(request());

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("ISOLATION_UNRESOLVED:"), response.reason());
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
        verify(explicitDenyMapper, never()).match(any(), any(), any(), any(), any());
        verify(isolationMapper, never()).selectPenetrationGrant(any(), any(), any(), any(), any());
        verifyLoggedIsolation(null, UNIT_B, null);
    }

    @Test
    @DisplayName("5 多单元租户：ALL 不得下裸 ALL，改为 org_id + ISOLATION + 单元 ID")
    void multiUnitTenantGetsIsolationRowFilter() {
        stubUnits(UNIT_A, "ROOT.A", UNIT_A, "ROOT.A");
        when(isolationMapper.selectTenantIsolationUnitCount(TENANT)).thenReturn(2);

        CheckDtos.Response response = service.check(request());

        assertEquals("ALLOW", response.decision());
        assertEquals(1, response.rowFilters().size());
        CheckDtos.RowFilter filter = response.rowFilters().get(0);
        assertEquals("org_id", filter.field());
        assertEquals("ISOLATION", filter.op());
        assertEquals(UNIT_A, filter.value());
        assertTrue(!"ALL".equals(filter.op()), "多单元租户绝不能下发裸 ALL");
    }

    @Test
    @DisplayName("6 单单元租户：仍为 ALL（回归，不得因 D8 收窄存量行为）")
    void singleUnitTenantStillGetsAll() {
        stubUnits(UNIT_A, "ROOT.A", UNIT_A, "ROOT.A");
        when(isolationMapper.selectTenantIsolationUnitCount(TENANT)).thenReturn(1);

        CheckDtos.Response response = service.check(request());

        assertEquals("ALLOW", response.decision());
        assertEquals("ALL", response.rowFilters().get(0).op());
        assertNull(response.rowFilters().get(0).value());
    }

    /**
     * P0-1：统计行缺失时按 0 处理，判定只做一次主键点查；绝不回退到
     * {@code COUNT(DISTINCT isolation_unit_id)} 全表扫描（该方法已从 mapper 删除，
     * SQL 层面的硬断言见 {@code IsolationMapperSqlTest}）。
     */
    @Test
    @DisplayName("7 P0-1 统计行缺失：按 0 处理，不回退全表 count")
    void missingIsolationStatIsTreatedAsZero() {
        stubUnits(UNIT_A, "ROOT.A", UNIT_A, "ROOT.A");
        when(isolationMapper.selectTenantIsolationUnitCount(TENANT)).thenReturn(null);

        CheckDtos.Response response = service.check(request());

        assertEquals("ALLOW", response.decision());
        assertEquals("ALL", response.rowFilters().get(0).op(),
                "0 个单元 ≠ 多单元：不启用 ISOLATION 行过滤");
        verify(isolationMapper, times(1)).selectTenantIsolationUnitCount(TENANT);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private void stubUnits(String subjectUnit, String subjectPath,
                           String resourceUnit, String resourcePath) {
        IsolationUnitRow subject = IsolationTestSupport.unit(subjectUnit, subjectPath);
        IsolationUnitRow resource = IsolationTestSupport.unit(resourceUnit, resourcePath);
        lenient().when(isolationMapper.selectCurrentIsolationUnit(TENANT, SUBJECT_ORG))
                .thenReturn(subject);
        lenient().when(isolationMapper.selectCurrentIsolationUnit(TENANT, RESOURCE_ORG))
                .thenReturn(resource);
    }

    private void verifyLoggedIsolation(String expectedSubjectUnitId,
                                       String expectedResourceUnitId,
                                       String expectedGrantId) {
        ArgumentCaptor<String> subjectUnit = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> resourceUnit = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> grantId = ArgumentCaptor.forClass(String.class);
        verify(logMapper).insert(any(), any(), any(), any(), any(), anyInt(), anyLong(),
                any(), any(), any(), any(), any(), any(), any(), any(),
                subjectUnit.capture(), resourceUnit.capture(), grantId.capture(),
                any(), any(), any(), nullable(String.class),
                nullable(String.class), nullable(String.class),
                // Agent 与委托 / V38：agent_id / on_behalf_of / delegation_id（普通请求为 null）
                nullable(String.class), nullable(String.class), nullable(String.class),
                    nullable(String.class));
        assertEquals(expectedSubjectUnitId, subjectUnit.getValue());
        assertEquals(expectedResourceUnitId, resourceUnit.getValue());
        assertEquals(expectedGrantId, grantId.getValue());
    }

    private static AssignmentSnapshotRow assignment() {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId("ASG-ISO");
        row.setPartyId(PARTY);
        row.setLegalEntityId("LE-ISO");
        row.setOrgUnitId(SUBJECT_ORG);
        row.setVersionNo(1);
        row.setValidFrom(NOW.minusSeconds(86_400 * 365));
        row.setValidTo(NOW.plusSeconds(86_400 * 365));
        row.setTransactionFrom(NOW.minusSeconds(86_400 * 365));
        row.setTransactionTo(NOW.plusSeconds(86_400 * 365));
        return row;
    }

    private static AuthzGrantRow allGrant() {
        AuthzGrantRow grant = new AuthzGrantRow();
        grant.setRoleCode("R-ALL");
        grant.setScopeType("GLOBAL");
        grant.setScopeRuleType("ALL");
        return grant;
    }

    private static CheckDtos.Request request() {
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(PARTY, null),
                null,
                ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", RESOURCE_ORG)),
                new CheckDtos.Context(null, null, null));
    }
}
