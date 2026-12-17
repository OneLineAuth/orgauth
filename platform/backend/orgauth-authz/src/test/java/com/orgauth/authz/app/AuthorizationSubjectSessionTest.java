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
import com.orgauth.authz.infra.ScopeDimensionRow;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 契约 v2.0 §2/§3（T5 任职会话解析 + T4 维度解析骨架）。
 *
 * <p>本组用例锁死三件事：
 * <ol>
 *   <li>0/1/≥2 任职的行为分别是 1005 / 自动解析 / 1005；</li>
 *   <li>显式 {@code acting_assignment_id} 的 NOT_FOUND / NOT_OWNED / NOT_ACTIVE 可判定；</li>
 *   <li>判定只读"被解析出来的那一条任职"的授权，绝不按人取并集。</li>
 * </ol>
 * 其中第 3 条用 {@code verify(mapper, never()).selectGrants(...)} 断言——只断言 decision
 * 无法发现"偷偷用了按人并集"的实现（单任职场景两者结果相同）。
 */
@ExtendWith(MockitoExtension.class)
class AuthorizationSubjectSessionTest {

    private static final String TENANT = "T-SESSION";
    private static final String PARTY = "P-SESSION";
    private static final String ACTION = "order:delete";
    private static final Instant NOW = Instant.parse("2026-11-12T03:00:00Z");
    private static final Instant AS_OF = Instant.parse("2026-11-01T00:00:00Z");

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
        IsolationTestSupport.stubSameUnit(isolationMapper, "IU-1");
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

    // ------------------------------------------------------------------
    // 0 / 1 / ≥2 条任职
    // ------------------------------------------------------------------

