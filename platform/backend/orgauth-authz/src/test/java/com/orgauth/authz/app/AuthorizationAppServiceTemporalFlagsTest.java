package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.AuthzGrantRow;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * S4 / S7：只增字段。
 *
 * <ul>
 *   <li>S4 {@code deny_not_time_aware}：命中 explicit_deny_rule 且 TEMPORAL 才为 true。</li>
 *   <li>S7 {@code row_filter_expandable}：TEMPORAL 且 row_filters 含 UNDER 才为 false。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class AuthorizationAppServiceTemporalFlagsTest {

    private static final String TENANT = "T-FLAG";
    private static final String PARTY = "P-FLAG";
    private static final String ACTION = "order:read";
    private static final Instant NOW = Instant.parse("2026-11-12T03:00:00Z");
    private static final Instant BEFORE = NOW.minusSeconds(3600);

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
                .when(sessionMapper.selectValidAssignments(any(), any(), any(), any()))
                .thenReturn(List.of(assignment("ASG-FLAG")));
        IsolationTestSupport.stubSameUnit(isolationMapper, "IU-1");
        service = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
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
    @DisplayName("S4 FAST：命中 explicit_deny_rule 但不带时点参数，deny_not_time_aware=false")
    void explicitDenyOnFastPathIsTimeAware() {
        when(explicitDenyMapper.match(TENANT, PARTY, ACTION, "order", "ORG-1"))
                .thenReturn("该人员已被禁止读取订单");

        CheckDtos.Response response = service.check(request(null, null));

        assertEquals("DENY", response.decision());
        assertEquals("FAST", response.decisionPath());
        assertFalse(response.denyNotTimeAware());
        assertTrue(response.rowFilterExpandable());
    }

    @Test
    @DisplayName("S4 TEMPORAL：命中 explicit_deny_rule 且带时点参数，deny_not_time_aware=true")
    void explicitDenyOnTemporalPathIsNotTimeAware() {
        when(explicitDenyMapper.match(TENANT, PARTY, ACTION, "order", "ORG-1"))
                .thenReturn("该人员已被禁止读取订单");

        CheckDtos.Response response = service.check(request(BEFORE, null));

        assertEquals("DENY", response.decision());
        assertEquals("TEMPORAL", response.decisionPath());
        assertTrue(response.denyNotTimeAware(), "显式拒绝没有时间轴，历史回放必须声明这一点");
        assertTrue(response.rowFilterExpandable(), "DENY 没有 row_filters 需要展开");
    }

    @Test
    @DisplayName("S7 TEMPORAL：row_filters 含 UNDER，row_filter_expandable=false")
    void temporalUnderIsNotExpandable() {
        // 只传 as_of 时，as_known_at 按契约取 now（契约 v1.1 §0.4）。
        when(mapper.selectGrantsByAssignment(TENANT, PARTY, "ASG-FLAG", ACTION, BEFORE, NOW))
                .thenReturn(List.of(orgTreeGrant()));
        when(mapper.selectOrgPath(TENANT, "ADMIN", "U-1", BEFORE, NOW)).thenReturn("A.B");

        CheckDtos.Response response = service.check(request(BEFORE, null));

        assertEquals("ALLOW", response.decision());
        assertEquals("TEMPORAL", response.decisionPath());
        assertFalse(response.rowFilterExpandable(), "历史判定的 UNDER 不能用当前组织快照展开");
        assertFalse(response.denyNotTimeAware());
    }

    @Test
    @DisplayName("S7 FAST：row_filters 含 UNDER，row_filter_expandable=true")
    void fastUnderIsExpandable() {
        when(mapper.selectGrantsByAssignment(TENANT, PARTY, "ASG-FLAG", ACTION, NOW, NOW))
                .thenReturn(List.of(orgTreeGrant()));
        when(mapper.selectOrgPath(TENANT, "ADMIN", "U-1", NOW, NOW)).thenReturn("A.B");

        CheckDtos.Response response = service.check(request(null, null));

        assertEquals("ALLOW", response.decision());
        assertEquals("FAST", response.decisionPath());
        assertTrue(response.rowFilterExpandable(), "FAST 的 UNDER 用当前快照展开是正确的");
        assertFalse(response.denyNotTimeAware());
    }

    @Test
    @DisplayName("S7 TEMPORAL 但不含 UNDER：row_filter_expandable=true")
    void temporalWithoutUnderIsExpandable() {
        AuthzGrantRow grant = new AuthzGrantRow();
        grant.setRoleCode("R-ALL");
        grant.setScopeType("GLOBAL");
        grant.setScopeRuleType("ALL");
        when(mapper.selectGrantsByAssignment(TENANT, PARTY, "ASG-FLAG", ACTION, BEFORE, NOW))
                .thenReturn(List.of(grant));

        CheckDtos.Response response = service.check(request(BEFORE, null));

        assertEquals("ALLOW", response.decision());
        assertEquals("TEMPORAL", response.decisionPath());
        assertTrue(response.rowFilterExpandable());
    }

    private static AuthzGrantRow orgTreeGrant() {
        AuthzGrantRow grant = new AuthzGrantRow();
        grant.setRoleCode("R-ORG");
        grant.setScopeType("ORG_TREE");
        grant.setScopeRuleType("ORG_TREE");
        grant.setScopeRuleValue("{\"org_unit_id\":\"U-1\"}");
        grant.setViewId("ADMIN");
        return grant;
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
