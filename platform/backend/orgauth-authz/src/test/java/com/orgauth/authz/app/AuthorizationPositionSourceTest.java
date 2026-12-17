package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orgauth.authz.infra.AssignmentSnapshotRow;
import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.AuthzGrantRow;
import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.authz.infra.AuthzSessionMapper;
import com.orgauth.authz.infra.CollectionMapper;
import com.orgauth.authz.infra.ExplicitDenyMapper;
import com.orgauth.authz.infra.IsolationMapper;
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

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADR-019 D2：岗位源与任职源的合并语义（v1.6 唯一功能判据）。
 *
 * <p>这里锁死四件事：
 * <ol>
 *   <li>{@code position_id} 为空 → 岗位源 <b>0 次调用</b>（存量行为逐字不变）；</li>
 *   <li>只有岗位授权 → ALLOW，且 reason 能看出 Sources:POSITION（不得误判 NO_GRANT）；</li>
 *   <li>两源同角色 → 单条 ALLOW，{@code grant_sources} 同时含两值；</li>
 *   <li>并集为空才 DENY（空集判定在并集之后）。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class AuthorizationPositionSourceTest {

    private static final String TENANT = "T-POS";
    private static final String PARTY = "P-POS";
    private static final String ACTION = "org:read";
    private static final String ASG = "ASG-POS";
    private static final String POSITION = "190000000000000001";
    private static final String OTHER_POSITION = "190000000000000002";
    private static final Instant NOW = Instant.parse("2026-11-18T08:00:00Z");

    @Mock private AuthzQueryMapper mapper;
    @Mock private ClockProvider clock;
    @Mock private AuthzDecisionLogMapper logMapper;
    @Mock private IdGenerator idGenerator;
    @Mock private ResourceOwnershipMapper ownershipMapper;
    @Mock private ExplicitDenyMapper explicitDenyMapper;
    @Mock private AuthzSessionMapper sessionMapper;
    @Mock private IsolationMapper isolationMapper;
    @Mock private AuditTrail auditTrail;

    private AuthorizationAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        lenient().when(clock.now()).thenReturn(NOW);
        lenient().when(idGenerator.nextId()).thenReturn("LOG-POS");
        lenient().when(mapper.selectPolicyVersion(TENANT)).thenReturn(9);
        IsolationTestSupport.stubSameUnit(isolationMapper, "IU-1");
        service = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                mock(CollectionMapper.class));
        lenient().when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of());
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("position_id 为空：岗位源 0 次调用，ASSIGNMENT 结果与 v1.5 逐字一致")
    void nullPositionNeverQueriesPositionSource() {
        stubAssignment(null);
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq(ASG), eq(ACTION), any(), any()))
                .thenReturn(List.of(grant("RA-ASSIGNMENT", "R-ALL")));

        CheckDtos.Response response = service.check(request(null, null));

        assertEquals("ALLOW", response.decision());
        assertEquals("Role:R-ALL", response.reason(), "assignment-only 的 reason 不得被岗位后缀改变");
        assertEquals(List.of("ASSIGNMENT"), response.grantSources());
        verify(mapper, never()).selectPositionGrantsByAssignment(
                any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("只有岗位授权：ALLOW（不是 NO_GRANT_IN_DIMENSION），reason/grant_sources 能看出岗位来源")
    void positionOnlyGrantAllows() {
        stubAssignment(POSITION);
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq(ASG), eq(ACTION), any(), any()))
                .thenReturn(List.of());
        when(mapper.selectPositionGrantsByAssignment(
                eq(TENANT), eq(PARTY), eq(ASG), eq(POSITION), eq(ACTION), any(), any()))
                .thenReturn(List.of(grant("RA-POSITION", "R-POS")));

        CheckDtos.Response response = service.check(request(null, null));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertEquals(List.of("POSITION"), response.grantSources());
        assertTrue(response.reason().contains("Sources:POSITION"), response.reason());
        assertEquals(POSITION, response.subjectContext().positionId());
    }

    @Test
    @DisplayName("两源同角色：单条 ALLOW，grant_sources 同时含 ASSIGNMENT 与 POSITION")
    void bothSourcesAreMerged() {
        stubAssignment(POSITION);
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq(ASG), eq(ACTION), any(), any()))
                .thenReturn(List.of(grant("RA-ASSIGNMENT", "R-ALL")));
        when(mapper.selectPositionGrantsByAssignment(
                eq(TENANT), eq(PARTY), eq(ASG), eq(POSITION), eq(ACTION), any(), any()))
                .thenReturn(List.of(grant("RA-POSITION", "R-ALL")));

        CheckDtos.Response response = service.check(request(null, null));

        assertEquals("ALLOW", response.decision());
        assertEquals(List.of("ASSIGNMENT", "POSITION"), response.grantSources());
        assertEquals("Role:R-ALL;Sources:ASSIGNMENT,POSITION", response.reason());
    }

    @Test
    @DisplayName("两源并集为空：才 DENY NO_GRANT_IN_DIMENSION（空集判定在并集之后）")
    void emptyUnionDeniesWithExistingReason() {
        stubAssignment(POSITION);
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq(ASG), eq(ACTION), any(), any()))
                .thenReturn(List.of());
        when(mapper.selectPositionGrantsByAssignment(
                eq(TENANT), eq(PARTY), eq(ASG), eq(POSITION), eq(ACTION), any(), any()))
                .thenReturn(List.of());

        CheckDtos.Response response = service.check(request(null, null));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("NO_GRANT_IN_DIMENSION:"), response.reason());
        // 有 position_id 时必须发起岗位源查询（不能因为任职源为空就跳过）
        verify(mapper).selectPositionGrantsByAssignment(
                eq(TENANT), eq(PARTY), eq(ASG), eq(POSITION), eq(ACTION), any(), any());
    }

    @Test
    @DisplayName("跨隔离单元 DENY：岗位源与任职源都从未被调用（G6/G11 证明方式不变）")
    void crossUnitDenyBeforeAnyGrantRead() {
        stubAssignment(POSITION);
        IsolationTestSupport.stubSameUnit(isolationMapper, "IU-1");
        // 资源侧换到另一个单元，制造跨单元；无穿透授权。
        when(isolationMapper.selectCurrentIsolationUnit(TENANT, "OU-RES"))
                .thenReturn(IsolationTestSupport.unit("IU-2", "ROOT.B"));
        when(isolationMapper.selectCurrentIsolationUnit(TENANT, "OU-SUBJ"))
                .thenReturn(IsolationTestSupport.unit("IU-1", "ROOT.A"));
        when(isolationMapper.selectPenetrationGrant(eq(TENANT), eq(PARTY), eq("ROOT.B"),
                eq("org"), any())).thenReturn(null);

        CheckDtos.Response response = service.check(request(null, null));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("ISOLATION_CROSS_UNIT:"), response.reason());
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
        verify(mapper, never()).selectPositionGrantsByAssignment(
                any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("请求 context_attributes.position_id 被忽略：只用会话任职的 position_id")
    void requestPositionIdIsIgnored() {
        stubAssignment(POSITION);
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq(ASG), eq(ACTION), any(), any()))
                .thenReturn(List.of());
        when(mapper.selectPositionGrantsByAssignment(
                eq(TENANT), eq(PARTY), eq(ASG), eq(POSITION), eq(ACTION), any(), any()))
                .thenReturn(List.of(grant("RA-POSITION", "R-POS")));

        CheckDtos.Response response = service.check(request(null, OTHER_POSITION));

        assertEquals("ALLOW", response.decision());
        assertEquals(POSITION, response.subjectContext().positionId());
        verify(mapper).selectPositionGrantsByAssignment(
                eq(TENANT), eq(PARTY), eq(ASG), eq(POSITION), eq(ACTION), any(), any());
        verify(mapper, never()).selectPositionGrantsByAssignment(
                any(), any(), any(), eq(OTHER_POSITION), any(), any(), any());
    }

    // ------------------------------------------------------------------

    private void stubAssignment(String positionId) {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId(ASG);
        row.setPartyId(PARTY);
        row.setOrgUnitId("OU-SUBJ");
        row.setPositionId(positionId);
        row.setVersionNo(1);
        row.setValidFrom(NOW.minusSeconds(86_400 * 365));
        row.setValidTo(NOW.plusSeconds(86_400 * 365));
        row.setTransactionFrom(NOW.minusSeconds(86_400 * 365));
        row.setTransactionTo(NOW.plusSeconds(86_400 * 365));
        when(sessionMapper.selectValidAssignments(eq(TENANT), eq(PARTY), any(), any()))
                .thenReturn(List.of(row));
    }

    private static AuthzGrantRow grant(String roleAssignmentId, String roleCode) {
        AuthzGrantRow grant = new AuthzGrantRow();
        grant.setRoleAssignmentId(roleAssignmentId);
        grant.setRoleCode(roleCode);
        grant.setScopeType("GLOBAL");
        grant.setScopeRuleType("ALL");
        return grant;
    }

    private static CheckDtos.Request request(String dimension, String requestPositionId) {
        Map<String, String> attrs = requestPositionId == null
                ? Map.of("org_id", "OU-RES")
                : Map.of("org_id", "OU-RES", "position_id", requestPositionId);
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(PARTY, null),
                null,
                ACTION,
                new CheckDtos.Resource("org", "OU-RES", attrs),
                new CheckDtos.Context(null, null, dimension));
    }
}
