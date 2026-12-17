package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orgauth.authz.infra.AgentDelegationMapper;
import com.orgauth.authz.infra.AgentDelegationRow;
import com.orgauth.authz.infra.AssignmentSnapshotRow;
import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.AuthzGrantRow;
import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.authz.infra.AuthzSessionMapper;
import com.orgauth.authz.infra.CollectionMapper;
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
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * Agent 与委托：Agent 主体 + 委托链的 7 条验收用例。
 *
 * <p><b>红线用例是 #3</b>：Agent 自带管理员角色（ALL）、代表只有华东权限的张伟查华南，
 * 必须 DENY。这条用例存在的意义不是"再多一个测试"，而是把"取交集、绝不取并集"
 * 这条产品红线变成构建失败——它一旦变绿，整个 Agent 权限模型就失去意义。</p>
 *
 * <p>夹具刻意造出"Agent 权限 ⊃ 委托人权限"的形状（Agent=ALL，委托人=华东子树），
 * 这样并集与交集在结果上必然不同，用例才有判别力。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AgentDelegationTest {

    private static final String TENANT = "T-AI1";
    private static final String AGENT_ID = "P-AGENT-1";
    private static final String AGENT_ASG = "ASG-AGENT";
    private static final String ZHANG_ID = "P-ZHANG";
    private static final String ZHANG_ASG = "ASG-ZHANG";
    /** P0：调用方（服务账号）与判定主体（Agent）不是同一个人。 */
    private static final String SVC_ID = "P-SVC";
    private static final String ACTION = "order:read";
    private static final String VIEW = "VIEW-ADMIN";
    private static final String DELEGATION = "DLG-1";
    /** 华东 / 华南 两个部门在视图中的 ltree 路径。 */
    private static final String HD = "ROOT.HD";
    private static final String HN = "ROOT.HN";
    private static final Instant NOW = Instant.parse("2026-12-04T06:00:00Z");
    private static final ObjectMapper WIRE = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false);

    @Mock private AuthzQueryMapper mapper;
    @Mock private ClockProvider clock;
    @Mock private AuthzDecisionLogMapper logMapper;
    @Mock private IdGenerator idGenerator;
    @Mock private ResourceOwnershipMapper ownershipMapper;
    @Mock private ExplicitDenyMapper explicitDenyMapper;
    @Mock private AuthzSessionMapper sessionMapper;
    @Mock private IsolationMapper isolationMapper;
    @Mock private AuditTrail auditTrail;
    @Mock private CollectionMapper collectionMapper;
    @Mock private AgentDelegationMapper agentDelegationMapper;
    @Mock private com.orgauth.authz.infra.FieldAccessRuleMapper fieldAccessRuleMapper;

    /** P1 用：两侧对同一字段声明的访问级别（按测试改写）。 */
    private String agentFieldAccess;
    private String delegatorFieldAccess;

    private AuthorizationAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        lenient().when(clock.now()).thenReturn(NOW);
        lenient().when(mapper.selectPolicyVersion(TENANT)).thenReturn(21);

        // Agent 自己的任职（在集团单元里）
        lenient().when(sessionMapper.selectValidAssignments(eq(TENANT), eq(AGENT_ID), any(), any()))
                .thenReturn(List.of(assignment(AGENT_ASG, AGENT_ID, "OU-AGENT")));
        // 委托人张伟的任职（华东）
        lenient().when(sessionMapper.selectValidAssignments(eq(TENANT), eq(ZHANG_ID), any(), any()))
                .thenReturn(List.of(assignment(ZHANG_ASG, ZHANG_ID, "OU-HD")));
        lenient().when(sessionMapper.selectAssignmentHistory(eq(TENANT), eq(ZHANG_ASG)))
                .thenReturn(List.of(assignment(ZHANG_ASG, ZHANG_ID, "OU-HD")));

        lenient().when(agentDelegationMapper.selectCandidates(eq(TENANT), eq(AGENT_ID), eq(ZHANG_ID), any()))
                .thenReturn(List.of(delegation("2026-01-01T00:00:00Z", "infinity")));

        IsolationTestSupport.stubSameUnit(isolationMapper, "IU-1");

        // Agent 的授权：整表（管理员）
        lenient().when(mapper.selectGrantsByAssignment(eq(TENANT), eq(AGENT_ID), eq(AGENT_ASG), eq(ACTION), any(), any()))
                .thenReturn(List.of(grant("R-ADMIN", "GLOBAL", "ALL", null, null)));
        // 委托人的授权：华东子树
        lenient().when(mapper.selectGrantsByAssignment(eq(TENANT), eq(ZHANG_ID), eq(ZHANG_ASG), eq(ACTION), any(), any()))
                .thenReturn(List.of(grant("R-HD", "ORG", "ORG_TREE",
                        "{\"org_unit_id\":\"OU-HD\"}", VIEW)));

        // 组织路径：华东 / 华南 是兄弟节点
        lenient().when(mapper.selectOrgPath(TENANT, VIEW, "OU-HD", NOW, NOW)).thenReturn(HD);
        lenient().when(mapper.selectOrgPath(TENANT, VIEW, "OU-HN", NOW, NOW)).thenReturn(HN);

        service = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                collectionMapper, fieldAccessRuleMapper, agentDelegationMapper);

        // P1：字段规则按"命中的角色"返回，两侧各给一条对同一字段的声明。
        // 用 thenAnswer 而不是固定列表，才能分别构造"Agent 严 / 委托人松"和反过来。
        lenient().when(fieldAccessRuleMapper.selectApplicableRules(
                        any(), any(), org.mockito.ArgumentMatchers.anyList(),
                        org.mockito.ArgumentMatchers.anyList(), any(), any()))
                .thenAnswer(invocation -> {
                    List<String> roleIds = invocation.getArgument(2);
                    List<com.orgauth.authz.infra.FieldAccessRuleRow> rows = new java.util.ArrayList<>();
                    if (agentFieldAccess != null && roleIds.contains("RID-R-ADMIN")) {
                        rows.add(fieldRule("id_card", agentFieldAccess));
                    }
                    if (delegatorFieldAccess != null && roleIds.contains("RID-R-HD")) {
                        rows.add(fieldRule("id_card", delegatorFieldAccess));
                    }
                    return rows;
                });
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ======================== 用例 1：代表张伟查华东 → ALLOW ========================

    @Test
    @DisplayName("#1 Agent 代表张伟、张伟有华东权限、查华东 → ALLOW，范围=华东")
    void case01AllowWithinDelegatorScope() {
        CheckDtos.Response response = service.check(request(ACTION, "OU-HD", null));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertEquals(1, response.rowFilters().size());
        assertEquals("UNDER", response.rowFilters().get(0).op());
        assertEquals(HD, response.rowFilters().get(0).value(),
                "交集结果应是委托人那一侧的华东子树（ALL ∩ UNDER = UNDER）");
        // 两源都要能看出来（不合并成不透明数组）
        assertNotNull(response.grantSources());
        assertTrue(response.grantSources().contains("AGENT:ASSIGNMENT"), response.grantSources().toString());
        assertTrue(response.grantSources().contains("DELEGATOR:ASSIGNMENT"), response.grantSources().toString());
        assertTrue(response.reason().contains("AgentRole:R-ADMIN"), response.reason());
        assertTrue(response.reason().contains("DelegatorRole:R-HD"), response.reason());
        // 非降级：Agent 有隔离单元
        assertNull(response.subjectContext().degraded());
    }

    // =================== 用例 2：代表张伟查华南 → DENY（委托人没权限） ===================

    @Test
    @DisplayName("#2 Agent 代表张伟、查华南 → DENY（委托人范围不覆盖本次资源）")
    void case02DenyOutsideDelegatorScope() {
        CheckDtos.Response response = service.check(request(ACTION, "OU-HN", null));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("DELEGATOR_SCOPE_EXCLUDES_RESOURCE:"), response.reason());
        assertTrue(response.rowFilters().isEmpty(), "DENY 不得下发任何行过滤条件");
    }

    // ================= 用例 3（红线）：Agent 自带管理员，代表张伟查华南 → DENY =================

    @Test
    @DisplayName("#3 红线：Agent 自带管理员角色（ALL），代表张伟查华南 → 仍 DENY（取交集，不放大）")
    void case03RedLineAgentAdminDoesNotExpandDelegator() {
        // Agent 侧是 ALL（管理员），若实现成并集，这里必然 ALLOW —— 本用例就是判别器。
        CheckDtos.Response response = service.check(request(ACTION, "OU-HN", null));

        assertEquals("DENY", response.decision(),
                "红线被突破：Agent 的管理员权限把委托人的边界放大了");
        assertTrue(response.reason().startsWith("DELEGATOR_SCOPE_EXCLUDES_RESOURCE:"), response.reason());
        assertTrue(response.rowFilters().isEmpty());
        // 断言"是委托人这一侧挡下的"，而不是靠某个含糊的 NO_GRANT
        assertTrue(response.reason().contains(ZHANG_ID), response.reason());
    }

    // ========================== 用例 4：委托过期 → DENY ==========================

    @Test
    @DisplayName("#4 委托已过期 → DENY + reason 以 DELEGATION_EXPIRED 开头")
    void case04ExpiredDelegationDenies() {
        when(agentDelegationMapper.selectCandidates(eq(TENANT), eq(AGENT_ID), eq(ZHANG_ID), any()))
                .thenReturn(List.of(delegation("2026-01-01T00:00:00Z", "2026-06-01T00:00:00Z")));

        CheckDtos.Response response = service.check(request(ACTION, "OU-HD", null));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("DELEGATION_EXPIRED:"), response.reason());
        assertTrue(response.rowFilters().isEmpty());
    }

    // ==================== 用例 5：只传 agent_id，不传 on_behalf_of → 400 ====================

    @Test
    @DisplayName("#5 传了 agent_id 没传 on_behalf_of → 400 + data.reason=MISSING_ON_BEHALF_OF")
    void case05MissingOnBehalfOfIs400() {
        CheckDtos.Request request = new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(AGENT_ID, null, AGENT_ID, null),
                null, ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-HD")),
                new CheckDtos.Context(null, null, null));

        BizException ex = assertThrows(BizException.class, () -> service.check(request));

        assertEquals("TS-COM-9001", ex.getCode());
        assertEquals(400, ex.getHttpStatus());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) ex.getData();
        assertEquals("MISSING_ON_BEHALF_OF", data.get("reason"));
        assertTrue(ex.getDetail().contains("on_behalf_of"), ex.getDetail());
    }

    // ==================== 用例 5b：acting_assignment_id 的归属（契约 §2 v2.11） ====================

    @Test
    @DisplayName("Agent 分支把委托人的任职填进 subject.acting_assignment_id → 403 NOT_OWNED（不静默纠正）")
    void agentActingAssignmentMustBelongToAgent() {
        // 归属澄清（v2.11）：subject.acting_assignment_id 是 **Agent 自己**的任职。
        // 这里故意填委托人张伟的任职（ASG-ZHANG）——必须被拒，绝不能"体贴地"纠正成委托人的任职，
        // 否则可见范围会悄悄变化。委托人的任职只从委托表解析。
        CheckDtos.Request request = new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(AGENT_ID, ZHANG_ASG, AGENT_ID, ZHANG_ID),
                null, ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-HD")),
                new CheckDtos.Context(null, null, null));

        BizException ex = assertThrows(BizException.class, () -> service.check(request));

        assertEquals("TS-AUTHZ-1006", ex.getCode());
        assertEquals(403, ex.getHttpStatus());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) ex.getData();
        assertEquals("NOT_OWNED", data.get("resolution"),
                "必须回 NOT_OWNED，不能改成 NOT_FOUND/NOT_ACTIVE 或静默采用");
        assertEquals(ZHANG_ASG, data.get("acting_assignment_id"));
        // 请求缺陷不产生判定：不读授权、不写决策日志
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.never())
                .selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
        org.mockito.Mockito.verifyNoInteractions(logMapper);
    }


    // ==================== 用例 6：不传 agent_id → 与早期版本 完全一致 ====================

    @Test
    @DisplayName("#6 不传 agent_id 的普通请求：decision / 键集 / subject_context 与早期版本 一致")
    void case06NonAgentRequestIsUnchanged() throws Exception {
        CheckDtos.Request plain = new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(ZHANG_ID, null),
                null, ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-HN")),
                new CheckDtos.Context(null, null, null));

        CheckDtos.Response response = service.check(plain);

        // 普通路径不因本轮改动获得交集语义：委托人自己的请求照旧 ALLOW + 华东范围
        assertEquals("ALLOW", response.decision(), response.reason());
        assertEquals("Role:R-HD", response.reason(), "reason 不应出现 Agent 前缀");
        // 非 Agent 请求不带 degraded（连键都不能出现）
        JsonNode json = WIRE.readTree(WIRE.writeValueAsString(response));
        assertFalse(json.path("subject_context").has("degraded"),
                "普通请求的 subject_context 不得多出 degraded 键");
        assertFalse(json.has("agent_id"));
    }

    // ============== 用例 7：委托已过期，但 as_of 落在有效期内 → 按 as_of 有效 ==============

    @Test
    @DisplayName("#7 委托当前已过期、as_of 落在有效期内 → 按 as_of 判为有效（时点语义）")
    void case07AsOfWithinValidityIsEffective() {
        // 委托有效期 [2026-01-01, 2026-06-01)，当前 NOW=2026-12-04 已过期
        when(agentDelegationMapper.selectCandidates(eq(TENANT), eq(AGENT_ID), eq(ZHANG_ID), any()))
                .thenReturn(List.of(delegation("2026-01-01T00:00:00Z", "2026-06-01T00:00:00Z")));
        Instant asOf = Instant.parse("2026-03-01T00:00:00Z");
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(AGENT_ID), eq(AGENT_ASG), eq(ACTION), eq(asOf), any()))
                .thenReturn(List.of(grant("R-ADMIN", "GLOBAL", "ALL", null, null)));
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(ZHANG_ID), eq(ZHANG_ASG), eq(ACTION), eq(asOf), any()))
                .thenReturn(List.of(grant("R-HD", "ORG", "ORG_TREE",
                        "{\"org_unit_id\":\"OU-HD\"}", VIEW)));
        when(mapper.selectOrgPath(TENANT, VIEW, "OU-HD", asOf, NOW)).thenReturn(HD);

        CheckDtos.Response response = service.check(request(ACTION, "OU-HD", asOf));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertEquals("TEMPORAL", response.decisionPath());
        assertEquals(asOf, response.asOf());
    }

    // ============================== 补充用例 ==============================

    @Test
    @DisplayName("补充 1：没有委托 → DENY DELEGATION_NOT_FOUND（不是 400，更不是回落普通主体）")
    void supplementaryDelegationNotFound() {
        when(agentDelegationMapper.selectCandidates(eq(TENANT), eq(AGENT_ID), eq(ZHANG_ID), any()))
                .thenReturn(List.of());

        CheckDtos.Response response = service.check(request(ACTION, "OU-HD", null));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("DELEGATION_NOT_FOUND:"), response.reason());
    }

    @Test
    @DisplayName("补充 2：同一时点两条有效委托 → 400 AMBIGUOUS_DELEGATION（引擎不替你挑一条）")
    void supplementaryAmbiguousDelegation() {
        when(agentDelegationMapper.selectCandidates(eq(TENANT), eq(AGENT_ID), eq(ZHANG_ID), any()))
                .thenReturn(List.of(
                        delegation("2026-01-01T00:00:00Z", "infinity"),
                        delegation2("DLG-2", "2026-02-01T00:00:00Z", "infinity")));

        BizException ex = assertThrows(BizException.class, () -> service.check(request(ACTION, "OU-HD", null)));

        assertEquals("TS-COM-9001", ex.getCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) ex.getData();
        assertEquals("AMBIGUOUS_DELEGATION", data.get("reason"));
        assertEquals(List.of(DELEGATION, "DLG-2"), data.get("candidate_delegation_ids"));
    }

    @Test
    @DisplayName("补充 3：两侧范围形态不可交（UNDER 兄弟节点）→ DENY SCOPE_INTERSECTION_EMPTY")
    void supplementaryScopeIntersectionEmpty() {
        // Agent 侧也被收窄到"华东下的某个子部门"，与委托人的"华东"仍可交；
        // 这里把 Agent 侧换成华南子树，制造"兄弟节点"的不可交情形。
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(AGENT_ID), eq(AGENT_ASG), eq(ACTION), any(), any()))
                .thenReturn(List.of(grant("R-HN", "ORG", "ORG_TREE",
                        "{\"org_unit_id\":\"OU-HN\"}", VIEW)));
        when(mapper.selectOrgPath(TENANT, VIEW, "OU-HN", NOW, NOW)).thenReturn(HN);

        CheckDtos.Response response = service.check(request(ACTION, "OU-HD", null));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("AGENT_SCOPE_EXCLUDES_RESOURCE:")
                        || response.reason().startsWith("SCOPE_INTERSECTION_EMPTY:"),
                "任一侧覆盖不到资源、或两侧无法相交，都必须 DENY：" + response.reason());
    }

    @Test
    @DisplayName("补充 4：Agent 无隔离单元 → 退化为只校验委托人，并回带 degraded=true")
    void supplementaryDegradedWhenAgentHasNoUnit() throws Exception {
        // Agent 的组织解析不到隔离单元；委托人/资源仍在 IU-1
        when(isolationMapper.selectCurrentIsolationUnit(TENANT, "OU-AGENT")).thenReturn(null);

        CheckDtos.Response response = service.check(request(ACTION, "OU-HD", null));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertEquals(Boolean.TRUE, response.subjectContext().degraded(),
                "退化是放松了一道边界，必须让调用方看见");
        JsonNode json = WIRE.readTree(WIRE.writeValueAsString(response));
        assertTrue(json.path("subject_context").has("degraded"));
    }

    // 补充 5（原"party_id ≠ agent_id → 400"）已随 P0 删除：
    // 两者不同现在是合法的（服务账号代声明），只有"跨隔离单元"才拒绝 —— 见下面的 P0-a / P0-b。

    // ==================== P0：服务账号代声明（party_id ≠ agent_id） ====================

    @Test
    @DisplayName("P0-a 服务账号代声明（同单元）：party_id=P-SVC、agent_id=P-AGENT1 → 允许，主体取 Agent")
    void p0ServiceAccountSameUnitAllowed() {
        when(sessionMapper.selectValidAssignments(eq(TENANT), eq(SVC_ID), any(), any()))
                .thenReturn(List.of(assignment("ASG-SVC", SVC_ID, "OU-SVC")));

        CheckDtos.Request request = new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(SVC_ID, null, AGENT_ID, ZHANG_ID),
                null, ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-HD")),
                new CheckDtos.Context(null, null, null));

        CheckDtos.Response response = service.check(request);

        assertEquals("ALLOW", response.decision(), response.reason());
        // 判定主体是 Agent：subject_context 取 Agent 的任职与组织，不是服务账号的
        assertEquals(AGENT_ASG, response.subjectContext().assignmentId());
        assertEquals("OU-AGENT", response.subjectContext().orgUnitId());
        // 授权事实只读 Agent 的：服务账号自己的角色绝不参与（否则就是"服务账号决定 Agent 权限"）
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.never())
                .selectGrantsByAssignment(eq(TENANT), eq(SVC_ID), any(), any(), any(), any());

        // 日志：agent_id 与 party_id 都是 Agent —— 调用方 P-SVC 不混进判定主体
        org.mockito.ArgumentCaptor<String> partyCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<String> agentCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(logMapper).insert(
                any(), any(), partyCaptor.capture(), any(), any(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyLong(),
                any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(),
                any(), any(), any(), agentCaptor.capture(), any(), any(), any());
        assertEquals(AGENT_ID, partyCaptor.getValue(), "日志 party_id 必须是 Agent，不是服务账号");
        assertEquals(AGENT_ID, agentCaptor.getValue(), "日志 agent_id 必须是 Agent");
    }

    @Test
    @DisplayName("P0-b 服务账号代声明（跨单元）：P-SVC 在 IU-2、Agent 在 IU-1 → 400 AGENT_SUBJECT_MISMATCH")
    void p0ServiceAccountCrossUnitRejected() {
        when(sessionMapper.selectValidAssignments(eq(TENANT), eq(SVC_ID), any(), any()))
                .thenReturn(List.of(assignment("ASG-SVC", SVC_ID, "OU-SVC")));
        when(isolationMapper.selectCurrentIsolationUnit(TENANT, "OU-SVC"))
                .thenReturn(IsolationTestSupport.unit("IU-2", "ROOT.B"));
        when(isolationMapper.selectCurrentIsolationUnit(TENANT, "OU-AGENT"))
                .thenReturn(IsolationTestSupport.unit("IU-1", "ROOT.A"));

        CheckDtos.Request request = new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(SVC_ID, null, AGENT_ID, ZHANG_ID),
                null, ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-HD")),
                new CheckDtos.Context(null, null, null));

        BizException ex = assertThrows(BizException.class, () -> service.check(request));

        assertEquals("TS-COM-9001", ex.getCode());
        assertEquals(400, ex.getHttpStatus());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) ex.getData();
        assertEquals("AGENT_SUBJECT_MISMATCH", data.get("reason"));
        assertEquals("IU-2", data.get("party_isolation_unit"));
        assertEquals("IU-1", data.get("agent_isolation_unit"));
        // 请求缺陷不产生判定：不得读授权表、不得写决策日志
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.never())
                .selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
        org.mockito.Mockito.verifyNoInteractions(logMapper);
    }

    // ==================== P1：字段策略"取最严"必须被锁住 ====================

    @Test
    @DisplayName("P1-a 字段策略取最严：Agent 侧 id_card=HIDDEN、委托人侧 id_card=FULL → 最终 HIDDEN")
    void p1FieldPolicyKeepsStrictestWhenAgentIsStricter() {
        agentFieldAccess = "HIDDEN";
        delegatorFieldAccess = "FULL";

        CheckDtos.Response response = service.check(request(ACTION, "OU-HD", null));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertEquals(com.orgauth.authz.domain.FieldAccess.HIDDEN,
                accessOf(response, "id_card"),
                "委托人声明 FULL 不得把 Agent 的 HIDDEN 放宽——放宽就是静默泄露");
    }

    @Test
    @DisplayName("P1-b 字段策略取最严：Agent 侧 id_card=FULL、委托人侧 id_card=HIDDEN → 最终 HIDDEN")
    void p1FieldPolicyKeepsStrictestWhenDelegatorIsStricter() {
        agentFieldAccess = "FULL";
        delegatorFieldAccess = "HIDDEN";

        CheckDtos.Response response = service.check(request(ACTION, "OU-HD", null));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertEquals(com.orgauth.authz.domain.FieldAccess.HIDDEN,
                accessOf(response, "id_card"),
                "Agent 声明 FULL 不得覆盖委托人的 HIDDEN——委托人比 Agent 严时同理");
    }

    private static com.orgauth.authz.domain.FieldAccess accessOf(
            CheckDtos.Response response, String field) {
        assertNotNull(response.fieldPolicy(), "ALLOW 必须带 field_policy");
        for (CheckDtos.FieldAccessEntry entry : response.fieldPolicy().fields()) {
            if (field.equals(entry.field())) {
                return entry.access();
            }
        }
        return com.orgauth.authz.domain.FieldAccess.HIDDEN; // 未声明 = 最严
    }

    // ============================== 夹具 ==============================

    private static AssignmentSnapshotRow assignment(String assignmentId, String partyId, String orgUnitId) {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId(assignmentId);
        row.setPartyId(partyId);
        row.setOrgUnitId(orgUnitId);
        row.setVersionNo(1);
        // 委托人分支会用 effectiveAt(asOf, asKnownAt) 判双时态有效性，四列必须给全
        row.setValidFrom(Instant.parse("2025-01-01T00:00:00Z"));
        row.setValidTo(Instant.parse("2027-01-01T00:00:00Z"));
        row.setTransactionFrom(Instant.parse("2025-01-01T00:00:00Z"));
        row.setTransactionTo(Instant.parse("9999-12-31T00:00:00Z"));
        return row;
    }

    private static AgentDelegationRow delegation(String validFrom, String validTo) {
        return delegation2(DELEGATION, validFrom, validTo);
    }

    private static AgentDelegationRow delegation2(String id, String validFrom, String validTo) {
        AgentDelegationRow row = new AgentDelegationRow();
        row.setDelegationId(id);
        row.setAgentId(AGENT_ID);
        row.setOnBehalfOf(ZHANG_ID);
        row.setActingAssignmentId(ZHANG_ASG);
        row.setGrantedBy("P-ADMIN");
        row.setStatus("ACTIVE");
        row.setValidFrom(instant(validFrom));
        row.setValidTo(instant(validTo));
        row.setTransactionFrom(Instant.parse("2026-01-01T00:00:00Z"));
        row.setTransactionTo(instant("infinity"));
        return row;
    }

    /**
     * 夹具里的 {@code "infinity"} 用远期时刻代替：单元测试不经过 JDBC，
     * 拿不到 PG 的 {@code infinity::timestamptz}。真实库的映射在验收 C 里验证。
     */
    private static Instant instant(String value) {
        return "infinity".equals(value)
                ? Instant.parse("9999-12-31T00:00:00Z")
                : Instant.parse(value);
    }

    private static AuthzGrantRow grant(String roleCode, String scopeType, String ruleType,
                                       String ruleValue, String viewId) {
        AuthzGrantRow grant = new AuthzGrantRow();
        grant.setRoleAssignmentId("RA-" + roleCode);
        grant.setRoleCode(roleCode);
        // 字段规则是按 roleId/permissionId 取的，两个 ID 必须给，否则 resolveFieldPolicy
        // 会提前返回 strict()，P1 的用例就变成"用最严默认值证明最严"的空断言。
        grant.setRoleId("RID-" + roleCode);
        grant.setPermissionId("PID-ASOF-DEMO");
        grant.setScopeType(scopeType);
        grant.setScopeRuleType(ruleType);
        grant.setScopeRuleValue(ruleValue);
        grant.setViewId(viewId);
        return grant;
    }

    private static com.orgauth.authz.infra.FieldAccessRuleRow fieldRule(String field, String access) {
        com.orgauth.authz.infra.FieldAccessRuleRow row =
                new com.orgauth.authz.infra.FieldAccessRuleRow();
        row.setResourceType("order");
        row.setFieldPattern(field);
        row.setAccess(access);
        return row;
    }

    private static CheckDtos.Request request(String action, String resourceOrgId, Instant asOf) {
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(AGENT_ID, null, AGENT_ID, ZHANG_ID),
                null, action,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", resourceOrgId)),
                new CheckDtos.Context(asOf, null, null));
    }
}
