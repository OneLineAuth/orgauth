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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 维度边界回归（评审 v1.1 #1，严重 fail-open）：维度没视图时不得"读全部授权"。
 *
 * <p>锁死两件事（评审要求的必测项）：
 * <ol>
 *   <li>两个维度结果不同时，只返回<b>声明维度</b>的结果，绝不跨维取并/取宽；</li>
 *   <li>维度未绑定视图时 <b>DENY</b>（{@code DIMENSION_NOT_APPLICABLE:}），
 *       且连授权表都不查——证明"没有边界"不会被解释成"全部授权"。</li>
 * </ol>
 *
 * <p>为什么用 {@code verify(mapper, never()).selectGrantsByAssignment(...)} 断言：
 * 只断言 decision=DENY 无法区分"读了全部授权后恰好拒绝"和"根本没读授权"；
 * 前者在数据稍有不同时就会变成 ALLOW，正是这次要堵的洞。
 */
@ExtendWith(MockitoExtension.class)
class AuthorizationDimensionBoundaryTest {

    private static final String TENANT = "T-DIMBOUND";
    private static final String PARTY = "P-DIMBOUND";
    private static final String ACTION = "order:delete";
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
        CallerContext.clear();
    }

    @Test
    @DisplayName("两维度不同结果：声明哪维就只返回哪维（D1 ALLOW / D2 DENY，且行过滤不互相渗透）")
    void onlyDeclaredDimensionResultIsReturned() {
        stubSingleAssignment();
        // 同一任职、同一权限；两个维度绑定不同视图。
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of(
                dimension("D1", "VIEW-1", true),
                dimension("D2", "VIEW-2", true)));
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-1"),
                eq(ACTION), any(), any())).thenReturn(List.of(
                // D1：ALLOW，行过滤是"全部"
                grant("R-D1", "ALL", null, "VIEW-1"),
                // D2：DENY，策略指向的组织在 VIEW-2 下不存在
                grant("R-D2", "ORG_TREE", "{\"org_unit_id\":\"OU-2\"}", "VIEW-2")));
        when(mapper.selectOrgPath(eq(TENANT), eq("VIEW-2"), eq("OU-2"), any(), any()))
                .thenReturn(null);

        CheckDtos.Response d1 = service.check(request("D1"));
        assertEquals("ALLOW", d1.decision());
        assertEquals("D1", d1.dimension());
        assertEquals(1, d1.rowFilters().size(), "只应有 D1 的 ALL，不能混入 D2 的 UNDER");
        assertEquals("ALL", d1.rowFilters().get(0).op());

        CheckDtos.Response d2 = service.check(request("D2"));
        assertEquals("DENY", d2.decision());
        assertEquals("D2", d2.dimension());
        assertTrue(d2.reason().startsWith("ORG_TREE_UNRESOLVED"),
                "D2 必须按 D2 自己的策略重新判定，不能借用 D1 的 ALLOW");
        assertTrue(d2.rowFilters().isEmpty(), "DENY 的 row_filters 必须是空数组（契约 §4-S7）");
    }

    @Test
    @DisplayName("两维度不同结果（反向）：D1 DENY / D2 ALLOW，声明 D2 仍只返回 D2")
    void onlyDeclaredDimensionResultIsReturnedReversed() {
        stubSingleAssignment();
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of(
                dimension("D1", "VIEW-1", true),
                dimension("D2", "VIEW-2", true)));
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-1"),
                eq(ACTION), any(), any())).thenReturn(List.of(
                grant("R-D1", "ORG_TREE", "{\"org_unit_id\":\"OU-1\"}", "VIEW-1"),
                grant("R-D2", "ALL", null, "VIEW-2")));
        when(mapper.selectOrgPath(eq(TENANT), eq("VIEW-1"), eq("OU-1"), any(), any()))
                .thenReturn(null);

        assertEquals("DENY", service.check(request("D1")).decision());

        // 清掉 D1 造成的调用记录，再看"以 D2 提问"有没有碰 D1 的视图
        org.mockito.Mockito.clearInvocations(mapper);

        CheckDtos.Response d2 = service.check(request("D2"));
        assertEquals("ALLOW", d2.decision());
        assertEquals("D2", d2.dimension());
        assertEquals("ALL", d2.rowFilters().get(0).op());
        // D1 的组织树解析不得在本维度判定里发生
        verify(mapper, never()).selectOrgPath(eq(TENANT), eq("VIEW-1"), eq("OU-1"),
                any(), any());
    }

    @Test
    @DisplayName("维度未绑视图：DENY DIMENSION_NOT_APPLICABLE，且不查任何授权（不得读全部 grants）")
    void dimensionWithoutViewIsDeniedWithoutReadingAnyGrant() {
        stubSingleAssignment();
        // 存量/手工写入的"无视图维度"：判定侧没有可见集合可算。
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of(
                dimension("ORG", null, true)));

        CheckDtos.Response response = service.check(request(null));

        assertEquals("DENY", response.decision());
        assertEquals("ORG", response.dimension());
        assertTrue(response.reason().startsWith("DIMENSION_NOT_APPLICABLE"),
                "无边界必须 fail-closed，原因前缀须可判定：" + response.reason());
        assertTrue(response.rowFilters().isEmpty());
        // 核心断言：连授权都不读，"全视图生效"这条 fail-open 路径彻底不存在
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("显式传无视图维度：400 TS-AUTHZ-1008（显式必须命中已绑视图维度），不查任何授权")
    void explicitDimensionWithoutViewIsRejectedWithoutReadingAnyGrant() {
        stubSingleAssignment();
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of(
                dimension("ORG", "   ", true)));

        BizException ex = org.junit.jupiter.api.Assertions.assertThrows(BizException.class,
                () -> service.check(request("ORG")));

        // 请求传了 dimension：必须命中 is_active=true 且 view_id 非空的维度，否则 1008。
        assertEquals("TS-AUTHZ-1008", ex.getCode());
        assertEquals("ORG", ((Map<?, ?>) ex.getData()).get("dimension"));
        verify(mapper, never()).selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("0 维过渡态默认维度：无视图仍参与判定（唯一例外，见契约 §10-T10）")
    void zeroDimensionTransitionalDefaultStillEvaluates() {
        stubSingleAssignment();
        when(sessionMapper.selectDimensions(TENANT)).thenReturn(List.of());
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-1"),
                eq(ACTION), any(), any())).thenReturn(List.of(allGrant()));

        CheckDtos.Response response = service.check(request(null));

        assertEquals("ALLOW", response.decision());
        assertEquals("default", response.dimension());
    }

    @Test
    @DisplayName("ALLOW 响应必须带 scope_policy_hash 与两轴实际时点（契约 §5）")
    void allowResponseCarriesPolicyHashAndTemporalAxes() {
        stubSingleAssignment();
        when(sessionMapper.selectDimensions(TENANT))
                .thenReturn(List.of(dimension("ORG", "VIEW-ORG", true)));
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-1"),
                eq(ACTION), any(), any())).thenReturn(List.of(
                grant("R-ORG", "ORG_TREE", "{\"org_unit_id\":\"OU-1\"}", "VIEW-ORG")));
        when(mapper.selectOrgPath(eq(TENANT), eq("VIEW-ORG"), eq("OU-1"), any(), any()))
                .thenReturn("OU-1");

        CheckDtos.Response response = service.check(request("ORG"));

        assertEquals("ALLOW", response.decision());
        assertNotNull(response.scopePolicyHash(), "ALLOW 必填 scope_policy_hash");
        assertTrue(response.scopePolicyHash().startsWith("sha256:"));
        assertEquals(NOW, response.asOf(), "未传 as_of 时必须回填填充后的 now");
        assertEquals(NOW, response.asKnownAt());
        // 同一组策略两次判定指纹必须一致（顺序无关、内容敏感）
        assertEquals(response.scopePolicyHash(), service.check(request("ORG")).scopePolicyHash());
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private void stubSingleAssignment() {
        org.mockito.Mockito.lenient()
                .when(sessionMapper.selectValidAssignments(eq(TENANT), eq(PARTY), any(), any()))
                .thenReturn(List.of(assignmentRow()));
    }

    private static AssignmentSnapshotRow assignmentRow() {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId("ASG-1");
        row.setPartyId(PARTY);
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

    private static AuthzGrantRow grant(String roleCode, String ruleType, String ruleValue,
                                       String viewId) {
        AuthzGrantRow grant = new AuthzGrantRow();
        grant.setRoleCode(roleCode);
        grant.setPolicyId("POL-" + roleCode);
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

    private static CheckDtos.Request request(String dimension) {
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(PARTY, null),
                null,
                ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-1")),
                new CheckDtos.Context(null, null, dimension));
    }
}
