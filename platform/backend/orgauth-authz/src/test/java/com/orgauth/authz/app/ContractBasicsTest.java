package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orgauth.authz.infra.AssignmentSnapshotRow;
import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.AuthzGrantRow;
import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.authz.infra.AuthzSessionMapper;
import com.orgauth.authz.infra.CollectionMapper;
import com.orgauth.authz.infra.CollectionRow;
import com.orgauth.authz.infra.ExplicitDenyMapper;
import com.orgauth.authz.infra.IsolationMapper;
import com.orgauth.authz.infra.ResourceOwnershipMapper;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.mcp.AuthzClient;
import com.orgauth.mcp.AuthzTools;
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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AI 能力的 20 个契约用例（编号与早期版本 的验收用例清单一致）。
 *
 * <p><b>为什么在 authz 模块而不是 archtest：</b>{@code orgauth-archtest} 是纯 ArchUnit
 * （只依赖各模块 test scope，没有 spring-test / MockMvc），把契约用例塞进去等于借一个
 * 错误的地方放测试。这些用例与 {@code AuthorizationGoldenCasesV3Test} 同源：
 * mock mapper + 固定时钟 + 固定 TenantContext，<b>不建库、不连服务</b>。
 *
 * <p><b>为什么一部分用例断言 mapper 的入参而不是只看响应：</b>新增的 {@code as_of}
 * 若只在 Service 内部被"算了一下"却没传进 SQL，响应可能照样看起来正确（因为反正是
 * 同一个租户的树）。用 {@code ArgumentCaptor} 钉住"valid 轴收到 as_of、认知轴收到 now"
 * 才能证明它真的进到了时态谓词里。
 *
 * <p><b>严格桩的取舍：</b>类级 {@link Strictness#LENIENT}——共享夹具（任职、隔离单元）
 * 只被一部分用例触发，逐条写 {@code lenient()} 会让每条用例多 5 行噪音；而"某条用例
 * 需要什么桩"在用例体内仍然显式可见。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ContractBasicsTest {

    private static final String TENANT = "T-AI0";
    private static final String PARTY = "P-AI0";
    private static final String ASG = "ASG-AI0";
    private static final String ACTION = "order:read";
    private static final String VIEW = "VIEW-ADMIN";
    private static final Instant NOW = Instant.parse("2026-12-04T02:00:00Z");
    /** 拆分前一天（业务时点）。 */
    private static final Instant BEFORE = NOW.minusSeconds(86_400L * 30);

    /** 与 Spring 全局一致（SNAKE_CASE + ISO 时间）——wire 断言必须用它，不能用裸 ObjectMapper。 */
    private static final ObjectMapper WIRE = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false);

    /** 服务内部用的 mapper（只做 JSON 解析，不需要命名策略）。 */
    private static final ObjectMapper PLAIN = new ObjectMapper();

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

    private AuthorizationAppService service;
    private VisibleOrgsService visibleOrgs;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        lenient().when(clock.now()).thenReturn(NOW);
        lenient().when(mapper.selectPolicyVersion(TENANT)).thenReturn(12);
        lenient().when(sessionMapper.selectValidAssignments(eq(TENANT), eq(PARTY), any(), any()))
                .thenReturn(List.of(assignment()));
        IsolationTestSupport.stubSameUnit(isolationMapper, "IU-1");

        service = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                collectionMapper);
        visibleOrgs = new VisibleOrgsService(mapper, clock, PLAIN);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ============================ 1–3 基本判定 ============================

    @Test
    @DisplayName("#1 基本 ALLOW：ALL 范围 → decision=ALLOW，row_filter=ALL")
    void case01AllowAllScope() {
        stubGrants(grant("R-ADMIN", "GLOBAL", "ALL", null, null));

        CheckDtos.Response response = service.check(request(ACTION, null, Map.of("org_id", "OU-RES")));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertEquals(1, response.rowFilters().size());
        assertEquals("ALL", response.rowFilters().get(0).op());
        assertEquals("*", response.rowFilters().get(0).field());
        assertEquals("Role:R-ADMIN", response.reason());
        assertEquals("FAST", response.decisionPath());
    }

    @Test
    @DisplayName("#2 DENY：查不到任何授权 → NO_GRANT_IN_DIMENSION，row_filters 为空数组而非 null")
    void case02DenyNoGrant() {
        stubGrants();

        CheckDtos.Response response = service.check(request(ACTION, null, Map.of("org_id", "OU-RES")));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("NO_GRANT_IN_DIMENSION:"), response.reason());
        assertNotNull(response.rowFilters(), "DENY 的 row_filters 必须是空数组，不能是 null");
        assertTrue(response.rowFilters().isEmpty());
    }

    @Test
    @DisplayName("#3 DENY：显式拒绝优先于授权（即使有 ALL 授权也拒绝）")
    void case03ExplicitDenyWins() {
        stubGrants(grant("R-ADMIN", "GLOBAL", "ALL", null, null));
        when(explicitDenyMapper.match(TENANT, PARTY, ACTION, "order", "OU-RES"))
                .thenReturn("该人员已被禁止读取订单");

        CheckDtos.Response response = service.check(request(ACTION, null, Map.of("org_id", "OU-RES")));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("EXPLICIT_DENY:"), response.reason());
        assertTrue(response.rowFilters().isEmpty());
    }

    // ========================= 4–6 范围策略展开 =========================

    @Test
    @DisplayName("#4 ORG_TREE：展开为 UNDER 行过滤，值取自当时路径")
    void case04OrgTreeUnder() {
        stubGrants(grant("R-ORG", "ORG", "ORG_TREE", "{\"org_unit_id\":\"U-1\"}", VIEW));
        when(mapper.selectOrgPath(TENANT, VIEW, "U-1", NOW, NOW)).thenReturn("A.B");

        CheckDtos.Response response = service.check(request(ACTION, null, Map.of("org_id", "OU-RES")));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertEquals("UNDER", response.rowFilters().get(0).op());
        assertEquals("A.B", response.rowFilters().get(0).value());
        assertTrue(response.rowFilterExpandable(), "FAST 的 UNDER 可以用当前快照展开");
    }

    @Test
    @DisplayName("#5 SELF：展开为 owner_party_id EQ，值来自调用方上下文")
    void case05SelfEq() {
        stubGrants(grant("R-SELF", "ORG", "SELF", null, VIEW));

        CheckDtos.Response response = service.check(
                request(ACTION, null, Map.of("org_id", "OU-RES", "owner_party_id", "P-OWNER")));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertEquals("EQ", response.rowFilters().get(0).op());
        assertEquals("owner_party_id", response.rowFilters().get(0).field());
        assertEquals("P-OWNER", response.rowFilters().get(0).value());
    }

    @Test
    @DisplayName("#6 COLLECTION：下发 op=COLLECTION 的 id@version（不展开成 ID 列表），并带计数")
    void case06CollectionFilterAndCounts() {
        stubGrants(grant("R-COL", "ORG", "COLLECTION",
                "{\"collection_id\":\"COL-1\"}", VIEW));
        CollectionRow row = new CollectionRow();
        row.setCollectionId("COL-1");
        row.setCurrentVersion(3);
        row.setMemberCount(10);
        row.setActive(true);
        when(collectionMapper.selectCollectionForCheck(TENANT, "COL-1")).thenReturn(row);
        when(collectionMapper.sumVisibleUnitCounts(TENANT, "COL-1", 3, List.of("IU-1"), VIEW))
                .thenReturn(8);

        CheckDtos.Response response = service.check(request(ACTION, null, Map.of("org_id", "OU-RES")));

        assertEquals("ALLOW", response.decision(), response.reason());
        CheckDtos.RowFilter filter = response.rowFilters().get(0);
        assertEquals("COLLECTION", filter.op());
        assertEquals("COL-1@3", filter.value(), "COLLECTION 的 value 必须带 @version");
        assertNotNull(response.collectionScope());
        assertEquals(10, response.collectionScope().reportedCount());
        assertEquals(8, response.collectionScope().visibleCount());
        assertEquals(2, response.collectionScope().filteredOutCount());
    }

    // =========================== 7–8 跨隔离单元 ===========================

    @Test
    @DisplayName("#7 跨隔离单元且无穿透 → DENY ISOLATION_CROSS_UNIT，且从未读授权表")
    void case07CrossIsolationUnitDenies() {
        when(isolationMapper.selectCurrentIsolationUnit(TENANT, "OU-SUBJ"))
                .thenReturn(IsolationTestSupport.unit("IU-1", "ROOT.A"));
        when(isolationMapper.selectCurrentIsolationUnit(TENANT, "OU-RES"))
                .thenReturn(IsolationTestSupport.unit("IU-2", "ROOT.B"));
        when(isolationMapper.selectPenetrationGrant(eq(TENANT), eq(PARTY), eq("ROOT.B"),
                eq("order"), any())).thenReturn(null);

        CheckDtos.Response response = service.check(request(ACTION, null, Map.of("org_id", "OU-RES")));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("ISOLATION_CROSS_UNIT:"), response.reason());
        // 闸门在授权读取之前：这条 DENY 不产生任何权限表访问
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.never())
                .selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("#8 隔离单元无法解析 → DENY ISOLATION_UNRESOLVED（同样就地拒绝，不回落租户）")
    void case08IsolationUnresolvedDenies() {
        when(isolationMapper.selectCurrentIsolationUnit(TENANT, "OU-SUBJ")).thenReturn(null);

        CheckDtos.Response response = service.check(request(ACTION, null, Map.of("org_id", "OU-RES")));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("ISOLATION_UNRESOLVED:"), response.reason());
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.never())
                .selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    // ============================= 9–11 时点 =============================

    @Test
    @DisplayName("#9 as_of=历史时点：TEMPORAL 路径、as_of 原样回带、UNDER 用当时路径")
    void case09HistoricalAsOfInCheck() {
        stubGrants(grant("R-ORG", "ORG", "ORG_TREE", "{\"org_unit_id\":\"U-1\"}", VIEW));
        when(mapper.selectOrgPath(TENANT, VIEW, "U-1", BEFORE, NOW)).thenReturn("A.OLD.B");

        CheckDtos.Response response = service.check(request(ACTION, BEFORE, Map.of("org_id", "OU-RES")));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertEquals("TEMPORAL", response.decisionPath());
        assertEquals(BEFORE, response.asOf(), "as_of 必须回带填充后的实际值");
        assertEquals(NOW, response.asKnownAt(), "只传 as_of 时认知轴按契约取 now");
        assertEquals("A.OLD.B", response.rowFilters().get(0).value());
        assertFalse(response.rowFilterExpandable(), "历史判定的 UNDER 不能用当前组织快照展开");
    }

    @Test
    @DisplayName("#10 as_of=now 显式传入：判定结果与不传一致，但 decision_path=TEMPORAL")
    void case10ExplicitNowIsTemporalButSameDecision() {
        stubGrants(grant("R-ADMIN", "GLOBAL", "ALL", null, null));

        CheckDtos.Response fast = service.check(request(ACTION, null, Map.of("org_id", "OU-RES")));
        CheckDtos.Response temporal = service.check(request(ACTION, NOW, Map.of("org_id", "OU-RES")));

        assertEquals(fast.decision(), temporal.decision());
        assertEquals(fast.rowFilters(), temporal.rowFilters());
        assertEquals("FAST", fast.decisionPath());
        assertEquals("TEMPORAL", temporal.decisionPath(),
                "是否走 TEMPORAL 只看输入有没有带时点参数，不看值是否等于 now");
    }

    @Test
    @DisplayName("#11 as_of 为未来时间 → 400 TS-COM-9001 + data.reason=AS_OF_IN_FUTURE")
    void case11FutureAsOfIsRejected() {
        when(mapper.selectViewId(TENANT, "ADMIN")).thenReturn(VIEW);
        Instant future = NOW.plusSeconds(3600);

        BizException ex = assertThrows(BizException.class,
                () -> visibleOrgs.visible(PARTY, ACTION, "ADMIN", future));

        assertEquals("TS-COM-9001", ex.getCode());
        assertEquals(400, ex.getHttpStatus());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) ex.getData();
        assertEquals("AS_OF_IN_FUTURE", data.get("reason"));
        assertTrue(ex.getDetail().contains("as_of 不能晚于当前时间"), ex.getDetail());
    }

    // ========================== 12–13 字段级契约 ==========================

    @Test
    @DisplayName("#12 field_policy 占位：DENY 时为最严全集 {EXPLICIT, [], HIDDEN}")
    void case12FieldPolicyStrictOnDeny() {
        stubGrants();

        CheckDtos.Response response = service.check(request(ACTION, null, Map.of("org_id", "OU-RES")));

        assertEquals("EXPLICIT", response.fieldPolicy().mode());
        assertTrue(response.fieldPolicy().fields().isEmpty());
        assertEquals(com.orgauth.authz.domain.FieldAccess.HIDDEN,
                response.fieldPolicy().uncovered());
    }

    @Test
    @DisplayName("#13 field_policy 占位：ALLOW 但无字段规则时同样是 fields=[]（不是“全部可见”）")
    void case13FieldPolicyStrictOnAllow() {
        stubGrants(grant("R-ADMIN", "GLOBAL", "ALL", null, null));

        CheckDtos.Response response = service.check(request(ACTION, null, Map.of("org_id", "OU-RES")));

        assertEquals("ALLOW", response.decision());
        assertEquals("EXPLICIT", response.fieldPolicy().mode());
        assertTrue(response.fieldPolicy().fields().isEmpty());
        assertEquals(com.orgauth.authz.domain.FieldAccess.HIDDEN,
                response.fieldPolicy().uncovered(),
                "没有规则 = 最严全集；绝不能是“没有限制”");
    }

    // ========================= 14–15 不传新字段兼容 =========================

    @Test
    @DisplayName("#14 不传新字段：/check 响应键集与改造前完全一致（无 remaining / field_rules / agent_id）")
    void case14CheckWireKeysUnchanged() throws Exception {
        stubGrants(grant("R-ADMIN", "GLOBAL", "ALL", null, null));

        CheckDtos.Response response = service.check(request(ACTION, null, Map.of("org_id", "OU-RES")));
        JsonNode envelope = WIRE.readTree(WIRE.writeValueAsString(ApiResponse.ok(response)));

        assertEquals(List.of("code", "data", "message", "trace_id"), fieldNames(envelope),
                "响应信封不得因本次改动多出键");

        List<String> dataKeys = fieldNames(envelope.path("data"));
        assertEquals(List.of(
                        "as_known_at", "as_of", "collection_scope", "current_policy_version",
                        "decision", "decision_path", "deny_not_time_aware", "dimension",
                        "field_policy", "grant_sources", "policy_version", "policy_version_exact",
                        "reason", "row_filter_expandable", "row_filters", "scope_policy_hash",
                        "subject_context"),
                dataKeys,
                "改造前后 data 的键集必须逐字相同（新增可选字段不出现）");
        String raw = envelope.path("data").toString();
        assertFalse(raw.contains("remaining"), "早期版本 不引入 remaining（配额能力 再设计）");
        assertFalse(raw.contains("field_rules"), "字段级契约沿用既有 field_policy，不新增 field_rules");
        assertFalse(raw.contains("agent_id"), "agent_id 不被识别为可用主体字段（传即 400）");
    }

    @Test
    @DisplayName("#15 不传 as_of：visible-orgs 两轴都取 now，与改造前逐字一致")
    void case15VisibleOrgsWithoutAsOfUsesNowOnBothAxes() {
        stubVisibleOrgs();

        VisibleOrgsService.Result result = visibleOrgs.visible(PARTY, ACTION, "ADMIN");

        assertEquals("SCOPED", result.reason());
        assertEquals(List.of("OU-TODAY"), result.orgUnitIds());
        verify(mapper).selectGrants(TENANT, PARTY, ACTION, NOW, NOW);
        verify(mapper).selectOrgPath(TENANT, VIEW, "OU-DEPT", NOW, NOW);
        verify(mapper).selectSubtreeOrgIds(TENANT, VIEW, "ROOT.TODAY", NOW, NOW);
    }

    // ============================ 16–17 新动作 ============================

    @Test
    @DisplayName("#16 新动作 tool:call：走同一条判定链，可正常 ALLOW")
    void case16NewActionToolCall() {
        String action = "tool:call";
        when(mapper.selectGrantsByAssignment(TENANT, PARTY, ASG, action, NOW, NOW))
                .thenReturn(List.of(grant("R-TOOL", "GLOBAL", "ALL", null, null)));

        CheckDtos.Response response = service.check(request(action, null, Map.of("org_id", "OU-RES")));

        assertEquals("ALLOW", response.decision(), response.reason());
        assertEquals("ALL", response.rowFilters().get(0).op());
        verify(mapper).selectGrantsByAssignment(TENANT, PARTY, ASG, action, NOW, NOW);
    }

    @Test
    @DisplayName("#17 新动作 report:query：未授权时 DENY 且 reason 指名该动作（不报未知动作）")
    void case17NewActionReportQuery() {
        String action = "report:query";
        stubGrants(); // 该动作没有任何授权

        CheckDtos.Response response = service.check(request(action, null, Map.of("org_id", "OU-RES")));

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("NO_GRANT_IN_DIMENSION:"), response.reason());
        assertTrue(response.reason().contains(action), "reason 应能看出是哪个动作没有授权");
    }

    // ========================= 18–19 visible-orgs =========================

    @Test
    @DisplayName("#18 visible-orgs + as_of：返回拆分前的旧部门，valid 轴收到 as_of、认知轴收到 now")
    void case18VisibleOrgsAsOfHistorical() {
        stubVisibleOrgs();

        VisibleOrgsService.Result result = visibleOrgs.visible(PARTY, ACTION, "ADMIN", BEFORE);

        assertEquals(List.of("OU-OLD-DEPT"), result.orgUnitIds());
        assertEquals(1, result.count());
        assertEquals("SCOPED", result.reason());
        verify(mapper).selectGrants(TENANT, PARTY, ACTION, BEFORE, NOW);
        verify(mapper).selectOrgPath(TENANT, VIEW, "OU-DEPT", BEFORE, NOW);
        verify(mapper).selectSubtreeOrgIds(TENANT, VIEW, "ROOT.OLD", BEFORE, NOW);
    }

    @Test
    @DisplayName("#19 visible-orgs 带/不带 as_of：结果差异符合预期（旧部门 vs 今天的新部门）")
    void case19VisibleOrgsAsOfDiffers() {
        stubVisibleOrgs();

        VisibleOrgsService.Result historical = visibleOrgs.visible(PARTY, ACTION, "ADMIN", BEFORE);
        VisibleOrgsService.Result today = visibleOrgs.visible(PARTY, ACTION, "ADMIN");

        assertNotEquals(historical.orgUnitIds(), today.orgUnitIds(),
                "拆分前后可见范围必须不同，否则 as_of 实际上没有生效");
        assertEquals(List.of("OU-OLD-DEPT"), historical.orgUnitIds());
        assertEquals(List.of("OU-TODAY"), today.orgUnitIds());
    }

    // ============================== 20 MCP ==============================

    @Test
    @DisplayName("#20 MCP 工具转调：structuredContent 与 HTTP data 逐字同构")
    void case20McpToolMirrorsHttpData() throws Exception {
        stubGrants(grant("R-ADMIN", "GLOBAL", "ALL", null, null));
        CheckDtos.Response response = service.check(request("tool:call", BEFORE, Map.of("org_id", "OU-RES")));

        // 用真实的 ApiResponse + 真实 DTO 序列化出"HTTP 会返回的那段 JSON"
        String httpEnvelope = WIRE.writeValueAsString(ApiResponse.ok(response));
        JsonNode httpData = WIRE.readTree(httpEnvelope).path("data");

        AuthzClient stub = new AuthzClient() {
            @Override
            public Response get(String pathAndQuery) {
                return new Response(200, httpEnvelope);
            }

            @Override
            public Response post(String path, String jsonBody) {
                return new Response(200, httpEnvelope);
            }
        };
        AuthzTools tools = new AuthzTools(stub);

        JsonNode args = WIRE.readTree("""
                {"party_id":"P-AI0","action":"tool:call",
                 "resource":{"type":"order","id":"O-1","context_attributes":{"org_id":"OU-RES"}},
                 "as_of":"2026-11-04T02:00:00Z"}
                """);
        JsonNode result = tools.call(AuthzTools.CHECK, args);

        assertEquals(false, result.path("isError").asBoolean());
        assertEquals(httpData, result.path("structuredContent"),
                "MCP 的 structuredContent 必须与 HTTP 的 data 逐字相同（不含任何适配层自造字段）");
        assertEquals("ALLOW", result.path("structuredContent").path("decision").asText());
    }

    // ====================== 补充：早期版本 新增的显式拒绝 ======================

    // ============ 早期版本 的"agent 字段一律拒绝"在Agent 能力 已被真解析取代 ============
    // 下面三条随Agent 能力 更新语义：仍然只断言"请求形状"，判定链路由 AgentDelegationTest 覆盖。

    @Test
    @DisplayName("补充 A：agent_id 有、on_behalf_of 缺 → 400 TS-COM-9001 + reason=MISSING_ON_BEHALF_OF")
    void supplementalAgentWithoutOnBehalfOfRejected() {
        CheckDtos.Request request = new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(PARTY, ASG, "AGENT-1", null),
                null, ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-RES")),
                new CheckDtos.Context(null, null, null));

        BizException ex = assertThrows(BizException.class, () -> service.check(request));

        assertEquals("TS-COM-9001", ex.getCode());
        assertEquals(400, ex.getHttpStatus());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) ex.getData();
        assertEquals("MISSING_ON_BEHALF_OF", data.get("reason"));
        // 请求缺陷不产生判定：一旦拒绝，就不能再去查授权事实
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.never())
                .selectGrantsByAssignment(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("补充 B：on_behalf_of 有、agent_id 缺 → 400 ON_BEHALF_OF_WITHOUT_AGENT_ID（不静默忽略）")
    void supplementalOnBehalfOfWithoutAgentRejected() {
        CheckDtos.Request request = new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(PARTY, null, null, "P-DELEGATOR"),
                null, ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-RES")),
                new CheckDtos.Context(null, null, null));

        BizException ex = assertThrows(BizException.class, () -> service.check(request));

        assertEquals("TS-COM-9001", ex.getCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) ex.getData();
        assertEquals("ON_BEHALF_OF_WITHOUT_AGENT_ID", data.get("reason"));
        assertEquals(List.of("subject.agent_id"), data.get("missing_fields"));
    }

    @Test
    @DisplayName("补充 C：agent 字段走 batch 也整批 400（不做部分成功）")
    void supplementalBatchRejectsIncompleteAgentSubject() {
        CheckDtos.BatchRequest batch = new CheckDtos.BatchRequest(List.of(
                new CheckDtos.Request(TENANT, new CheckDtos.Subject(PARTY, null, "AGENT-1", null),
                        null, ACTION,
                        new CheckDtos.Resource("order", "O-1", Map.of("org_id", "OU-RES")),
                        new CheckDtos.Context(null, null, null))));

        BizException ex = assertThrows(BizException.class, () -> service.batchCheck(batch));
        assertEquals("TS-COM-9001", ex.getCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) ex.getData();
        assertEquals("MISSING_ON_BEHALF_OF", data.get("reason"));
    }

    // ============================== 夹具 ==============================

    private static AssignmentSnapshotRow assignment() {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId(ASG);
        row.setPartyId(PARTY);
        row.setOrgUnitId("OU-SUBJ");
        row.setVersionNo(1);
        return row;
    }

    private void stubGrants(AuthzGrantRow... grants) {
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq(ASG), any(), any(), any()))
                .thenReturn(List.of(grants));
    }

    private static AuthzGrantRow grant(String roleCode, String scopeType, String ruleType,
                                       String ruleValue, String viewId) {
        AuthzGrantRow grant = new AuthzGrantRow();
        grant.setRoleAssignmentId("RA-" + roleCode);
        grant.setRoleCode(roleCode);
        grant.setScopeType(scopeType);
        grant.setScopeRuleType(ruleType);
        grant.setScopeRuleValue(ruleValue);
        grant.setViewId(viewId);
        return grant;
    }

    private static CheckDtos.Request request(String action, Instant asOf, Map<String, String> attrs) {
        // 不显式指定 acting_assignment_id：让服务按 as_of 解析唯一有效任职
        // （显式指定会走 selectAssignmentHistory 分支，与本文件要验证的判定无关）。
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(PARTY, null),
                null,
                action,
                new CheckDtos.Resource("order", "O-1", attrs),
                new CheckDtos.Context(asOf, null, null));
    }

    /**
     * visible-orgs 夹具：模拟一次"部门拆分"。
     *
     * <p>as_of=拆分前：策略指向的 OU-DEPT 挂在 {@code ROOT.OLD} 下，子树只有旧部门；
     * 今天（不传 as_of）：同一个策略点挂在 {@code ROOT.TODAY} 下，子树是今天的新部门。
     * 两条路径都按 (valid, transaction) 两轴精确打桩，从而能验证"哪条轴拿到了哪个值"。
     */
    private void stubVisibleOrgs() {
        when(mapper.selectViewId(TENANT, "ADMIN")).thenReturn(VIEW);
        when(mapper.selectGrants(TENANT, PARTY, ACTION, NOW, NOW))
                .thenReturn(List.of(grant("R-ORG", "ORG", "ORG_TREE",
                        "{\"org_unit_id\":\"OU-DEPT\"}", VIEW)));
        when(mapper.selectGrants(TENANT, PARTY, ACTION, BEFORE, NOW))
                .thenReturn(List.of(grant("R-ORG", "ORG", "ORG_TREE",
                        "{\"org_unit_id\":\"OU-DEPT\"}", VIEW)));
        when(mapper.selectOrgPath(TENANT, VIEW, "OU-DEPT", BEFORE, NOW)).thenReturn("ROOT.OLD");
        when(mapper.selectOrgPath(TENANT, VIEW, "OU-DEPT", NOW, NOW)).thenReturn("ROOT.TODAY");
        when(mapper.selectSubtreeOrgIds(TENANT, VIEW, "ROOT.OLD", BEFORE, NOW))
                .thenReturn(List.of("OU-OLD-DEPT"));
        when(mapper.selectSubtreeOrgIds(TENANT, VIEW, "ROOT.TODAY", NOW, NOW))
                .thenReturn(List.of("OU-TODAY"));
    }

    /** 取字段名并<b>按字典序</b>返回：断言的是"键集"，不该受 record 组件声明顺序影响。 */
    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        Iterator<String> it = node.fieldNames();
        while (it.hasNext()) {
            names.add(it.next());
        }
        names.sort(String::compareTo);
        return names;
    }
}