    @Test
    @DisplayName("恰好 1 条有效任职：自动解析，回填 subject_context，只按该任职取授权")
    void exactlyOneAssignmentIsResolvedAutomatically() {
        when(sessionMapper.selectValidAssignments(eq(TENANT), eq(PARTY), any(), any()))
                .thenReturn(List.of(row("ASG-1", PARTY, "LE-1", "OU-1", true)));
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-1"),
                eq(ACTION), any(), any()))
                .thenReturn(List.of(allGrant()));

        CheckDtos.Response response = service.check(subjectRequest(null, null));

        assertEquals("ALLOW", response.decision());
        assertEquals("ASG-1", response.subjectContext().assignmentId());
        assertEquals("LE-1", response.subjectContext().legalEntityId());
        assertEquals("OU-1", response.subjectContext().orgUnitId());
        verify(mapper, never()).selectGrants(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("0 条有效任职：400 TS-AUTHZ-1005，resolution=NONE，且不做任何判定")
    void zeroAssignmentsIsRejected() {
        when(sessionMapper.selectValidAssignments(eq(TENANT), eq(PARTY), any(), any()))
                .thenReturn(List.of());

        BizException ex = assertThrows(BizException.class,
                () -> service.check(subjectRequest(null, null)));

        assertEquals("TS-AUTHZ-1005", ex.getCode());
        assertEquals(400, ex.getHttpStatus());
        Map<?, ?> data = (Map<?, ?>) ex.getData();
        assertEquals(0, data.get("candidate_count"));
        assertEquals("NONE", data.get("resolution"));
        assertTrue(((List<?>) data.get("candidate_assignment_ids")).isEmpty());
        // 禁止回落：解析失败绝不能继续查授权（否则就会"用主任职试一下"）
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("≥2 条且未指定：400 TS-AUTHZ-1005，resolution=MULTIPLE，不取主任职/不取并集")
    void multipleAssignmentsWithoutActingIsRejected() {
        // 两条候选里即使有一条"看起来像主职"也不得被选中：实现里根本没有 is_primary 分支。
        when(sessionMapper.selectValidAssignments(eq(TENANT), eq(PARTY), any(), any()))
                .thenReturn(List.of(
                        row("ASG-PRIMARY", PARTY, "LE-1", "OU-1", true),
                        row("ASG-PARTTIME", PARTY, "LE-2", "OU-2", true)));

        BizException ex = assertThrows(BizException.class,
                () -> service.check(subjectRequest(null, null)));

        assertEquals("TS-AUTHZ-1005", ex.getCode());
        assertEquals(400, ex.getHttpStatus());
        Map<?, ?> data = (Map<?, ?>) ex.getData();
        assertEquals(2, data.get("candidate_count"));
        assertEquals("MULTIPLE", data.get("resolution"));
        assertEquals(List.of("ASG-PRIMARY", "ASG-PARTTIME"), data.get("candidate_assignment_ids"));
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("同一任职多版本同时命中：仍按 1 条处理（去重，避免误判 MULTIPLE）")
    void duplicateVersionsOfSameAssignmentCountAsOne() {
        when(sessionMapper.selectValidAssignments(eq(TENANT), eq(PARTY), any(), any()))
                .thenReturn(List.of(row("ASG-1", PARTY, "LE-1", "OU-1", true),
                        row("ASG-1", PARTY, "LE-1", "OU-1", true)));
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-1"),
                eq(ACTION), any(), any())).thenReturn(List.of(allGrant()));

        CheckDtos.Response response = service.check(subjectRequest(null, null));

        assertEquals("ALLOW", response.decision());
        assertEquals("ASG-1", response.subjectContext().assignmentId());
    }

    // ------------------------------------------------------------------
    // 显式 acting_assignment_id
    // ------------------------------------------------------------------

    @Test
    @DisplayName("显式指定任职：即使有多个候选也采用指定那条，判定只读它的授权")
    void explicitActingAssignmentWinsOverCandidates() {
        when(sessionMapper.selectAssignmentHistory(TENANT, "ASG-2"))
                .thenReturn(List.of(row("ASG-2", PARTY, "LE-2", "OU-2", true)));
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-2"),
                eq(ACTION), any(), any())).thenReturn(List.of(allGrant()));

        CheckDtos.Response response = service.check(subjectRequest("ASG-2", null));

        assertEquals("ALLOW", response.decision());
        assertEquals("ASG-2", response.subjectContext().assignmentId());
        assertEquals("OU-2", response.subjectContext().orgUnitId());
        // 显式指定时不应再按 party 拉候选（避免把"指定"又做成"选择"）
        verify(sessionMapper, never()).selectValidAssignments(any(), any(), any(), any());
    }

    @Test
    @DisplayName("显式任职不存在：403 TS-AUTHZ-1006，resolution=NOT_FOUND")
    void explicitAssignmentNotFound() {
        when(sessionMapper.selectAssignmentHistory(TENANT, "ASG-X")).thenReturn(List.of());

        BizException ex = assertThrows(BizException.class,
                () -> service.check(subjectRequest("ASG-X", null)));

        assertEquals("TS-AUTHZ-1006", ex.getCode());
        assertEquals(403, ex.getHttpStatus());
        Map<?, ?> data = (Map<?, ?>) ex.getData();
        assertEquals("ASG-X", data.get("acting_assignment_id"));
        assertEquals("NOT_FOUND", data.get("resolution"));
    }

    @Test
    @DisplayName("显式任职不属于本人：403 TS-AUTHZ-1006，resolution=NOT_OWNED")
    void explicitAssignmentNotOwned() {
        when(sessionMapper.selectAssignmentHistory(TENANT, "ASG-OTHER"))
                .thenReturn(List.of(row("ASG-OTHER", "P-SOMEONE-ELSE", "LE-9", "OU-9", true)));

        BizException ex = assertThrows(BizException.class,
                () -> service.check(subjectRequest("ASG-OTHER", null)));

        assertEquals("TS-AUTHZ-1006", ex.getCode());
        assertEquals("NOT_OWNED", ((Map<?, ?>) ex.getData()).get("resolution"));
    }

    @Test
    @DisplayName("显式任职在该时点不在职：403 TS-AUTHZ-1006，resolution=NOT_ACTIVE")
    void explicitAssignmentNotActiveAtAsOf() {
        AssignmentSnapshotRow expired = row("ASG-OLD", PARTY, "LE-1", "OU-1", false);
        expired.setValidTo(AS_OF.minusSeconds(86_400));
        when(sessionMapper.selectAssignmentHistory(TENANT, "ASG-OLD"))
                .thenReturn(List.of(expired));

        BizException ex = assertThrows(BizException.class,
                () -> service.check(subjectRequestAt("ASG-OLD", AS_OF)));

        assertEquals("TS-AUTHZ-1006", ex.getCode());
        assertEquals("NOT_ACTIVE", ((Map<?, ?>) ex.getData()).get("resolution"));
    }

    // ------------------------------------------------------------------
    // 旧字段过渡（契约 §6-M1/M2/M3）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("v1 principal 过渡：仍按唯一任职解析并回填 subject_context")
    void legacyPrincipalIsStillResolvedByAssignment() {
        when(sessionMapper.selectValidAssignments(eq(TENANT), eq(PARTY), any(), any()))
                .thenReturn(List.of(row("ASG-1", PARTY, "LE-1", "OU-1", true)));
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-1"),
                eq(ACTION), any(), any())).thenReturn(List.of(allGrant()));

        CheckDtos.Request request = new CheckDtos.Request(TENANT,
                new CheckDtos.Principal(PARTY), ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-1")),
                new CheckDtos.Context(null, null));

        CheckDtos.Response response = service.check(request);

        assertEquals("ALLOW", response.decision());
        assertEquals("ASG-1", response.subjectContext().assignmentId());
    }

    @Test
    @DisplayName("subject 与 principal 并存：400 TS-AUTHZ-1001，不做隐式择一")
    void subjectAndPrincipalTogetherIsRejected() {
        CheckDtos.Request request = new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(PARTY, null),
                new CheckDtos.Principal(PARTY),
                ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-1")),
                new CheckDtos.Context(null, null));

        BizException ex = assertThrows(BizException.class, () -> service.check(request));

        assertEquals("TS-AUTHZ-1001", ex.getCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals(List.of("subject", "principal"),
                ((Map<?, ?>) ex.getData()).get("conflict_fields"));
    }

    @Test
    @DisplayName("subject.party_id 缺失：400 TS-AUTHZ-1001，data.missing_fields 可执行修复")
    void missingPartyIdIsRejected() {
        CheckDtos.Request request = new CheckDtos.Request(TENANT,
                new CheckDtos.Subject("  ", null),
                null,
                ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-1")),
                new CheckDtos.Context(null, null));

        BizException ex = assertThrows(BizException.class, () -> service.check(request));

        assertEquals("TS-AUTHZ-1001", ex.getCode());
        assertEquals(List.of("subject.party_id"),
                ((Map<?, ?>) ex.getData()).get("missing_fields"));
    }

    @Test
    @DisplayName("body tenant_id 与令牌租户不符：403 TS-AUTH-1002（不是 400 TS-COM-9004）")
    void bodyTenantMismatchIsForbidden() {
        CheckDtos.Request request = new CheckDtos.Request("T-OTHER",
                new CheckDtos.Subject(PARTY, null),
                null,
                ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-1")),
                new CheckDtos.Context(null, null, null));

        BizException ex = assertThrows(BizException.class, () -> service.check(request));

        assertEquals("TS-AUTH-1002", ex.getCode());
        assertEquals(403, ex.getHttpStatus());
        assertEquals("TENANT_MISMATCH", ((Map<?, ?>) ex.getData()).get("reason"));
        assertEquals("tenant_id", ((Map<?, ?>) ex.getData()).get("field"));
        // 租户不符必须在解析任职/查授权之前拒绝
        verify(sessionMapper, never()).selectValidAssignments(any(), any(), any(), any());
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("缺 resource.context_attributes.org_id：400 TS-AUTHZ-1001（不是 200 DENY）")
    void missingResourceOrgIdIsContextIncomplete() {
        when(sessionMapper.selectValidAssignments(eq(TENANT), eq(PARTY), any(), any()))
                .thenReturn(List.of(row("ASG-1", PARTY, "LE-1", "OU-1", true)));
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of());
        CheckDtos.Request request = new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(PARTY, null),
                null,
                ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of()),
                new CheckDtos.Context(null, null, null));

        BizException ex = assertThrows(BizException.class, () -> service.check(request));

        assertEquals("TS-AUTHZ-1001", ex.getCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals(List.of("resource.context_attributes.org_id"),
                ((Map<?, ?>) ex.getData()).get("missing_fields"));
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    // ------------------------------------------------------------------
    // 维度解析（T6：0 / 1 / ≥2 维 + 停用 + 不存在 + 跨维不取宽）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("0 维：隐式 default，响应统一回显小写 default，且不按任何视图收窄")
    void zeroDimensionsUsesImplicitDefault() {
        stubSingleAssignmentAndGrant();
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of());

        CheckDtos.Response response = service.check(subjectRequest(null, null));

        assertEquals("default", response.dimension());
    }

    @Test
    @DisplayName("0 维：显式传 default（保留字）不命中任何启用维度 → 400 TS-AUTHZ-1008")
    void zeroDimensionsRejectsExplicitReservedDefault() {
        stubSingleAssignmentAndGrant();
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of());

        // 请求传了 dimension 就必须命中一个 is_active=true 且 view_id 非空的维度；
        // default 是保留字、不落库，因此显式传它也是 1008（不能靠字符串特判放行）。
        BizException ex = assertThrows(BizException.class,
                () -> service.check(subjectRequest(null, "DEFAULT")));

        assertEquals("TS-AUTHZ-1008", ex.getCode());
        assertEquals("DEFAULT", ((Map<?, ?>) ex.getData()).get("dimension"));
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("0 维且未传 dimension：回显合成 default，不查 default 行、不参与授权")
    void zeroDimensionsSynthesizesDefaultWithoutDefaultRowLookup() {
        stubSingleAssignmentAndGrant();
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of());

        CheckDtos.Response response = service.check(subjectRequest(null, null));

        assertEquals("default", response.dimension());
        // 判定必须先数启用维度（一次 selectDimensions 取启用集合）；除此之外不得再为
        // default 查任何维度行（它由解析层合成，不查库、不参与授权）。
        verify(sessionMapper, org.mockito.Mockito.times(1)).selectDimensions(TENANT);
        // 0 维过渡态没有维度边界：授权事实照常读取，合成 default 不做维度收窄。
        assertEquals("ALLOW", response.decision());
    }

    @Test
    @DisplayName("0 维：显式传其他维度 → 400 TS-AUTHZ-1008，不先按 DEFAULT 算")
    void zeroDimensionsRejectsUnknownExplicitDimension() {
        stubSingleAssignmentAndGrant();
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of());

        BizException ex = assertThrows(BizException.class,
                () -> service.check(subjectRequest(null, "ORG")));

        assertEquals("TS-AUTHZ-1008", ex.getCode());
        assertEquals("ORG", ((Map<?, ?>) ex.getData()).get("dimension"));
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("1 维：未传 dimension → 采用该唯一维度并回显")
    void singleEnabledDimensionIsUsedAsFallback() {
        stubSingleAssignmentAndGrant();
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of(dimension("ORG", "V-ORG", true)));

        CheckDtos.Response response = service.check(subjectRequest(null, null));

        assertEquals("ORG", response.dimension());
    }

    @Test
    @DisplayName("1 维：传了且等于该维度 → 采用并回显")
    void singleEnabledDimensionExplicitMatchIsAccepted() {
        stubSingleAssignmentAndGrant();
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of(dimension("ORG", "V-ORG", true)));

        CheckDtos.Response response = service.check(subjectRequest(null, "ORG"));

        assertEquals("ORG", response.dimension());
    }

    @Test
    @DisplayName("1 维：传了不等于该维度 → 400 TS-AUTHZ-1008，不回落唯一维度")
    void singleEnabledDimensionExplicitMismatchIsRejected() {
        stubSingleAssignmentAndGrant();
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of(dimension("ORG", "V-ORG", true)));

        BizException ex = assertThrows(BizException.class,
                () -> service.check(subjectRequest(null, "LEGAL_ENTITY")));

        assertEquals("TS-AUTHZ-1008", ex.getCode());
        assertEquals("LEGAL_ENTITY", ((Map<?, ?>) ex.getData()).get("dimension"));
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("≥2 维且未传 dimension：400 TS-AUTHZ-1007，data 列出全部启用维度，禁止回落")
    void multipleEnabledDimensionsRequireExplicitChoice() {
        stubSingleAssignmentAndGrant();
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of(
                dimension("LEGAL_ENTITY", "V-LE", true),
                dimension("ORG", "V-ORG", true)));

        BizException ex = assertThrows(BizException.class,
                () -> service.check(subjectRequest(null, null)));

        assertEquals("TS-AUTHZ-1007", ex.getCode());
        assertEquals(List.of("LEGAL_ENTITY", "ORG"),
                ((Map<?, ?>) ex.getData()).get("enabled_dimensions"));
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("≥2 维且传对：采用并回显声明维度，不取其他维度结果")
    void multipleEnabledDimensionsExplicitMatchIsAccepted() {
        stubSingleAssignmentAndGrant();
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of(
                dimension("LEGAL_ENTITY", "V-LE", true),
                dimension("ORG", "V-ORG", true)));

        CheckDtos.Response response = service.check(subjectRequest(null, "LEGAL_ENTITY"));

        assertEquals("LEGAL_ENTITY", response.dimension());
    }

    @Test
    @DisplayName("≥2 维且传错：400 TS-AUTHZ-1008，不回落到任一启用维度")
    void multipleEnabledDimensionsExplicitMismatchIsRejected() {
        stubSingleAssignmentAndGrant();
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of(
                dimension("LEGAL_ENTITY", "V-LE", true),
                dimension("ORG", "V-ORG", true)));

        BizException ex = assertThrows(BizException.class,
                () -> service.check(subjectRequest(null, "BUDGET")));

        assertEquals("TS-AUTHZ-1008", ex.getCode());
        assertEquals("BUDGET", ((Map<?, ?>) ex.getData()).get("dimension"));
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("维度停用：即使编码存在也 400 TS-AUTHZ-1008，且不参与 0/1 维计数")
    void inactiveDimensionIsRejected() {
        stubSingleAssignmentAndGrant();
        // 停用行仍会被查询出来（用于区分"停用"与"不存在"），但不得进入启用集合。
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of(
                dimension("ORG", "V-ORG", true),
                dimension("LEGAL_ENTITY", "V-LE", false)));

        // N=1：未传时只可能回落 ORG，停用的 LEGAL_ENTITY 不能"因为存在"而被选中。
        assertEquals("ORG", service.check(subjectRequest(null, null)).dimension());

        BizException ex = assertThrows(BizException.class,
                () -> service.check(subjectRequest(null, "LEGAL_ENTITY")));

        assertEquals("TS-AUTHZ-1008", ex.getCode());
        assertEquals("LEGAL_ENTITY", ((Map<?, ?>) ex.getData()).get("dimension"));
    }

    @Test
    @DisplayName("维度不存在：400 TS-AUTHZ-1008")
    void unknownDimensionIsRejected() {
        stubSingleAssignmentAndGrant();
        when(sessionMapper.selectDimensions(TENANT))
                .thenReturn(List.of(dimension("ORG", "V-ORG", true)));

        BizException ex = assertThrows(BizException.class,
                () -> service.check(subjectRequest(null, "NOT_CONFIGURED")));

        assertEquals("TS-AUTHZ-1008", ex.getCode());
        assertEquals("NOT_CONFIGURED", ((Map<?, ?>) ex.getData()).get("dimension"));
    }

    @Test
    @DisplayName("维度配置读取为 null：fail-closed 拒绝，不静默落 0 维 default（评审 #7）")
    void nullDimensionListFailsClosedInsteadOfFallingBackToDefault() {
        stubSingleAssignmentAndGrant();
        // mapper 返回 null 是数据/映射异常；旧实现把它与"空集合（0 维过渡态）"同义处理，
        // 等于用一次数据异常换一次"维度边界消失"。
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(null);

        BizException ex = assertThrows(BizException.class,
                () -> service.check(subjectRequest(null, null)));

        assertEquals("TS-COM-9001", ex.getCode());
        assertEquals(400, ex.getHttpStatus());
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("跨维度不取宽：D1 的 ALLOW 不会让以 D2 提问的结果变宽")
    void crossDimensionAllowDoesNotWidenAnotherDimension() {
        // 同一任职、同一权限；两个维度分别绑定不同视图。
        when(sessionMapper.selectValidAssignments(eq(TENANT), eq(PARTY), any(), any()))
                .thenReturn(List.of(row("ASG-1", PARTY, "LE-1", "OU-1", true)));
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of(
                dimension("D1", "VIEW-1", true),
                dimension("D2", "VIEW-2", true)));
        // D1 视图内是无范围限制的 ALL（会 ALLOW）；D2 视图内的 ORG_TREE 指向的组织在 VIEW-2 下不存在。
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-1"),
                eq(ACTION), any(), any())).thenReturn(List.of(
                grant("R-D1", "ALL", null, "VIEW-1"),
                grant("R-D2", "ORG_TREE", "{\"org_unit_id\":\"OU-1\"}", "VIEW-2")));
        when(mapper.selectOrgPath(eq(TENANT), eq("VIEW-2"), eq("OU-1"), any(), any()))
                .thenReturn(null);

        // 以 D1 提问：只读 D1 的授权 → ALLOW。
        assertEquals("ALLOW", service.check(subjectRequest(null, "D1")).decision());

        // 以 D2 提问：D1 的 ALL 行必须被维度边界挡掉，不能"取宽"成 ALLOW。
        CheckDtos.Response d2 = service.check(subjectRequest(null, "D2"));
        assertEquals("D2", d2.dimension());
        assertEquals("DENY", d2.decision());
        assertTrue(d2.reason().startsWith("ORG_TREE_UNRESOLVED"));
        verify(mapper).selectOrgPath(eq(TENANT), eq("VIEW-2"), eq("OU-1"), any(), any());
    }

    @Test
    @DisplayName("策略未绑视图：不得用维度的 view_id 顶替，DENY POLICY_MALFORMED（评审 #2）")
    void missingPolicyViewIsRejectedInsteadOfBorrowingDimensionView() {
        when(sessionMapper.selectValidAssignments(eq(TENANT), eq(PARTY), any(), any()))
                .thenReturn(List.of(row("ASG-1", PARTY, "LE-1", "OU-1", true)));
        when(sessionMapper.selectDimensions(TENANT))
                .thenReturn(List.of(dimension("ORG", "VIEW-ORG", true)));
        // 策略 view_id 为空：旧实现会用维度视图 VIEW-ORG 去解析组织树，把 DENY 变成 ALLOW。
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-1"),
                eq(ACTION), any(), any()))
                .thenReturn(List.of(grant("R-ORG", "ORG_TREE",
                        "{\"org_unit_id\":\"OU-1\"}", null)));

        CheckDtos.Response response = service.check(subjectRequest(null, "ORG"));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("POLICY_MALFORMED"));
        // 关键：绝不拿维度视图去兜底解析组织树
        verify(mapper, never()).selectOrgPath(any(), any(), any(), any(), any());
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private void stubSingleAssignmentAndGrant() {
        org.mockito.Mockito.lenient()
                .when(sessionMapper.selectValidAssignments(eq(TENANT), eq(PARTY), any(), any()))
                .thenReturn(List.of(row("ASG-1", PARTY, "LE-1", "OU-1", true)));
        org.mockito.Mockito.lenient()
                .when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-1"),
                        eq(ACTION), any(), any()))
                .thenReturn(List.of(allGrant()));
    }

    private static CheckDtos.Request subjectRequest(String actingAssignmentId, String dimension) {
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(PARTY, actingAssignmentId),
                null,
                ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-1")),
                new CheckDtos.Context(null, null, dimension));
    }

    private static CheckDtos.Request subjectRequestAt(String actingAssignmentId, Instant asOf) {
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(PARTY, actingAssignmentId),
                null,
                ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-1")),
                new CheckDtos.Context(asOf, null, null));
    }

    private static AssignmentSnapshotRow row(String assignmentId, String partyId, String legalEntityId,
                                             String orgUnitId, boolean effective) {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId(assignmentId);
        row.setPartyId(partyId);
        row.setLegalEntityId(legalEntityId);
        row.setOrgUnitId(orgUnitId);
        row.setVersionNo(1);
        row.setValidFrom(NOW.minusSeconds(86_400 * 365));
        row.setValidTo(effective
                ? NOW.plusSeconds(86_400 * 365)
                : AS_OF.minusSeconds(86_400));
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

    private static AuthzGrantRow grant(String roleCode, String ruleType, String ruleValue,
                                       String viewId) {
        AuthzGrantRow grant = new AuthzGrantRow();
        grant.setRoleCode(roleCode);
        grant.setScopeType("GLOBAL");
        grant.setScopeRuleType(ruleType);
        grant.setScopeRuleValue(ruleValue);
        grant.setViewId(viewId);
        return grant;
    }

    private static ScopeDimensionRow dimension(String code, String viewId, boolean active) {
        ScopeDimensionRow row = new ScopeDimensionRow();
        row.setDimensionCode(code);
        row.setViewId(viewId);
        row.setActive(active);
        return row;
    }
}
