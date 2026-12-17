package com.orgauth.authz.spi;

import com.orgauth.authz.app.AuthorizationAppServiceTestFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orgauth.authz.app.AuthorizationAppService;
import com.orgauth.authz.app.CheckDtos;
import com.orgauth.authz.app.SessionResolutionService;
import com.orgauth.authz.infra.AssignmentSnapshotRow;
import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.AuthzGrantRow;
import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.authz.infra.AuthzSessionMapper;
import com.orgauth.authz.infra.CollectionMapper;
import com.orgauth.authz.infra.ExplicitDenyMapper;
import com.orgauth.authz.infra.IsolationMapper;
import com.orgauth.authz.infra.IsolationUnitRow;
import com.orgauth.authz.infra.PenetrationGrantRow;
import com.orgauth.authz.infra.ResourceOwnershipMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 判定主流程 + SPI 的测试夹具（手工 mock，不依赖 MockitoExtension）。
 *
 * <p>只做一件事：把"一次能走到 ALLOW/DENY 的判定"所必需的桩全部摆好，
 * 让各用例专注在 SPI 相关的断言上。</p>
 */
final class SpiAppFixture {

    static final String TENANT = "T-APP-SPI";
    static final String PARTY = "P-APP-SPI";
    static final String ASSIGNMENT = "ASG-APP-SPI";
    static final String SUBJECT_ORG = "OU-SUBJ";
    static final String RESOURCE_ORG = "OU-RES";
    static final String UNIT_A = "IU-A";
    static final String UNIT_B = "IU-B";
    static final String ACTION = "order:read";
    static final Instant NOW = Instant.parse("2026-11-16T03:00:00Z");

    final AuthzQueryMapper mapper = mock(AuthzQueryMapper.class);
    final AuthzDecisionLogMapper logMapper = mock(AuthzDecisionLogMapper.class);
    final ResourceOwnershipMapper ownershipMapper = mock(ResourceOwnershipMapper.class);
    final ExplicitDenyMapper explicitDenyMapper = mock(ExplicitDenyMapper.class);
    final AuthzSessionMapper sessionMapper = mock(AuthzSessionMapper.class);
    final IsolationMapper isolationMapper = mock(IsolationMapper.class);
    final AuditTrail auditTrail = mock(AuditTrail.class);
    final CollectionMapper collectionMapper = mock(CollectionMapper.class);

    final AuthorizationAppService service;

