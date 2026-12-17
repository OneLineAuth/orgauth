package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.AssignmentSnapshotRow;
import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.authz.infra.AuthzSessionMapper;
import com.orgauth.authz.infra.ExplicitDenyMapper;
import com.orgauth.authz.infra.IsolationMapper;
import com.orgauth.authz.infra.ResourceOwnershipMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 契约 v1.1 §0.4/§0.7：一次取 now、FAST 按"是否传参"判定、batch 整批共用时点且非法参数整批 400。
 */
@ExtendWith(MockitoExtension.class)
class AuthorizationAppServiceTimeSemanticsTest {

    private static final String TENANT = "T-TIME";
    private static final String PARTY = "P-TIME";
    private static final String ACTION = "order:read";
    private static final Instant NOW = Instant.parse("2026-11-12T03:00:00Z");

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
        when(clock.now()).thenReturn(NOW);
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        // v2 契约：/check 必须先解析唯一有效任职；本组用例只关心时点语义，给一条固定任职。
        org.mockito.Mockito.lenient()
                .when(sessionMapper.selectValidAssignments(any(), any(), any(), any()))
                .thenReturn(List.of(assignment("ASG-TIME")));
        IsolationTestSupport.stubSameUnit(isolationMapper, "IU-1");
        service = AuthorizationAppServiceTestFactory.create(mapper, clock, objectMapper, logMapper, idGenerator,
                ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                org.mockito.Mockito.mock(com.orgauth.authz.infra.CollectionMapper.class));
    }

    private static AssignmentSnapshotRow assignment(String assignmentId) {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId(assignmentId);
        row.setPartyId(PARTY);
        row.setOrgUnitId("ORG-1");
        row.setVersionNo(1);
        return row;
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("T1 未传时点参数：FAST，两轴共用同一个 now，且只取一次 now")
    void fastPathUsesSingleNowForBothAxes() {
        CheckDtos.Response response = service.check(request(null, null));

        assertEquals("FAST", response.decisionPath());
        verify(clock, times(1)).now();
        verify(mapper).selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-TIME"),
                eq(ACTION), eq(NOW), eq(NOW));
    }

    @Test
    @DisplayName("传了 as_of=now：值虽等于 now，仍须判为 TEMPORAL")
    void decisionPathIsDecidedByInputPresenceNotValueEquality() {
        CheckDtos.Response response = service.check(request(NOW, null));

        assertEquals("TEMPORAL", response.decisionPath());
        verify(clock, times(1)).now();
        verify(mapper).selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-TIME"),
                eq(ACTION), eq(NOW), eq(NOW));
    }

    @Test
    @DisplayName("batch：整批只取一次 now，所有条目共用同一时刻")
    void batchUsesOneNowForWholeBatch() {
        CheckDtos.BatchResponse response = service.batchCheck(new CheckDtos.BatchRequest(
                List.of(request(null, null), request(null, null))));

        assertEquals(2, response.items().size());
        assertEquals("FAST", response.items().get(0).result().decisionPath());
        assertEquals("FAST", response.items().get(1).result().decisionPath());
        verify(clock, times(1)).now();
        verify(mapper, times(2)).selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-TIME"),
                eq(ACTION), eq(NOW), eq(NOW));
    }

    @Test
    @DisplayName("T9 batch 第 2 条只传 as_known_at：整批 400 TS-AUTHZ-1003，不产生判定/日志")
    void batchRejectsAsKnownAtWithoutAsOf() {
        BizException ex = assertThrows(BizException.class, () -> service.batchCheck(
                new CheckDtos.BatchRequest(List.of(
                        request(null, null),
                        request(null, NOW.minusSeconds(60))))));

        assertEquals("TS-AUTHZ-1003", ex.getCode());
        assertEquals(400, ex.getHttpStatus());
        verifyNoInteractions(mapper);
        verifyNoInteractions(logMapper);
    }

    @Test
    @DisplayName("T9 batch 任一条 as_known_at 晚于 now：整批 400 TS-AUTHZ-1004")
    void batchRejectsFutureAsKnownAt() {
        BizException ex = assertThrows(BizException.class, () -> service.batchCheck(
                new CheckDtos.BatchRequest(List.of(
                        request(null, null),
                        request(NOW, NOW.plusSeconds(1))))));

        assertEquals("TS-AUTHZ-1004", ex.getCode());
        assertEquals(400, ex.getHttpStatus());
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("单条只传 as_known_at 同样 400 TS-AUTHZ-1003")
    void singleCheckRejectsAsKnownAtWithoutAsOf() {
        BizException ex = assertThrows(BizException.class,
                () -> service.check(request(null, NOW.minusSeconds(60))));

        assertEquals("TS-AUTHZ-1003", ex.getCode());
        assertEquals(400, ex.getHttpStatus());
    }

    private static CheckDtos.Request request(Instant asOf, Instant asKnownAt) {
        return new CheckDtos.Request(
                TENANT,
                new CheckDtos.Principal(PARTY),
                ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "ORG-1")),
                new CheckDtos.Context(asOf, asKnownAt));
    }
}
