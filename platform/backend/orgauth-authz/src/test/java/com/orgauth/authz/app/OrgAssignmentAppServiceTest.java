package com.orgauth.authz.app;

import com.orgauth.authz.infra.OrgAssignmentCountRow;
import com.orgauth.authz.infra.OrgAssignmentMapper;
import com.orgauth.authz.infra.OrgAssignmentRow;
import com.orgauth.authz.infra.PositionLookupMapper;
import com.orgauth.authz.infra.PositionNameRow;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 组织下当前任职：有任职 / 无任职 / as_of 时点语义 / 名称字段诚实 / 读也写审计。
 */
@ExtendWith(MockitoExtension.class)
class OrgAssignmentAppServiceTest {

    private static final String TENANT = "T-ORG-ASG";
    private static final String ORG = "OU-1";
    private static final String ACTOR = "P-OP";
    private static final Instant NOW = Instant.parse("2026-11-18T08:00:00Z");

    @Mock
    private OrgAssignmentMapper mapper;
    @Mock
    private ClockProvider clock;
    @Mock
    private AuditTrail auditTrail;
    @Mock
    private PositionLookupMapper positionLookup;

    private OrgAssignmentAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        ActorContext.set(ACTOR);
        service = new OrgAssignmentAppService(mapper, clock, auditTrail, positionLookup);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        ActorContext.clear();
    }

    @Test
    @DisplayName("有任职：返回人员/主任职/生效区间，空岗位的 positionName 为 null，infinity 收成 null")
    void returnsActiveAssignments() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectActiveByOrgUnit(TENANT, ORG, NOW)).thenReturn(List.of(
                row("ASG-1", "P-1", "张伟", null, true, NOW.minusSeconds(86400), TemporalConstants.INFINITY),
                row("ASG-2", "P-2", "李娜", null, false, NOW.minusSeconds(7200), NOW.plusSeconds(7200))));

        OrgAssignmentAppService.OrgAssignmentsView view = service.listByOrgUnit(ORG, null);

        assertThat(view.items()).hasSize(2);
        assertThat(view.items().get(0).partyName()).isEqualTo("张伟");
        assertThat(view.items().get(0).isPrimary()).isTrue();
        assertThat(view.items().get(0).positionId()).isNull();
        assertThat(view.items().get(0).positionName()).isNull();
        assertThat(view.items().get(0).validTo()).isNull();
        assertThat(view.items().get(1).validTo()).isNotNull();
        verify(auditTrail).record(eq("ORG_ASSIGNMENT_LIST"), eq("ORG_UNIT"), eq(ORG),
                any(), any(), any());
    }

    @Test
    @DisplayName("有岗位：position_id + position_name 一并返回，名称经 R10 只读批量补齐")
    void fillsPositionNameFromLookup() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectActiveByOrgUnit(TENANT, ORG, NOW)).thenReturn(List.of(
                row("ASG-1", "P-1", "周强", "910000000000000006", true,
                        NOW.minusSeconds(86400), TemporalConstants.INFINITY)));
        when(positionLookup.selectCurrentNames(TENANT, List.of("910000000000000006")))
                .thenReturn(List.of(position("910000000000000006", "电厂A燃料部-采购专员")));

        OrgAssignmentAppService.OrgAssignmentsView view = service.listByOrgUnit(ORG, null);

        assertThat(view.items()).hasSize(1);
        assertThat(view.items().get(0).positionId()).isEqualTo("910000000000000006");
        assertThat(view.items().get(0).positionName()).isEqualTo("电厂A燃料部-采购专员");
        // 管理侧读：必须显式带 tenant_id，且空集合不查
        verify(positionLookup).selectCurrentNames(TENANT, List.of("910000000000000006"));
    }

    @Test
    @DisplayName("无岗位：不发起岗位查询，position_id/position_name 均为 null")
    void noPositionSkipsLookup() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectActiveByOrgUnit(TENANT, ORG, NOW)).thenReturn(List.of(
                row("ASG-1", "P-1", "张伟", null, true,
                        NOW.minusSeconds(86400), TemporalConstants.INFINITY)));

        OrgAssignmentAppService.OrgAssignmentsView view = service.listByOrgUnit(ORG, null);

        assertThat(view.items().get(0).positionId()).isNull();
        assertThat(view.items().get(0).positionName()).isNull();
        verify(positionLookup, org.mockito.Mockito.never())
                .selectCurrentNames(any(), any());
    }

    @Test
    @DisplayName("无任职：返回空列表（不是 null/404），仍然写审计")
    void emptyReturnsEmptyList() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectActiveByOrgUnit(TENANT, ORG, NOW)).thenReturn(List.of());

        OrgAssignmentAppService.OrgAssignmentsView view = service.listByOrgUnit(ORG, null);

        assertThat(view.items()).isEmpty();
        verify(auditTrail).record(eq("ORG_ASSIGNMENT_LIST"), eq("ORG_UNIT"), eq(ORG),
                any(), any(), any());
    }

    @Test
    @DisplayName("显式 as_of 原样传给查询：历史时点不偷偷改成 now()")
    void explicitAsOfIsUsed() {
        Instant asOf = Instant.parse("2025-06-01T00:00:00Z");
        when(mapper.selectActiveByOrgUnit(TENANT, ORG, asOf)).thenReturn(List.of(
                row("ASG-OLD", "P-9", "刘丽", null, true, asOf.minusSeconds(3600), asOf.plusSeconds(3600))));

        OrgAssignmentAppService.OrgAssignmentsView view = service.listByOrgUnit(ORG, asOf);

        assertThat(view.items()).hasSize(1);
        assertThat(view.items().get(0).assignmentId()).isEqualTo("ASG-OLD");
        verify(mapper).selectActiveByOrgUnit(TENANT, ORG, asOf);
    }

    private static OrgAssignmentRow row(String id, String partyId, String partyName,
                                        String positionId, boolean primary, Instant from, Instant to) {
        OrgAssignmentRow row = new OrgAssignmentRow();
        row.setAssignmentId(id);
        row.setPartyId(partyId);
        row.setPartyName(partyName);
        row.setOrgUnitId(ORG);
        row.setPositionId(positionId);
        row.setPrimary(primary);
        row.setValidFrom(from);
        row.setValidTo(to);
        return row;
    }

    private static PositionNameRow position(String id, String name) {
        PositionNameRow row = new PositionNameRow();
        row.setPositionId(id);
        row.setPositionName(name);
        return row;
    }

    // ------------------------------------------------------------------
    // 批量在职人数（列表页「在职人数」列）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("多节点计数：每个组织返回自己的有效任职数，顺序与入参一致")
    void countsMultipleOrgUnits() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.countActiveByOrgUnits(TENANT, List.of("OU-1", "OU-2", "OU-3"), NOW))
                .thenReturn(List.of(countRow("OU-1", 3L), countRow("OU-2", 1L)));

        OrgAssignmentAppService.OrgAssignmentCountsView view =
                service.countByOrgUnits(List.of("OU-1", "OU-2", "OU-3"), null);

        assertThat(view.counts()).containsExactly(
                Map.entry("OU-1", 3L), Map.entry("OU-2", 1L), Map.entry("OU-3", 0L));
        verify(auditTrail).record(eq("ORG_ASSIGNMENT_COUNT"), eq("ORG_UNIT"), any(), any(), any(), any());
    }

    @Test
    @DisplayName("无任职的组织返回 0（不是缺 key/ null）：前端列必须显示 0 而不是空白")
    void nodesWithoutAssignmentsCountZero() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.countActiveByOrgUnits(TENANT, List.of("OU-EMPTY"), NOW)).thenReturn(List.of());

        OrgAssignmentAppService.OrgAssignmentCountsView view =
                service.countByOrgUnits(List.of("OU-EMPTY"), null);

        assertThat(view.counts()).containsExactly(Map.entry("OU-EMPTY", 0L));
    }

    @Test
    @DisplayName("重复 id 只查一次，避免同一组织被计两遍")
    void duplicateIdsAreDeduplicated() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.countActiveByOrgUnits(TENANT, List.of("OU-1"), NOW))
                .thenReturn(List.of(countRow("OU-1", 2L)));

        OrgAssignmentAppService.OrgAssignmentCountsView view =
                service.countByOrgUnits(List.of("OU-1", "OU-1"), null);

        assertThat(view.counts()).containsExactly(Map.entry("OU-1", 2L));
    }

    @Test
    @DisplayName("空参数 → 400（BizException），不返回空 Map")
    void emptyIdsRejected() {
        assertThatThrownBy(() -> service.countByOrgUnits(List.of(), null))
                .isInstanceOfSatisfying(BizException.class, ex -> {
                    // BizException 的 message 是错误码文案，具体说明在 detail 里
                    assertThat(ex.getCode()).isEqualTo("TS-COM-9001");
                    assertThat(ex.getHttpStatus()).isEqualTo(400);
                    assertThat(ex.getDetail()).contains("org_unit_ids");
                });
    }

    private static OrgAssignmentCountRow countRow(String orgUnitId, long headcount) {
        OrgAssignmentCountRow row = new OrgAssignmentCountRow();
        row.setOrgUnitId(orgUnitId);
        row.setHeadcount(headcount);
        return row;
    }
}
