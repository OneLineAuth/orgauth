package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.infra.AssignmentCarrierRow;
import com.orgauth.authz.infra.PositionLookupMapper;
import com.orgauth.authz.infra.PositionNameRow;
import com.orgauth.authz.infra.RoleAdminMapper;
import com.orgauth.authz.infra.RoleAssignmentRow;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.temporal.TemporalConstants;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.contract.common.PageResult;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 角色分配的"查看 / 回收"代码级测试：三态列表、默认过滤、回收闭合、幂等、跨角色 404。
 */
@ExtendWith(MockitoExtension.class)
class RoleAssignmentAdminTest {

    private static final String TENANT = "T-ROLE-ASG";
    private static final String ACTOR = "P-ROLE-ASG";
    private static final String ROLE_CODE = "DEPT_MANAGER";
    private static final String ROLE_ID = "R-1";
    private static final Instant NOW = Instant.parse("2026-11-17T08:00:00Z");

    @Mock
    private RoleAdminMapper mapper;
    @Mock
    private IdGenerator idGenerator;
    @Mock
    private ClockProvider clock;
    @Mock
    private AuditTrail auditTrail;
    @Mock
    private PositionLookupMapper positionLookup;

    private RoleAdminAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        ActorContext.set(ACTOR);
        service = new RoleAdminAppService(mapper, idGenerator, clock, new ObjectMapper(),
                auditTrail, positionLookup);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        ActorContext.clear();
    }

    @Test
    @DisplayName("列表三态：有效 / 待生效 / 已过期，名称取不到时为 null")
    void listReturnsEffectivePendingExpired() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);
        when(mapper.countRoleAssignments(TENANT, ROLE_ID, null, true, NOW)).thenReturn(3L);
        when(mapper.selectRoleAssignmentPage(TENANT, ROLE_ID, null, true, NOW, 0, 20)).thenReturn(List.of(
                row("RA-1", "A-1", "张三", "OU-1", NOW.minusSeconds(3600),
                        TemporalConstants.INFINITY, TemporalConstants.INFINITY),
                row("RA-2", "A-2", "李四", "OU-2", NOW.plusSeconds(3600),
                        TemporalConstants.INFINITY, TemporalConstants.INFINITY),
                row("RA-3", "A-3", "王五", "OU-3", NOW.minusSeconds(7200),
                        NOW.minusSeconds(1800), NOW.minusSeconds(1800))));

        PageResult<RoleAdminAppService.RoleAssignmentItem> page =
                service.listRoleAssignments(ROLE_CODE, null, true, 1, 20);

        assertThat(page.total()).isEqualTo(3);
        assertThat(page.items()).extracting(RoleAdminAppService.RoleAssignmentItem::status)
                .containsExactly("EFFECTIVE", "PENDING", "EXPIRED");
        assertThat(page.items().get(0).effectiveTo()).isNull();
        assertThat(page.items().get(0).partyName()).isEqualTo("张三");
        assertThat(page.items().get(0).orgUnitName()).isNull();
        assertThat(page.items().get(2).effectiveTo()).isEqualTo(NOW.minusSeconds(1800));
        verify(auditTrail).record(eq("ROLE_ASSIGNMENT_LIST"), eq("ROLE"), eq(ROLE_ID),
                any(), any(), any());
    }

    @Test
    @DisplayName("默认列表按 includeHistory=false 走双轴过滤，回收后的行不再出现")
    void defaultListExcludesClosedRows() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);
        when(mapper.countRoleAssignments(TENANT, ROLE_ID, null, false, NOW)).thenReturn(1L);
        when(mapper.selectRoleAssignmentPage(TENANT, ROLE_ID, null, false, NOW, 0, 20)).thenReturn(List.of(
                row("RA-1", "A-1", "张三", "OU-1", NOW.minusSeconds(3600),
                        TemporalConstants.INFINITY, TemporalConstants.INFINITY)));

        PageResult<RoleAdminAppService.RoleAssignmentItem> page =
                service.listRoleAssignments(ROLE_CODE, null, false, 1, 20);

        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).assignmentId()).isEqualTo("RA-1");
        verify(mapper).countRoleAssignments(TENANT, ROLE_ID, null, false, NOW);
        verify(mapper).selectRoleAssignmentPage(TENANT, ROLE_ID, null, false, NOW, 0, 20);
    }

    @Test
    @DisplayName("carrier_type=ASSIGNMENT：过滤参数下推到 count 与分页，total 是过滤后的值而不是全量")
    void assignmentFilterCountsAfterFiltering() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);
        // 全量（含 POSITION）是 3，过滤 ASSIGNMENT 后是 2；total 必须取过滤后的 2
        when(mapper.countRoleAssignments(TENANT, ROLE_ID, "ASSIGNMENT", false, NOW)).thenReturn(2L);
        when(mapper.selectRoleAssignmentPage(TENANT, ROLE_ID, "ASSIGNMENT", false, NOW, 0, 20))
                .thenReturn(List.of(
                        row("RA-1", "A-1", "张三", "OU-1", NOW.minusSeconds(3600),
                                TemporalConstants.INFINITY, TemporalConstants.INFINITY),
                        row("RA-2", "A-2", "李四", "OU-2", NOW.minusSeconds(7200),
                                TemporalConstants.INFINITY, TemporalConstants.INFINITY)));

        PageResult<RoleAdminAppService.RoleAssignmentItem> page =
                service.listRoleAssignments(ROLE_CODE, "assignment", false, 1, 20);

        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items()).hasSize(2);
        assertThat(page.items()).allSatisfy(item ->
                assertThat(item.carrierType()).isEqualTo("ASSIGNMENT"));
        assertThat(page.items()).extracting(RoleAdminAppService.RoleAssignmentItem::carrierType)
                .doesNotContain("POSITION");
        verify(mapper).countRoleAssignments(TENANT, ROLE_ID, "ASSIGNMENT", false, NOW);
        verify(mapper).selectRoleAssignmentPage(
                TENANT, ROLE_ID, "ASSIGNMENT", false, NOW, 0, 20);
    }

    @Test
    @DisplayName("ASSIGNMENT 行的人员/组织从本域快照回查，快照有姓名时不再返回空人员")
    void assignmentCarrierResolvesPartyAndOrg() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);
        when(mapper.countRoleAssignments(TENANT, ROLE_ID, "ASSIGNMENT", false, NOW)).thenReturn(1L);
        RoleAssignmentRow listRow = row("RA-1", "ASG-1", null, null,
                NOW.minusSeconds(3600), TemporalConstants.INFINITY, TemporalConstants.INFINITY);
        listRow.setPartyId(null);
        when(mapper.selectRoleAssignmentPage(TENANT, ROLE_ID, "ASSIGNMENT", false, NOW, 0, 20))
                .thenReturn(List.of(listRow));

        AssignmentCarrierRow carrier = new AssignmentCarrierRow();
        carrier.setAssignmentId("ASG-1");
        carrier.setPartyId("P-LIULI");
        carrier.setPartyName("刘丽");
        carrier.setOrgUnitId("OU-PLANTB-MAINT");
        when(mapper.selectAssignmentCarriers(TENANT, List.of("ASG-1")))
                .thenReturn(List.of(carrier));

        PageResult<RoleAdminAppService.RoleAssignmentItem> page =
                service.listRoleAssignments(ROLE_CODE, "ASSIGNMENT", false, 1, 20);

        RoleAdminAppService.RoleAssignmentItem item = page.items().get(0);
        assertThat(item.partyId()).isEqualTo("P-LIULI");
        assertThat(item.partyName()).isEqualTo("刘丽");
        assertThat(item.orgUnitId()).isEqualTo("OU-PLANTB-MAINT");
        verify(mapper).selectAssignmentCarriers(TENANT, List.of("ASG-1"));
    }

    @Test
    @DisplayName("carrier_type=POSITION：返回 910000000000000006 且带岗位名/编码/所属组织")
    void positionFilterReturnsPositionCarrierWithName() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);
        when(mapper.countRoleAssignments(TENANT, ROLE_ID, "POSITION", false, NOW)).thenReturn(1L);
        when(mapper.selectRoleAssignmentPage(TENANT, ROLE_ID, "POSITION", false, NOW, 0, 20))
                .thenReturn(List.of(positionRow("RA-P1", "910000000000000006",
                        NOW.minusSeconds(3600), TemporalConstants.INFINITY,
                        TemporalConstants.INFINITY)));
        PositionNameRow position = new PositionNameRow();
        position.setPositionId("910000000000000006");
        position.setPositionCode("POS-GROUP-SAFETY-LEAD");
        position.setPositionName("集团安全监察部-安全主管");
        position.setOrgUnitId("OU-GROUP-SAFETY");
        when(positionLookup.selectCurrentNames(TENANT, List.of("910000000000000006")))
                .thenReturn(List.of(position));

        PageResult<RoleAdminAppService.RoleAssignmentItem> page =
                service.listRoleAssignments(ROLE_CODE, "POSITION", false, 1, 20);

        assertThat(page.total()).isEqualTo(1);
        assertThat(page.items()).hasSize(1);
        RoleAdminAppService.RoleAssignmentItem item = page.items().get(0);
        assertThat(item.carrierType()).isEqualTo("POSITION");
        assertThat(item.carrierId()).isEqualTo("910000000000000006");
        assertThat(item.positionName()).isEqualTo("集团安全监察部-安全主管");
        assertThat(item.positionCode()).isEqualTo("POS-GROUP-SAFETY-LEAD");
        assertThat(item.orgUnitId()).isEqualTo("OU-GROUP-SAFETY");
        verify(positionLookup).selectCurrentNames(TENANT, List.of("910000000000000006"));
    }

    @Test
    @DisplayName("非法 carrier_type → 400，不发起任何查询")
    void invalidCarrierTypeRejected() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);

        BizException ex = assertThrows(BizException.class,
                () -> service.listRoleAssignments(ROLE_CODE, "NOT_A_CARRIER", false, 1, 20));

        assertThat(ex.getHttpStatus()).isEqualTo(400);
        verify(mapper, never()).countRoleAssignments(any(), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("回收：写 valid_to=now、闭合事务行、递增版本并写 ROLE_ASSIGNMENT_REVOKE")
    void revokeClosesRowAndWritesAudit() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);
        when(mapper.selectRoleAssignmentForRevoke(TENANT, ROLE_ID, "RA-1")).thenReturn(
                row("RA-1", "A-1", "张三", "OU-1", NOW.minusSeconds(3600),
                        TemporalConstants.INFINITY, TemporalConstants.INFINITY));
        when(mapper.revokeRoleAssignment(TENANT, ROLE_ID, "RA-1", NOW, NOW, ACTOR)).thenReturn(1);
        when(mapper.bumpPolicyVersion(TENANT, ACTOR, NOW)).thenReturn(1);
        when(mapper.selectPolicyVersion(TENANT)).thenReturn(7L);

        RoleAdminAppService.RoleAssignmentRevokeResult result =
                service.revokeRoleAssignment(ROLE_CODE, "RA-1");

        assertThat(result.assignmentId()).isEqualTo("RA-1");
        assertThat(result.closedAt()).isEqualTo(NOW);
        assertThat(result.policyVersion()).isEqualTo(7L);
        assertThat(result.alreadyClosed()).isFalse();
        verify(mapper).revokeRoleAssignment(TENANT, ROLE_ID, "RA-1", NOW, NOW, ACTOR);
        verify(mapper).bumpPolicyVersion(TENANT, ACTOR, NOW);
        verify(mapper).selectPolicyVersion(TENANT);
        verify(auditTrail).record(eq("ROLE_ASSIGNMENT_REVOKE"), eq("ROLE_ASSIGNMENT"),
                eq("RA-1"), any(), any(), any());
    }

    @Test
    @DisplayName("幂等二次回收：返回 200 + already_closed，不重复递增版本、不重复写审计")
    void revokeIsIdempotentWhenAlreadyClosed() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);
        when(mapper.selectRoleAssignmentForRevoke(TENANT, ROLE_ID, "RA-1")).thenReturn(
                row("RA-1", "A-1", "张三", "OU-1", NOW.minusSeconds(7200),
                        NOW.minusSeconds(3600), NOW.minusSeconds(3600)));
        when(mapper.selectPolicyVersion(TENANT)).thenReturn(7L);

        RoleAdminAppService.RoleAssignmentRevokeResult result =
                service.revokeRoleAssignment(ROLE_CODE, "RA-1");

        assertThat(result.alreadyClosed()).isTrue();
        assertThat(result.closedAt()).isEqualTo(NOW.minusSeconds(3600));
        assertThat(result.policyVersion()).isEqualTo(7L);
        verify(mapper, never()).revokeRoleAssignment(any(), any(), any(), any(), any(), any());
        verify(mapper, never()).bumpPolicyVersion(any(), any(), any());
        verifyNoInteractions(auditTrail);
    }

    @Test
    @DisplayName("跨角色访问按 404 处理（查询带 role_id，查不到即不存在，不泄露）")
    void revokeCrossRoleIsNotFound() {
        when(mapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);

        BizException ex = assertThrows(BizException.class,
                () -> service.revokeRoleAssignment(ROLE_CODE, "RA-OTHER"));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9005");
        assertThat(ex.getHttpStatus()).isEqualTo(404);
        verify(mapper, never()).revokeRoleAssignment(any(), any(), any(), any(), any(), any());
        verifyNoInteractions(auditTrail);
    }

    @Test
    @DisplayName("待生效分配回收：valid_to 推到 valid_from 之后，避免撞 valid_from < valid_to")
    void revokePendingPushesClosedAtPastValidFrom() {
        Instant future = NOW.plusSeconds(3600);
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);
        when(mapper.selectRoleAssignmentForRevoke(TENANT, ROLE_ID, "RA-2")).thenReturn(
                row("RA-2", "A-2", "李四", "OU-2", future, TemporalConstants.INFINITY,
                        TemporalConstants.INFINITY));
        Instant expected = future.plusMillis(1);
        when(mapper.revokeRoleAssignment(TENANT, ROLE_ID, "RA-2", expected, NOW, ACTOR)).thenReturn(1);
        when(mapper.bumpPolicyVersion(TENANT, ACTOR, NOW)).thenReturn(1);
        when(mapper.selectPolicyVersion(TENANT)).thenReturn(8L);

        RoleAdminAppService.RoleAssignmentRevokeResult result =
                service.revokeRoleAssignment(ROLE_CODE, "RA-2");

        assertThat(result.closedAt()).isEqualTo(expected);
        verify(mapper).revokeRoleAssignment(TENANT, ROLE_ID, "RA-2", expected, NOW, ACTOR);
    }

    @Test
    @DisplayName("as_of=2021：走时点 SQL，total=0，不再用今天的 includeHistory 口径")
    void asOfReturnsHistoricalZero() {
        Instant asOf = Instant.parse("2021-01-01T00:00:00Z");
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);
        when(mapper.countRoleAssignmentsAsOf(TENANT, ROLE_ID, null, asOf, null)).thenReturn(0L);
        when(mapper.selectRoleAssignmentPageAsOf(TENANT, ROLE_ID, null, asOf, null, 0, 20))
                .thenReturn(List.of());

        PageResult<RoleAdminAppService.RoleAssignmentItem> page =
                service.listRoleAssignments(ROLE_CODE, null, false, 1, 20, asOf, null);

        assertThat(page.total()).isZero();
        assertThat(page.items()).isEmpty();
        verify(mapper, never()).countRoleAssignments(any(), any(), any(), anyBoolean(), any());
        verify(mapper, never()).selectRoleAssignmentPage(any(), any(), any(), anyBoolean(), any(),
                anyInt(), anyInt());
    }

    @Test
    @DisplayName("历史时点状态按 as_of 判定：2023-2025 的分配在 2024 时点应为生效中")
    void historicalStatusUsesAsOf() {
        Instant asOf = Instant.parse("2024-06-01T00:00:00Z");
        Instant from = Instant.parse("2023-01-01T00:00:00Z");
        Instant to = Instant.parse("2025-06-01T00:00:00Z");
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);
        when(mapper.countRoleAssignmentsAsOf(TENANT, ROLE_ID, null, asOf, null)).thenReturn(1L);
        when(mapper.selectRoleAssignmentPageAsOf(TENANT, ROLE_ID, null, asOf, null, 0, 20))
                .thenReturn(List.of(row("RA-OLD", "ASG-OLD", "张三", "OU-1", from, to,
                        TemporalConstants.INFINITY)));

        PageResult<RoleAdminAppService.RoleAssignmentItem> page =
                service.listRoleAssignments(ROLE_CODE, null, false, 1, 20, asOf, null);

        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).status()).isEqualTo("EFFECTIVE");
    }

    private static RoleAssignmentRow positionRow(String id, String positionId,
                                                 Instant from, Instant to, Instant txTo) {
        RoleAssignmentRow row = new RoleAssignmentRow();
        row.setAssignmentId(id);
        row.setCarrierType("POSITION");
        row.setCarrierId(positionId);
        row.setEffectiveFrom(from);
        row.setEffectiveTo(to);
        row.setTransactionTo(txTo);
        row.setCreatedAt(from);
        return row;
    }

    private static RoleAssignmentRow row(String id, String carrierId, String partyName, String orgUnitId,
                                         Instant from, Instant to, Instant txTo) {
        RoleAssignmentRow row = new RoleAssignmentRow();
        row.setAssignmentId(id);
        row.setCarrierType("ASSIGNMENT");
        row.setCarrierId(carrierId);
        row.setPartyId("P-" + carrierId);
        row.setPartyName(partyName);
        row.setOrgUnitId(orgUnitId);
        row.setEffectiveFrom(from);
        row.setEffectiveTo(to);
        row.setTransactionTo(txTo);
        row.setCreatedAt(from);
        return row;
    }
}
