package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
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
import com.orgauth.authz.infra.ParamConstraintMapper;
import com.orgauth.authz.infra.ParamConstraintRow;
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
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * 参数约束：工具参数约束（契约 §5.1）的验收用例。
 *
 * <p><b>红线</b>：约束只能变严。三条测试维度覆盖它——
 * <ol>
 *   <li><b>方向性</b>（{@link #directionalSubsetProperty()}）：枚举候选值，断言交集的解
 *       ⊆ 任一侧的解；<b>只断言单个例子是不够的</b>——求交表写对了、代码整体写反成并集，
 *       单例也可能恰好通过。</li>
 *   <li><b>同侧多规则</b>：两条规则必须按同一张表求交，禁止"最后一条生效"。</li>
 *   <li><b>三态 DENY</b>：CONFLICT / MISSING / VIOLATED 各一条，且响应 {@code param_constraints == []}。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ParamConstraintTest {

    private static final String TENANT = "T-AI2";
    private static final String AGENT_ID = "P-AGENT1";
    private static final String AGENT_ASG = "ASG-AGENT";
    private static final String ZHANG_ID = "P-ZHANG";
    private static final String ZHANG_ASG = "ASG-ZHANG";
    private static final String ACTION = "tool:call";
    private static final String VIEW = "VIEW-ADMIN";
    private static final String DELEGATION = "DLG-1";
    private static final String HD = "ROOT.HD";
    private static final String AGENT_POLICY = "SP-AGENT";
    private static final String DELEGATOR_POLICY = "SP-DELEGATOR";
    private static final Instant NOW = Instant.parse("2026-12-04T06:00:00Z");

    private static final ObjectMapper WIRE = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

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
    @Mock private ParamConstraintMapper paramConstraintMapper;

    /** 每个用例自己设定"两侧各有哪些规则"。 */
    private List<ParamConstraintRow> agentRules = new ArrayList<>();
    private List<ParamConstraintRow> delegatorRules = new ArrayList<>();

    private AuthorizationAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        lenient().when(clock.now()).thenReturn(NOW);
        lenient().when(mapper.selectPolicyVersion(TENANT)).thenReturn(31);

        lenient().when(sessionMapper.selectValidAssignments(eq(TENANT), eq(AGENT_ID), any(), any()))
                .thenReturn(List.of(assignment(AGENT_ASG, AGENT_ID, "OU-AGENT")));
        lenient().when(sessionMapper.selectValidAssignments(eq(TENANT), eq(ZHANG_ID), any(), any()))
                .thenReturn(List.of(assignment(ZHANG_ASG, ZHANG_ID, "OU-HD")));
        lenient().when(sessionMapper.selectAssignmentHistory(eq(TENANT), eq(ZHANG_ASG)))
                .thenReturn(List.of(assignment(ZHANG_ASG, ZHANG_ID, "OU-HD")));

        lenient().when(agentDelegationMapper.selectCandidates(eq(TENANT), eq(AGENT_ID), eq(ZHANG_ID), any()))
                .thenReturn(List.of(delegation()));
        IsolationTestSupport.stubSameUnit(isolationMapper, "IU-1");

        // Agent 侧：ALL；委托人侧：华东子树。两边的授权都带 policyId，约束按它挂载。
        lenient().when(mapper.selectGrantsByAssignment(
                        eq(TENANT), eq(AGENT_ID), eq(AGENT_ASG), eq(ACTION), any(), any()))
                .thenReturn(List.of(grant("R-ADMIN", AGENT_POLICY)));
        lenient().when(mapper.selectGrantsByAssignment(
                        eq(TENANT), eq(ZHANG_ID), eq(ZHANG_ASG), eq(ACTION), any(), any()))
                .thenReturn(List.of(grant("R-HD", DELEGATOR_POLICY)));
        lenient().when(mapper.selectOrgPath(TENANT, VIEW, "OU-HD", NOW, NOW)).thenReturn(HD);

        // 约束按"命中的策略"返回：这样两侧规则可以分别构造，也验证了 policyId 的挂载关系。
        lenient().when(paramConstraintMapper.selectApplicable(any(), anyList(), any(), any()))
                .thenAnswer(invocation -> {
                    List<String> policyIds = invocation.getArgument(1);
                    List<ParamConstraintRow> rows = new ArrayList<>();
                    if (policyIds.contains(AGENT_POLICY)) {
                        rows.addAll(agentRules);
                    }
                    if (policyIds.contains(DELEGATOR_POLICY)) {
                        rows.addAll(delegatorRules);
                    }
                    return rows;
                });

        service = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                collectionMapper, null, agentDelegationMapper, paramConstraintMapper);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ======================= 用例 1：两侧约束相同 =======================

    @Test
    @DisplayName("#1 两侧约束相同 → ALLOW，param_constraints 为两侧之一")
    void case1SameConstraintBothSides() {
        agentRules = List.of(rule("c1", AGENT_POLICY, "to", "PREFIX", "\"alice@\""));
        delegatorRules = List.of(rule("c2", DELEGATOR_POLICY, "to", "PREFIX", "\"alice@\""));

        CheckDtos.Response response = service.check(request(Map.of("to", "alice@company.com")));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertEquals(1, response.paramConstraints().size());
        assertConstraint(response.paramConstraints().get(0), "to", "PREFIX", "alice@");
    }

    // ==================== 用例 2：PREFIX 收敛为更长的 ====================

    @Test
    @DisplayName("#2 Agent @company.com、委托人 @sub.company.com → ALLOW，收敛为更长的 @sub.company.com")
    void case2PrefixNarrowsToLonger() {
        agentRules = List.of(rule("c1", AGENT_POLICY, "to", "PREFIX", "\"alice@\""));
        delegatorRules = List.of(rule("c2", DELEGATOR_POLICY, "to", "PREFIX", "\"alice@sub.\""));

        CheckDtos.Response response = service.check(request(Map.of("to", "alice@sub.company.com")));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertConstraint(response.paramConstraints().get(0), "to", "PREFIX", "alice@sub.");
    }

    // ======================= 用例 3（红线）：冲突 =======================

    @Test
    @DisplayName("#3 Agent @company.com、委托人 @other.com → DENY + PARAM_CONSTRAINT_CONFLICT，响应 constraints=[]")
    void case3ConflictDenies() throws Exception {
        agentRules = List.of(rule("c1", AGENT_POLICY, "to", "PREFIX", "\"alice@\""));
        delegatorRules = List.of(rule("c2", DELEGATOR_POLICY, "to", "PREFIX", "\"bob@\""));

        CheckDtos.Response response = service.check(request(Map.of("to", "alice@company.com")));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("PARAM_CONSTRAINT_CONFLICT: to"), response.reason());
        assertNotNull(response.paramConstraints(), "Agent 场景必须出现该键");
        assertTrue(response.paramConstraints().isEmpty(),
                "DENY 时响应不给原始约束（避免被当成可用范围）");
        // 但日志必须留两侧原始约束（决策 §七.4）
        String payload = lastLogPayload();
        assertTrue(payload.contains("param_constraints_agent"), payload);
        assertTrue(payload.contains("param_constraints_delegator"), payload);
        assertTrue(payload.contains("CONFLICT"), payload);
        assertTrue(payload.contains("bob@"), "委托人侧的原始约束必须进日志：" + payload);
    }

    // ==================== 用例 4：只有委托人侧有约束 ====================

    @Test
    @DisplayName("#4 只有委托人侧有约束 → ALLOW，带上该约束（约束只会更严）")
    void case4OnlyDelegatorHasConstraint() {
        delegatorRules = List.of(rule("c2", DELEGATOR_POLICY, "table", "IN", "[\"contract\",\"customer\"]"));

        CheckDtos.Response response = service.check(request(Map.of("table", "contract")));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertConstraint(response.paramConstraints().get(0), "table", "IN",
                List.of("contract", "customer"));
    }

    // =============== 用例 5：第一版不支持的 op → fail-closed ===============

    @Test
    @DisplayName("#5 不可满足的 op（REGEX）→ DENY（fail-closed，不当成“没有约束”）")
    void case5UnsupportedOpDenies() {
        delegatorRules = List.of(rule("c2", DELEGATOR_POLICY, "to", "REGEX", "\"^a.*\""));

        CheckDtos.Response response = service.check(request(Map.of("to", "alice@company.com")));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("PARAM_CONSTRAINT_CONFLICT: to"), response.reason());
        assertTrue(response.paramConstraints().isEmpty());
    }

    // =============== 用例 6（A 项反向断言）：普通请求不含该键 ===============

    @Test
    @DisplayName("#6 普通请求（无 agent）→ 响应 JSON **不含** param_constraints 键")
    void case6PlainRequestHasNoKey() throws Exception {
        CheckDtos.Request plain = new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(ZHANG_ID, null),
                null, ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-HD")),
                new CheckDtos.Context(null, null, null));

        CheckDtos.Response response = service.check(plain);

        assertEquals("ALLOW", response.decision(), response.reason());
        assertNull(response.paramConstraints());
        JsonNode json = WIRE.readTree(WIRE.writeValueAsString(response));
        assertFalse(json.has("param_constraints"),
                "普通请求的键集必须与Agent 能力 逐字一致（不得多出 param_constraints）");
    }

    // ==================== B 项：MISSING / VIOLATED 三态 ====================

    @Test
    @DisplayName("#7 声明了约束但没传参数 → DENY PARAM_MISSING: to，constraints=[]")
    void case7MissingParamDenies() {
        delegatorRules = List.of(rule("c2", DELEGATOR_POLICY, "to", "PREFIX", "\"alice@\""));

        CheckDtos.Response response = service.check(request(Map.of()));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("PARAM_MISSING: to"), response.reason());
        assertTrue(response.paramConstraints().isEmpty());
    }

    @Test
    @DisplayName("#8 传了参数但不满足 → DENY PARAM_CONSTRAINT_VIOLATED: to，constraints=[]")
    void case8ViolatedParamDenies() {
        delegatorRules = List.of(rule("c2", DELEGATOR_POLICY, "to", "PREFIX", "\"alice@\""));

        CheckDtos.Response response = service.check(request(Map.of("to", "bob@other.com")));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("PARAM_CONSTRAINT_VIOLATED: to"), response.reason());
        assertTrue(response.paramConstraints().isEmpty());
    }

    // ============ 裁定 3：同侧多规则按同一张表求交，禁止“最后一条生效” ============

    @Test
    @DisplayName("#9 同侧同 param 两条 PREFIX → 取更长的（不是“最后一条生效”）")
    void case9SameSideRulesAreIntersectedNotOverwritten() {
        // 故意把"更长的前缀"放在前面、"更短的"放在后面：
        // 若实现是"最后一条生效"，结果会变成 @company.com（更松）→ 本用例能抓到。
        delegatorRules = List.of(
                rule("c2a", DELEGATOR_POLICY, "to", "PREFIX", "\"alice@sub.\""),
                rule("c2b", DELEGATOR_POLICY, "to", "PREFIX", "\"alice@\""));

        CheckDtos.Response response = service.check(request(Map.of("to", "alice@sub.company.com")));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertConstraint(response.paramConstraints().get(0), "to", "PREFIX", "alice@sub.");
    }

    @Test
    @DisplayName("#10 同侧同 param 两条规则互不相容 → DENY（该侧不可满足）")
    void case10SameSideConflictDenies() {
        delegatorRules = List.of(
                rule("c2a", DELEGATOR_POLICY, "to", "PREFIX", "\"alice@a.\""),
                rule("c2b", DELEGATOR_POLICY, "to", "PREFIX", "\"alice@b.\""));

        CheckDtos.Response response = service.check(request(Map.of("to", "alice@a.com")));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("PARAM_CONSTRAINT_CONFLICT: to"), response.reason());
        assertTrue(response.reason().contains("DELEGATOR_SIDE_UNSATISFIABLE"), response.reason());
    }

    // ==================== 用例 12–14（v2.2）：SUFFIX 算子 ====================

    @Test
    @DisplayName("#12 SUFFIX 收敛：company.com ∩ sub.company.com → 取更长的 sub.company.com")
    void case12SuffixDomainNarrows() {
        // 注意取值：SUFFIX 是**字节后缀**。"@sub.company.com" 并不以 "@company.com" 结尾
        // （点号边界），所以用"域名本体"company.com / sub.company.com 才是真正嵌套的写法。
        agentRules = List.of(rule("c1", AGENT_POLICY, "to", "SUFFIX", "\"company.com\""));
        delegatorRules = List.of(rule("c2", DELEGATOR_POLICY, "to", "SUFFIX", "\"sub.company.com\""));

        CheckDtos.Response response = service.check(request(Map.of("to", "alice@sub.company.com")));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertConstraint(response.paramConstraints().get(0), "to", "SUFFIX", "sub.company.com");
    }

    @Test
    @DisplayName("#13 SUFFIX ∩ EQ：EQ 值以该后缀结尾 → 保留 EQ")
    void case13SuffixIntersectEq() {
        agentRules = List.of(rule("c1", AGENT_POLICY, "to", "SUFFIX", "\"@company.com\""));
        delegatorRules = List.of(rule("c2", DELEGATOR_POLICY, "to", "EQ", "\"alice@company.com\""));

        CheckDtos.Response response = service.check(request(Map.of("to", "alice@company.com")));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertConstraint(response.paramConstraints().get(0), "to", "EQ", "alice@company.com");
    }

    @Test
    @DisplayName("#14 SUFFIX ∩ PREFIX → 一律不可满足（不做正则推理）→ DENY")
    void case14SuffixIntersectPrefixIsUnsatisfiable() {
        agentRules = List.of(rule("c1", AGENT_POLICY, "to", "SUFFIX", "\"@company.com\""));
        delegatorRules = List.of(rule("c2", DELEGATOR_POLICY, "to", "PREFIX", "\"alice@\""));

        CheckDtos.Response response = service.check(request(Map.of("to", "alice@company.com")));

        assertEquals("DENY", response.decision(),
                "PREFIX 与 SUFFIX 的合取无法用现有 wire 形态表达，必须 fail-closed");
        assertTrue(response.reason().startsWith("PARAM_CONSTRAINT_CONFLICT: to"), response.reason());
        assertTrue(response.paramConstraints().isEmpty());
    }

    @Test
    @DisplayName("#15 未装配参数约束能力 → DENY 用独立前缀 PARAM_CONSTRAINT_UNSUPPORTED（不是 CONFLICT）")
    void case15UnsupportedWhenMapperMissing() {
        AuthorizationAppService withoutConstraints = AuthorizationAppServiceTestFactory.create(
                mapper, clock, new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                collectionMapper, null, agentDelegationMapper, null);

        CheckDtos.Response response = withoutConstraints.check(request(Map.of("to", "alice@company.com")));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("PARAM_CONSTRAINT_UNSUPPORTED:"), response.reason());
        assertTrue(!response.reason().startsWith("PARAM_CONSTRAINT_CONFLICT"),
                "漏装配不是「两侧冲突」，混用会把排查方向带偏");
        assertTrue(response.paramConstraints().isEmpty());
    }

    // ==================== C 项：方向性（交集 ⊆ 两侧） ====================

    @Test
    @DisplayName("#11 方向性：交集解集必须是任一侧解集的子集（枚举候选值），且可满足组合非空")
    void directionalSubsetProperty() {
        List<CheckDtos.ParamConstraint> variants = List.of(
                new CheckDtos.ParamConstraint("v", "EQ", "a"),
                new CheckDtos.ParamConstraint("v", "EQ", "ab"),
                new CheckDtos.ParamConstraint("v", "IN", List.of("a", "ab", "abc")),
                new CheckDtos.ParamConstraint("v", "IN", List.of("ab", "x")),
                new CheckDtos.ParamConstraint("v", "PREFIX", "a"),
                new CheckDtos.ParamConstraint("v", "PREFIX", "ab"),
                // v2.2：SUFFIX 也进同一张表做方向性校验（含与 PREFIX/IN/EQ 的交叉组合）
                new CheckDtos.ParamConstraint("v", "SUFFIX", "b"),
                new CheckDtos.ParamConstraint("v", "SUFFIX", "ab"),
                new CheckDtos.ParamConstraint("v", "SUFFIX", "abc"));

        List<String> candidates = List.of("a", "ab", "abc", "b", "x", "abcd", "zab", "zzab");
        int satisfiablePairs = 0;
        int satisfiableSuffixPairs = 0;
        for (CheckDtos.ParamConstraint left : variants) {
            for (CheckDtos.ParamConstraint right : variants) {
                CheckDtos.ParamConstraint merged = ParamConstraintResolver.intersect(left, right);
                if (merged == null) {
                    continue;
                }
                satisfiablePairs++;
                if ("SUFFIX".equals(left.op()) || "SUFFIX".equals(right.op())) {
                    satisfiableSuffixPairs++;
                }
                for (String candidate : candidates) {
                    if (ParamConstraintResolver.satisfies(merged, candidate)) {
                        assertTrue(ParamConstraintResolver.satisfies(left, candidate),
                                "交集比左侧更松：" + describe(left) + " ∩ " + describe(right)
                                        + " = " + describe(merged) + "，但 " + candidate + " 不满足左侧");
                        assertTrue(ParamConstraintResolver.satisfies(right, candidate),
                                "交集比右侧更松：" + describe(left) + " ∩ " + describe(right)
                                        + " = " + describe(merged) + "，但 " + candidate + " 不满足右侧");
                    }
                }
            }
        }
        assertTrue(satisfiablePairs > 0, "求交表不该全为不可满足（否则方向性断言退化成空跑）");
        assertTrue(satisfiableSuffixPairs > 0,
                "SUFFIX 相关组合必须至少有一组可满足（否则 SUFFIX 分支等于永远 DENY）");
    }

    // ============================== 夹具 ==============================

    private static void assertConstraint(CheckDtos.ParamConstraint actual, String param, String op,
                                         Object value) {
        assertNotNull(actual);
        assertEquals(param, actual.param());
        assertEquals(op, actual.op());
        assertEquals(value, actual.value());
    }

    private static String describe(CheckDtos.ParamConstraint constraint) {
        return constraint.op() + "(" + constraint.value() + ")";
    }

    private String lastLogPayload() throws Exception {
        org.mockito.ArgumentCaptor<String> payload =
                org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(logMapper).insert(
                any(), any(), any(), payload.capture(), any(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyLong(),
                any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any());
        return payload.getValue();
    }

    private static AssignmentSnapshotRow assignment(String assignmentId, String partyId, String orgUnitId) {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId(assignmentId);
        row.setPartyId(partyId);
        row.setOrgUnitId(orgUnitId);
        row.setVersionNo(1);
        row.setValidFrom(Instant.parse("2025-01-01T00:00:00Z"));
        row.setValidTo(Instant.parse("2027-01-01T00:00:00Z"));
        row.setTransactionFrom(Instant.parse("2025-01-01T00:00:00Z"));
        row.setTransactionTo(Instant.parse("9999-12-31T00:00:00Z"));
        return row;
    }

    private static AgentDelegationRow delegation() {
        AgentDelegationRow row = new AgentDelegationRow();
        row.setDelegationId(DELEGATION);
        row.setAgentId(AGENT_ID);
        row.setOnBehalfOf(ZHANG_ID);
        row.setActingAssignmentId(ZHANG_ASG);
        row.setGrantedBy("P-ADMIN");
        row.setStatus("ACTIVE");
        row.setValidFrom(Instant.parse("2025-01-01T00:00:00Z"));
        row.setValidTo(Instant.parse("9999-12-31T00:00:00Z"));
        row.setTransactionFrom(Instant.parse("2025-01-01T00:00:00Z"));
        row.setTransactionTo(Instant.parse("9999-12-31T00:00:00Z"));
        return row;
    }

    private static AuthzGrantRow grant(String roleCode, String policyId) {
        AuthzGrantRow grant = new AuthzGrantRow();
        grant.setRoleAssignmentId("RA-" + roleCode);
        grant.setRoleCode(roleCode);
        grant.setRoleId("RID-" + roleCode);
        grant.setPolicyId(policyId);
        grant.setScopeType("ORG");
        grant.setScopeRuleType("ORG_TREE");
        grant.setScopeRuleValue("{\"org_unit_id\":\"OU-HD\"}");
        grant.setViewId(VIEW);
        return grant;
    }

    private static ParamConstraintRow rule(String id, String policyId, String param, String op,
                                           String valueJson) {
        ParamConstraintRow row = new ParamConstraintRow();
        row.setConstraintId(id);
        row.setPolicyId(policyId);
        row.setParamName(param);
        row.setOp(op);
        row.setValueJson(valueJson);
        return row;
    }

    private CheckDtos.Request request(Map<String, String> params) {
        Map<String, String> attrs = new LinkedHashMap<>();
        attrs.put("org_id", "OU-HD");
        attrs.putAll(params);
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(AGENT_ID, null, AGENT_ID, ZHANG_ID),
                null, ACTION,
                new CheckDtos.Resource("tool", "mail.send", attrs),
                new CheckDtos.Context(null, null, null));
    }
}