    SpiAppFixture(SpiContributor contributor) {
        TenantContext.set(TENANT);

        ClockProvider clock = mock(ClockProvider.class);
        lenient().when(clock.now()).thenReturn(NOW);
        IdGenerator idGenerator = mock(IdGenerator.class);
        lenient().when(idGenerator.nextId()).thenReturn("LOG-SPI");

        lenient().when(sessionMapper.selectValidAssignments(anyString(), anyString(), any(), any()))
                .thenReturn(List.of(assignment()));
        lenient().when(sessionMapper.selectDimensions(anyString())).thenReturn(List.of());
        lenient().when(mapper.selectPolicyVersion(TENANT)).thenReturn(7);

        service = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                collectionMapper, contributor);
    }

    /** 主体与资源同单元（闸门放行）。 */
    void stubSameUnit() {
        IsolationUnitRow same = unit(UNIT_A, "ROOT.A");
        lenient().when(isolationMapper.selectCurrentIsolationUnit(TENANT, SUBJECT_ORG)).thenReturn(same);
        lenient().when(isolationMapper.selectCurrentIsolationUnit(TENANT, RESOURCE_ORG)).thenReturn(same);
    }

    /** 跨单元且无穿透（闸门拒绝）。 */
    void stubCrossUnitWithoutPenetration() {
        lenient().when(isolationMapper.selectCurrentIsolationUnit(TENANT, SUBJECT_ORG))
                .thenReturn(unit(UNIT_A, "ROOT.A"));
        lenient().when(isolationMapper.selectCurrentIsolationUnit(TENANT, RESOURCE_ORG))
                .thenReturn(unit(UNIT_B, "ROOT.B"));
        lenient().when(isolationMapper.selectPenetrationGrant(anyString(), anyString(), anyString(),
                anyString(), any())).thenReturn(null);
    }

    /** 单单元租户 + ALL 授权（v1.2 的 ALLOW 基线）。 */
    void stubAllowWithAllGrant() {
        stubSameUnit();
        lenient().when(isolationMapper.selectTenantIsolationUnitCount(TENANT)).thenReturn(1);
        lenient().when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq(ASSIGNMENT),
                eq(ACTION), any(), any())).thenReturn(List.of(allGrant()));
    }

    /** 无授权（DENY 基线）。 */
    void stubNoGrant() {
        stubSameUnit();
        lenient().when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq(ASSIGNMENT),
                eq(ACTION), any(), any())).thenReturn(List.of());
    }

    /** 单条 ALL 授权（可带时间窗 JSON；null = 无时间窗）。 */
    void stubAllowWithAllGrant(String timeWindow) {
        stubSameUnit();
        lenient().when(isolationMapper.selectTenantIsolationUnitCount(TENANT)).thenReturn(1);
        lenient().when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq(ASSIGNMENT),
                eq(ACTION), any(), any())).thenReturn(List.of(allGrant(timeWindow)));
    }

    /** 多条授权（用于验证"未命中的那一条不贡献，不是整单 DENY"）。 */
    void stubGrants(AuthzGrantRow... grants) {
        stubSameUnit();
        lenient().when(isolationMapper.selectTenantIsolationUnitCount(TENANT)).thenReturn(1);
        lenient().when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq(ASSIGNMENT),
                eq(ACTION), any(), any())).thenReturn(List.of(grants));
    }

    CheckDtos.Response check() {
        return service.check(request());
    }

    CheckDtos.Response checkAt(Instant asOf) {
        return service.check(requestAt(asOf));
    }

    /** 取决策日志写入的 {@code spi_used}（第 22 个实参）。 */
    String captureSpiUsed() {
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(logMapper).insert(any(), any(), any(), any(), any(), anyInt(), anyLong(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), captor.capture(),
                nullable(String.class), nullable(String.class),
                // Agent 与委托 / V38：agent_id / on_behalf_of / delegation_id（普通请求为 null）
                nullable(String.class), nullable(String.class), nullable(String.class),
                    nullable(String.class));
        return captor.getValue();
    }

    static IsolationUnitRow unit(String unitId, String path) {
        IsolationUnitRow row = new IsolationUnitRow();
        row.setIsolationUnitId(unitId);
        row.setIsolationPath(path);
        return row;
    }

    static AssignmentSnapshotRow assignment() {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId(ASSIGNMENT);
        row.setPartyId(PARTY);
        row.setLegalEntityId("LE-1");
        row.setOrgUnitId(SUBJECT_ORG);
        row.setVersionNo(1);
        row.setValidFrom(NOW.minusSeconds(86_400L * 365));
        row.setValidTo(NOW.plusSeconds(86_400L * 365));
        row.setTransactionFrom(NOW.minusSeconds(86_400L * 365));
        row.setTransactionTo(NOW.plusSeconds(86_400L * 365));
        return row;
    }

    static AuthzGrantRow allGrant() {
        return allGrant(null);
    }

    static AuthzGrantRow allGrant(String timeWindow) {
        AuthzGrantRow grant = new AuthzGrantRow();
        grant.setRoleCode("R-ALL");
        grant.setScopeType("GLOBAL");
        grant.setScopeRuleType("ALL");
        grant.setRoleAssignmentId("RA-ALL");
        grant.setTimeWindow(timeWindow);
        return grant;
    }

    static CheckDtos.Request requestAt(Instant asOf) {
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(PARTY, null),
                null,
                ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", RESOURCE_ORG)),
                new CheckDtos.Context(asOf, null, null));
    }

    static PenetrationGrantRow penetration() {
        PenetrationGrantRow grant = new PenetrationGrantRow();
        grant.setGrantId("IPG-1");
        grant.setFromIsolationUnitId(UNIT_A);
        grant.setTargetIsolationUnitId(UNIT_B);
        grant.setReason("demo");
        grant.setApprovedBy("APPROVER-1");
        return grant;
    }

    static CheckDtos.Request request() {
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(PARTY, null),
                null,
                ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", RESOURCE_ORG)),
                new CheckDtos.Context(null, null, null));
    }
}
