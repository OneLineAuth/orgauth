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
import com.orgauth.authz.infra.ResourceOwnershipMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 身份越权入口回归（评审 v1.1 #3，严重）：{@code subject.party_id} 必须与令牌主体绑定。
 *
 * <p>旧实现身份全取自 body：调用方传任意 {@code party_id} 就能取回该人的 {@code row_filters}。
 * 现在按调用方类型分流：
 * <ul>
 *   <li>令牌携带 party（管理端 / 本地管理员）→ 不等即 {@code 403 TS-AUTH-1002}，
 *       而且<b>在任何任职解析之前</b>拒绝（否则就成了"探测他人任职状态"的接口）；</li>
 *   <li>令牌为服务级 API Key（无 party）→ 允许声明 subject，但决策日志必须记录
 *       {@code client_id}（{@code authz_decision_log.client_id} 与 payload 双写）。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class AuthorizationTokenSubjectBindingTest {

    private static final String TENANT = "T-BIND";
    private static final String TOKEN_PARTY = "P-TOKEN";
    private static final String DECLARED_PARTY = "P-DECLARED";
    private static final String ACTION = "order:read";
    private static final Instant NOW = Instant.parse("2026-11-13T03:00:00Z");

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
        lenient().when(idGenerator.nextId()).thenReturn("LOG-1");
        lenient().when(isolationMapper.selectCurrentIsolationUnit(anyString(), anyString()))
                .thenReturn(IsolationTestSupport.unit("IU-1"));
        service = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                org.mockito.Mockito.mock(com.orgauth.authz.infra.CollectionMapper.class));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        ActorContext.clear();
        CallerContext.clear();
    }

    @Test
    @DisplayName("令牌带 party 且与 subject 相同：正常判定")
    void matchingTokenPartyIsAccepted() {
        ActorContext.set(TOKEN_PARTY);
        stubSingleAssignment(TOKEN_PARTY);
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(TOKEN_PARTY), eq("ASG-1"),
                eq(ACTION), any(), any())).thenReturn(List.of(allGrant()));

        CheckDtos.Response response = service.check(request(TOKEN_PARTY));

        assertEquals("ALLOW", response.decision());
        assertEquals("ASG-1", response.subjectContext().assignmentId());
        assertEquals("LE-1", response.subjectContext().legalEntityId());
    }

    @Test
    @DisplayName("令牌带 party 但 subject 是别人：403 TS-AUTH-1002，且不解析任职（不泄露他人状态）")
    void mismatchedTokenPartyIsForbiddenBeforeAssignmentResolution() {
        ActorContext.set(TOKEN_PARTY);

        BizException ex = assertThrows(BizException.class,
                () -> service.check(request(DECLARED_PARTY)));

        assertEquals("TS-AUTH-1002", ex.getCode());
        assertEquals(403, ex.getHttpStatus());
        assertEquals("SUBJECT_NOT_REPRESENTED_BY_TOKEN",
                ((Map<?, ?>) ex.getData()).get("reason"));
        // 关键：不得先查任职再比对——否则返回 1005/1006 就成了"他人任职探测器"
        verify(sessionMapper, never()).selectValidAssignments(any(), any(), any(), any());
        verify(sessionMapper, never()).selectAssignmentHistory(any(), any());
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("令牌带 party 且显式 acting_assignment_id：同样先比对 party，不查任职历史")
    void mismatchedTokenPartyWithExplicitAssignmentIsAlsoForbidden() {
        ActorContext.set(TOKEN_PARTY);

        BizException ex = assertThrows(BizException.class,
                () -> service.check(requestWithAssignment(DECLARED_PARTY, "ASG-OTHER")));

        assertEquals("TS-AUTH-1002", ex.getCode());
        verify(sessionMapper, never()).selectAssignmentHistory(any(), any());
    }

    @Test
    @DisplayName("服务级 API Key（无 party）：允许声明 subject，决策日志记录 client_id")
    void serviceLevelKeyMayDeclareSubjectAndLogsClientId() throws Exception {
        // ActorContext 未设置 = 令牌没有 party（服务级 API Key）
        CallerContext.set("crm-prod");
        stubSingleAssignment(DECLARED_PARTY);
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(DECLARED_PARTY), eq("ASG-1"),
                eq(ACTION), any(), any())).thenReturn(List.of(allGrant()));

        CheckDtos.Response response = service.check(request(DECLARED_PARTY));

        assertEquals("ALLOW", response.decision());
        assertEquals("LE-1", response.subjectContext().legalEntityId());

        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(logMapper).insert(eq("LOG-1"), eq(TENANT), eq(DECLARED_PARTY), payload.capture(),
                anyString(), anyInt(), anyLong(), nullable(String.class), anyString(), any(),
                eq("crm-prod"), anyString(), any(), any(), anyString(),
                eq("IU-1"), eq("IU-1"), nullable(String.class),
                nullable(String.class), nullable(Integer.class), nullable(Integer.class),
                nullable(String.class), nullable(String.class), nullable(String.class),
                // Agent 与委托 / V38：agent_id / on_behalf_of / delegation_id（普通请求为 null）
                nullable(String.class), nullable(String.class), nullable(String.class),
                    nullable(String.class));
        // 列上有 client_id，payload 里也要有：审计与统计口径必须能对上
        assertNotNull(payload.getValue());
        assertTrue(payload.getValue().contains("\"client_id\":\"crm-prod\""),
                "服务代调用必须能在日志里追到 client_id：" + payload.getValue());
        assertTrue(payload.getValue().contains(DECLARED_PARTY),
                "调用方声明的 subject 必须原样留档");
    }

    @Test
    @DisplayName("dev/网关模式下 ActorContext 为 ANONYMOUS：按服务级规则放行（不误拒）")
    void anonymousActorIsTreatedAsServiceLevel() {
        ActorContext.set(ActorContext.ANONYMOUS);
        stubSingleAssignment(DECLARED_PARTY);
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(DECLARED_PARTY), eq("ASG-1"),
                eq(ACTION), any(), any())).thenReturn(List.of(allGrant()));

        assertEquals("ALLOW", service.check(request(DECLARED_PARTY)).decision());
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private void stubSingleAssignment(String partyId) {
        lenient().when(sessionMapper.selectValidAssignments(eq(TENANT), eq(partyId), any(), any()))
                .thenReturn(List.of(assignmentRow(partyId)));
    }

    private static AssignmentSnapshotRow assignmentRow(String partyId) {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId("ASG-1");
        row.setPartyId(partyId);
        row.setLegalEntityId("LE-1");
        row.setOrgUnitId("OU-1");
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

    private static CheckDtos.Request request(String partyId) {
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(partyId, null),
                null,
                ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-1")),
                new CheckDtos.Context(null, null, null));
    }

    private static CheckDtos.Request requestWithAssignment(String partyId, String assignmentId) {
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(partyId, assignmentId),
                null,
                ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-1")),
                new CheckDtos.Context(null, null, null));
    }
}
