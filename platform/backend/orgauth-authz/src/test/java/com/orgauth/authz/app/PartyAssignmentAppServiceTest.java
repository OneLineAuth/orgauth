package com.orgauth.authz.app;

import com.orgauth.authz.infra.OrgUnitLookupMapper;
import com.orgauth.authz.infra.OrgUnitNameRow;
import com.orgauth.authz.infra.PartyAssignmentMapper;
import com.orgauth.authz.infra.PartyAssignmentRow;
import com.orgauth.authz.infra.PositionLookupMapper;
import com.orgauth.authz.infra.PositionNameRow;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.temporal.TemporalConstants;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 人员任职查询：一人多任职返回多条、ACTIVE/ENDED 判定、asOf 缺省当前、名称字段为 null、读也写审计。
 */
@ExtendWith(MockitoExtension.class)
class PartyAssignmentAppServiceTest {

    private static final String TENANT = "T-PARTY-ASG";
    private static final String PARTY = "P-1";
    private static final Instant NOW = Instant.parse("2026-11-17T08:00:00Z");

    @Mock
    private PartyAssignmentMapper mapper;
    @Mock
    private ClockProvider clock;
    @Mock
    private AuditTrail auditTrail;
    @Mock
    private PositionLookupMapper positionLookup;
    @Mock
    private OrgUnitLookupMapper orgUnitLookup;

    private PartyAssignmentAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        ActorContext.set(ACTOR);
        service = new PartyAssignmentAppService(mapper, clock, auditTrail, positionLookup,
                orgUnitLookup);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        ActorContext.clear();
    }

    private static final String ACTOR = "P-OP";

    @Test
    @DisplayName("一人多任职返回多条，ACTIVE/ENDED 按 asOf 判定，名称字段诚实返回 null")
    void returnsMultipleAssignmentsWithStatus() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectAssignmentsByParty(TENANT, PARTY, NOW)).thenReturn(List.of(
                row("ASG-1", "OU-1", NOW.minusSeconds(7200), TemporalConstants.INFINITY),
                row("ASG-2", "OU-2", NOW.minusSeconds(7200), NOW.minusSeconds(3600))));

        PartyAssignmentAppService.PartyAssignmentsView view = service.listAssignments(PARTY, null);

        assertThat(view.items()).hasSize(2);
        assertThat(view.items().get(0).status()).isEqualTo("ACTIVE");
        assertThat(view.items().get(0).validTo()).isNull();
        assertThat(view.items().get(1).status()).isEqualTo("ENDED");
        assertThat(view.items().get(0).orgUnitName()).isNull();
        assertThat(view.items().get(0).positionName()).isNull();
        verify(auditTrail).record(eq("PARTY_ASSIGNMENT_LIST"), eq("PARTY"), eq(PARTY),
                any(), any(), any());
    }

    @Test
    @DisplayName("显式 asOf 传给查询：历史时点上已结束的任职在那一时点是 ACTIVE")
    void explicitAsOfChangesStatus() {
        Instant asOf = NOW.minusSeconds(5400);
        when(mapper.selectAssignmentsByParty(TENANT, PARTY, asOf)).thenReturn(List.of(
                row("ASG-2", "OU-2", NOW.minusSeconds(7200), NOW.minusSeconds(3600))));

        PartyAssignmentAppService.PartyAssignmentsView view = service.listAssignments(PARTY, asOf);

        assertThat(view.items()).hasSize(1);
        assertThat(view.items().get(0).status()).isEqualTo("ACTIVE");
        verify(mapper).selectAssignmentsByParty(TENANT, PARTY, asOf);
    }

    @Test
    @DisplayName("ADR-013 R10：有 position_id 时返回真实岗位名，空岗位仍为 null")
    void returnsRealPositionNameFromManagementSideRead() {
        when(clock.now()).thenReturn(NOW);
        PartyAssignmentRow withPosition = row("ASG-1", "OU-1", NOW.minusSeconds(7200),
                TemporalConstants.INFINITY);
        withPosition.setPositionId("190000000000000001");
        when(mapper.selectAssignmentsByParty(TENANT, PARTY, NOW))
                .thenReturn(List.of(withPosition, row("ASG-2", "OU-2", NOW.minusSeconds(7200),
                        TemporalConstants.INFINITY)));
        PositionNameRow name = new PositionNameRow();
        name.setPositionId("190000000000000001");
        name.setPositionName("燃料部主任");
        when(positionLookup.selectCurrentNames(TENANT, List.of("190000000000000001")))
                .thenReturn(List.of(name));

        PartyAssignmentAppService.PartyAssignmentsView view = service.listAssignments(PARTY, null);

        assertThat(view.items().get(0).positionName()).isEqualTo("燃料部主任");
        assertThat(view.items().get(1).positionName()).isNull();
        verify(positionLookup).selectCurrentNames(TENANT, List.of("190000000000000001"));
    }

    @Test
    @DisplayName("ADR-013 R12：任职历史返回组织名称，不再让前端靠当前视图树反查")
    void returnsOrgUnitNameFromManagementSideRead() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectAssignmentsByParty(TENANT, PARTY, NOW)).thenReturn(List.of(
                row("ASG-1", "OU-PLANTB-MAINT", NOW.minusSeconds(7200), TemporalConstants.INFINITY)));
        OrgUnitNameRow org = new OrgUnitNameRow();
        org.setOrgUnitId("OU-PLANTB-MAINT");
        org.setOrgCode("OC-PLANTB-MAINT");
        org.setOrgName("电厂B检修部");
        when(orgUnitLookup.selectCurrentNames(TENANT, List.of("OU-PLANTB-MAINT")))
                .thenReturn(List.of(org));

        PartyAssignmentAppService.PartyAssignmentsView view = service.listAssignments(PARTY, null);

        assertThat(view.items().get(0).orgUnitName()).isEqualTo("电厂B检修部");
        verify(orgUnitLookup).selectCurrentNames(TENANT, List.of("OU-PLANTB-MAINT"));
    }

    @Test
    @DisplayName("无任职时返回空 items，仍然写审计")
    void emptyStillAudits() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectAssignmentsByParty(TENANT, PARTY, NOW)).thenReturn(List.of());

        PartyAssignmentAppService.PartyAssignmentsView view = service.listAssignments(PARTY, null);

        assertThat(view.items()).isEmpty();
        verify(auditTrail).record(eq("PARTY_ASSIGNMENT_LIST"), eq("PARTY"), eq(PARTY),
                any(), any(), any());
    }

    private static PartyAssignmentRow row(String id, String orgUnitId, Instant from, Instant to) {
        PartyAssignmentRow row = new PartyAssignmentRow();
        row.setAssignmentId(id);
        row.setOrgUnitId(orgUnitId);
        row.setValidFrom(from);
        row.setValidTo(to);
        return row;
    }
}
