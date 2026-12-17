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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.when;

/**
 * S5 决议：{@code /check} 只增字段——{@code policy_version} 语义不变，
 * 新增 {@code current_policy_version}（最新版本）与恒为 false 的 {@code policy_version_exact}。
 */
@ExtendWith(MockitoExtension.class)
class AuthorizationAppServicePolicyVersionTest {

    private static final String TENANT = "T-PV";
    private static final String PARTY = "P-PV";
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
        org.mockito.Mockito.lenient()
                .when(sessionMapper.selectValidAssignments(org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any()))
                .thenReturn(java.util.List.of(assignment()));
        IsolationTestSupport.stubSameUnit(isolationMapper, "IU-1");
        service = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                org.mockito.Mockito.mock(com.orgauth.authz.infra.CollectionMapper.class));
    }

    private static AssignmentSnapshotRow assignment() {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId("ASG-PV");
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
    @DisplayName("新旧字段共存：policy_version 语义不变，current_policy_version 同值，exact 恒为 false")
    void carriesBothPolicyVersionFields() {
        when(mapper.selectPolicyVersion(TENANT)).thenReturn(7);

        CheckDtos.Response response = service.check(new CheckDtos.Request(
                TENANT,
                new CheckDtos.Principal(PARTY),
                "order:read",
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "ORG-1")),
                new CheckDtos.Context(null, null)));

        assertEquals("7", response.policyVersion(), "旧字段必须保留且语义不变");
        assertEquals("7", response.currentPolicyVersion(), "无版本历史表时当前最新即判定所用值");
        assertFalse(response.policyVersionExact(), "TBD-1 未关闭，必须诚实标记 non-exact");
        assertEquals("FAST", response.decisionPath());
    }
}
