package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.orgauth.authz.infra.ScopeDimensionRow;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * v1.2 B1「口径投影」契约级回归（{@code platform/test/authz-golden-cases-v3.json}）。
 *
 * <p><b>与 v2 的分工</b>：v2 锁"请求以哪个任职、哪个维度判"；本类锁"多维度/多集合下
 * 范围到底怎么合成"——同一维度内取并，跨维度只投影。回放方式与 v2 相同：读 JSON fixture
 * + mock mapper，不建库、不改产品代码。</p>
 *
 * <p><b>关键断言不是"总数"而是"实际范围值"</b>：{@code row_filters} 按
 * {@code field|op|value} 集合精确比对；跨维度用例再额外断言另一维度的每个范围值
 * 都不得出现在本维度结果里（{@code forbidden_filter_values}），并核对
 * {@code collection_scope} 里的集合 id@version 也只属于声明维度。</p>
 *
 * <p>字段名保持 snake_case：fixture 与 wire 一致，避免文档/测试双写漂移。</p>
 */
class AuthorizationGoldenCasesV3Test {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper SERVICE_JSON =
            new ObjectMapper().registerModule(new JavaTimeModule());
    private static final Instant NOW = Instant.parse("2026-11-16T03:00:00Z");
    private static final JsonNode ROOT = loadRoot();
    private static final JsonNode FIXTURE = ROOT.path("fixture");

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    static Stream<Arguments> cases() {
        List<Arguments> args = new ArrayList<>();
        for (JsonNode testCase : ROOT.path("cases")) {
            args.add(Arguments.of(testCase.path("case_id").asText(), testCase));
        }
        return args.stream();
    }

    @ParameterizedTest(name = "{0}")
    @DisplayName("v1.2 B1：同维度取并、跨维度投影、1007/1008 与运行期边界缺失")
    @MethodSource("cases")
    void matchesContractV3(String caseId, JsonNode testCase) {
        TenantContext.set(requiredText(testCase, "tenant_id"));
        try {
            JsonNode expected = testCase.path("expected");
            CheckDtos.Request request = toRequest(testCase);
            AuthorizationAppService service = newService(testCase);

            if (expected.hasNonNull("error_code")) {
                BizException error = assertThrows(BizException.class, () -> service.check(request),
                        caseId + " 期望抛业务异常（解析失败绝不能继续判定）");
                assertEquals(expected.path("error_code").asText(), error.getCode(),
                        caseId + " 错误码");
                assertEquals(expected.path("http_status").asInt(), error.getHttpStatus(),
                        caseId + " HTTP 状态");
                assertErrorData(caseId, expected.path("data"), error.getData());
                return;
            }

            CheckDtos.Response response = service.check(request);
            assertEquals(expected.path("decision").asText(), response.decision(),
                    caseId + " decision");
            // 回显的是实际生效维度（本次声明维度），不是请求原文的兜底。
            assertEquals(requiredText(expected, "dimension"), response.dimension(),
                    caseId + " dimension 回显");
            assertEquals(requiredText(expected, "decision_path"), response.decisionPath(),
                    caseId + " decision_path");
            if (expected.hasNonNull("reason_prefix")) {
                assertNotNull(response.reason(), caseId + " reason 不能为空");
                String prefix = expected.path("reason_prefix").asText();
                assertTrue(response.reason().startsWith(prefix),
                        caseId + " reason 应以 " + prefix + " 开头，实际=" + response.reason());
            }

            JsonNode subjectContext = expected.path("subject_context");
            assertNotNull(response.subjectContext(), caseId + " 200 必须回带 subject_context");
            assertEquals(requiredText(subjectContext, "assignment_id"),
                    response.subjectContext().assignmentId(), caseId + " subject_context.assignment_id");
            assertEquals(requiredText(subjectContext, "legal_entity_id"),
                    response.subjectContext().legalEntityId(), caseId + " subject_context.legal_entity_id");
            assertEquals(requiredText(subjectContext, "org_unit_id"),
                    response.subjectContext().orgUnitId(), caseId + " subject_context.org_unit_id");

            assertRowFilters(caseId, expected.path("row_filters"), response);
            assertForbiddenValues(caseId, expected.path("forbidden_filter_values"), response);

            if (expected.has("collection_scope")) {
                assertCollectionScope(caseId, expected.path("collection_scope"), response);
            } else {
                assertNull(response.collectionScope(),
                        caseId + " 未命中 COLLECTION 策略时不应产生集合计数");
            }
        } finally {
            TenantContext.clear();
        }
    }

    @Test
    @DisplayName("关键反例：A 与 B 各有不同范围，A 的结果不含 B 的任何范围值")
    void crossDimensionProjectionNeverLeaksOtherDimensionRanges() {
        CheckDtos.Response a = replay(caseById("TS-AUTHZ-V3-003"));
        CheckDtos.Response b = replay(caseById("TS-AUTHZ-V3-004"));

        assertEquals("DIM_A", a.dimension(), "A 请求只回带 A");
        assertEquals("DIM_B", b.dimension(), "B 请求只回带 B");

        Set<String> aRanges = rowFilterKeys(a.rowFilters());
        Set<String> bRanges = rowFilterKeys(b.rowFilters());
        assertEquals(Set.of("org_id|COLLECTION|COL-A-1@3",
                        "org_path|UNDER|OU-GROUP.OU-A-EAST"),
                aRanges, "DIM_A 的结果只能由 A 自己的范围组成");
        assertEquals(Set.of("org_id|COLLECTION|COL-B-1@7",
                        "org_path|UNDER|OU-GROUP.OU-B"),
                bRanges, "DIM_B 的结果只能由 B 自己的范围组成");
        assertTrue(Collections.disjoint(aRanges, bRanges),
                "跨维度投影：A 与 B 的实际范围值必须互不相交，A=" + aRanges + ", B=" + bRanges);

        // 集合计数同样按维度裁剪：A 的 collection_scope 不得出现 B 的集合。
        assertNotNull(a.collectionScope(), "A 命中集合，必须回带集合计数");
        Set<String> aCollectionIds = a.collectionScope().collections().stream()
                .map(ref -> ref.collectionId() + "@" + ref.collectionVersion())
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        assertEquals(Set.of("COL-A-1@3"), aCollectionIds, "A 的集合计数只包含 A 的集合");
        assertTrue(a.collectionScope().collections().stream()
                        .noneMatch(ref -> "COL-B-1".equals(ref.collectionId())),
                "A 的 collection_scope 绝不能混入 B 的集合");
    }

    @Test
    @DisplayName("关键反例：B 的 GLOBAL ALL 不得让声明 DIM_A 的请求变宽")
    void otherDimensionGlobalAllDoesNotWidenDeclaredDimension() {
        CheckDtos.Response response = replay(caseById("TS-AUTHZ-V3-009"));

        assertEquals("DENY", response.decision(), "A 内没有授权就是 DENY，不能借 B 的 ALL 取宽");
        assertEquals("DIM_A", response.dimension(), "dimension 仍回显声明维度 A");
        assertTrue(response.reason().startsWith("NO_GRANT_IN_DIMENSION"),
                "A 只看到 A 的授权，实际 reason=" + response.reason());
        assertTrue(response.rowFilters().isEmpty(), "DENY 不得携带 B 的任何范围");
    }

    // ------------------------------------------------------------------
    // 服务/桩
    // ------------------------------------------------------------------

    private static AuthorizationAppService newService(JsonNode testCase) {
        JsonNode resolution = testCase.path("resolution");
        AuthzSessionMapper sessionMapper = mock(AuthzSessionMapper.class);

        lenient().when(sessionMapper.selectValidAssignments(anyString(), anyString(), any(), any()))
                .thenAnswer(invocation -> assignmentRows(resolution.path("valid_assignments")));

        JsonNode history = resolution.path("assignment_history");
        history.fields().forEachRemaining(entry ->
                lenient().when(sessionMapper.selectAssignmentHistory(anyString(), eq(entry.getKey())))
                        .thenReturn(assignmentRows(entry.getValue())));

        lenient().when(sessionMapper.selectDimensions(anyString()))
                .thenReturn(dimensionRows(resolution.path("dimensions")));

        IsolationMapper isolationMapper = mock(IsolationMapper.class);
        IsolationTestSupport.stubSameUnit(isolationMapper, "IU-GOLDEN");
        lenient().when(isolationMapper.selectTenantIsolationUnitCount(anyString())).thenReturn(1);

        return AuthorizationAppServiceTestFactory.create(
                new FixtureQueryMapper(testCase),
                ClockProvider.fixed(NOW),
                SERVICE_JSON,
                mock(AuthzDecisionLogMapper.class),
                new IdGenerator(ClockProvider.fixed(NOW), 0, 0),
                mock(ResourceOwnershipMapper.class),
                mock(ExplicitDenyMapper.class),
                new SessionResolutionService(sessionMapper),
                isolationMapper,
                mock(AuditTrail.class),
                fixtureCollectionMapper());
    }

    /** 集合热路径只做点查 + 计数；fixture 声明两者，避免测试自己实现集合语义。 */
    private static CollectionMapper fixtureCollectionMapper() {
        CollectionMapper mapper = mock(CollectionMapper.class);
        lenient().when(mapper.selectCollectionForCheck(anyString(), anyString()))
                .thenAnswer(invocation -> collectionRow((String) invocation.getArgument(1)));
        lenient().when(mapper.sumVisibleUnitCounts(anyString(), anyString(), anyInt(), any(), any()))
                .thenAnswer(invocation -> visibleCount((String) invocation.getArgument(1)));
        return mapper;
    }

    private static CollectionRow collectionRow(String collectionId) {
        JsonNode node = FIXTURE.path("collections").path(collectionId);
        if (node.isMissingNode()) {
            return null;
        }
        CollectionRow row = new CollectionRow();
        row.setCollectionId(collectionId);
        row.setCollectionCode(collectionId);
        row.setCollectionName(collectionId);
        row.setCurrentVersion(node.path("current_version").asInt());
        row.setMemberCount(node.path("member_count").asInt());
        row.setActive(node.path("is_active").asBoolean(false));
        return row;
    }

    private static int visibleCount(String collectionId) {
        JsonNode node = FIXTURE.path("collections").path(collectionId);
        if (node.isMissingNode()) {
            throw new IllegalArgumentException("fixture.collections 缺少 " + collectionId);
        }
        return node.path("visible_count").asInt();
    }

    private static List<AssignmentSnapshotRow> assignmentRows(JsonNode assignmentIds) {
        List<AssignmentSnapshotRow> rows = new ArrayList<>();
        for (JsonNode assignmentId : assignmentIds) {
            String id = assignmentId.asText();
            JsonNode node = FIXTURE.path("assignments").path(id);
            if (node.isMissingNode()) {
                throw new IllegalArgumentException("fixture.assignments 缺少 " + id);
            }
            AssignmentSnapshotRow row = new AssignmentSnapshotRow();
            row.setAssignmentId(id);
            row.setPartyId(textOrNull(node, "party_id"));
            row.setLegalEntityId(textOrNull(node, "legal_entity_id"));
            row.setOrgUnitId(textOrNull(node, "org_unit_id"));
            row.setVersionNo(node.path("version_no").asInt(1));
            row.setValidFrom(instantOrNull(node, "valid_from"));
            row.setValidTo(instantOrNull(node, "valid_to"));
            row.setTransactionFrom(instantOrNull(node, "transaction_from"));
            row.setTransactionTo(instantOrNull(node, "transaction_to"));
            rows.add(row);
        }
        return rows;
    }

    private static List<ScopeDimensionRow> dimensionRows(JsonNode dimensionCodes) {
        List<ScopeDimensionRow> rows = new ArrayList<>();
        for (JsonNode dimensionCode : dimensionCodes) {
            String code = dimensionCode.asText();
            JsonNode node = FIXTURE.path("dimensions").path(code);
            if (node.isMissingNode()) {
                throw new IllegalArgumentException("fixture.dimensions 缺少 " + code);
            }
            ScopeDimensionRow row = new ScopeDimensionRow();
            row.setDimensionCode(code);
            row.setViewId(textOrNull(node, "view_id"));
            row.setActive(node.path("is_active").asBoolean(false));
            rows.add(row);
        }
        return rows;
    }

    private static CheckDtos.Request toRequest(JsonNode testCase) {
        String tenantId = requiredText(testCase, "tenant_id");
        JsonNode subject = testCase.path("subject");
        JsonNode resource = testCase.path("resource");
        Map<String, String> attributes = new LinkedHashMap<>();
        resource.path("context_attributes").fields()
                .forEachRemaining(entry -> attributes.put(entry.getKey(), entry.getValue().asText()));
        JsonNode context = testCase.path("context");
        return new CheckDtos.Request(
                tenantId,
                new CheckDtos.Subject(requiredText(subject, "party_id"),
                        textOrNull(subject, "acting_assignment_id")),
                null,
                requiredText(testCase, "action"),
                new CheckDtos.Resource(requiredText(resource, "type"), requiredText(resource, "id"),
                        attributes),
                new CheckDtos.Context(instantOrNull(context, "as_of"),
                        instantOrNull(context, "as_known_at"),
                        textOrNull(context, "dimension")));
    }

    /** 只实现解析/判定路径用到的查询；测试不建库。 */
    private static final class FixtureQueryMapper implements AuthzQueryMapper {

        private final List<AuthzGrantRow> grants;

        FixtureQueryMapper(JsonNode testCase) {
            this.grants = buildGrants(testCase.path("resolution").path("grants"));
        }

        @Override
        public List<AuthzGrantRow> selectGrants(String tenantId, String partyId,
                                                String permissionCode, Instant asOf,
                                                Instant asKnownAt) {
            // 契约 v2.0 §4-S1：按人取授权 == 多任职并集，是 v2 明令取消的语义。
            throw new AssertionError(
                    "契约 v2.0 §4-S1：/check 不得调用 selectGrants（禁止多任职并集）");
        }

        @Override
        public List<AuthzGrantRow> selectGrantsIncludingPositions(String tenantId, String partyId,
                                                     String permissionCode, java.time.Instant asOf,
                                                     java.time.Instant asKnownAt) {
            return selectGrants(tenantId, partyId, permissionCode, asOf, asKnownAt);
        }

        @Override
        public List<String> selectCollectionOrgIds(String tenantId, String collectionId) {
            return List.of();
        }

        public List<AuthzGrantRow> selectGrantsByAssignment(String tenantId, String partyId,
                                                            String assignmentId, String permissionCode,
                                                            Instant asOf, Instant asKnownAt) {
            // 关键：这里返回 fixture 声明的"全部授权行"（可能同时含 A/B 两个维度）。
            // 产品代码必须用 restrictToDimension() 裁剪；测试断言裁剪后的实际范围。
            return grants;
        }

        /** ADR-019：黄金用例的会话任职不带 position_id，岗位源不应被调用。 */
        @Override
        public List<AuthzGrantRow> selectPositionGrantsByAssignment(
                String tenantId, String partyId, String assignmentId, String positionId,
                String permissionCode, Instant asOf, Instant asKnownAt) {
            return List.of();
        }

        @Override
        public String selectOrgPath(String tenantId, String viewId, String orgUnitId,
                                    Instant asOf, Instant asKnownAt) {
            if (viewId == null || viewId.isBlank()) {
                return null;
            }
            JsonNode view = FIXTURE.path("org_paths").path(viewId);
            if (view.isMissingNode() || view.isNull()) {
                return null;
            }
            JsonNode path = view.path(orgUnitId);
            return path.isMissingNode() || path.isNull() ? null : path.asText();
        }

        @Override
        public String selectViewId(String tenantId, String viewCode) {
            return null;
        }

        @Override
        public List<String> selectSubtreeOrgIds(String tenantId, String viewId, String path,
                                                Instant asOf, Instant asKnownAt) {
            return List.of();
        }

        @Override
        public List<Map<String, Object>> selectOrgEdges(String tenantId, String viewId,
                                                        Instant asOf, Instant asKnownAt) {
            return List.of();
        }

        @Override
        public List<String> selectAllOrgIds(String tenantId, String viewId,
                                            Instant asOf, Instant asKnownAt) {
            return List.of();
        }

        @Override
        public Integer selectPolicyVersion(String tenantId) {
            return 7;
        }
    }

    private static List<AuthzGrantRow> buildGrants(JsonNode grantIds) {
        List<AuthzGrantRow> rows = new ArrayList<>();
        for (JsonNode grantId : grantIds) {
            String id = grantId.asText();
            JsonNode node = FIXTURE.path("grants").path(id);
            if (node.isMissingNode()) {
                throw new IllegalArgumentException("fixture.grants 缺少 " + id);
            }
            AuthzGrantRow row = new AuthzGrantRow();
            row.setRoleCode(textOrNull(node, "role_code"));
            row.setScopeType(textOrNull(node, "scope_type"));
            row.setScopeRuleType(textOrNull(node, "scope_rule_type"));
            JsonNode ruleValue = node.get("scope_rule_value");
            row.setScopeRuleValue(ruleValue == null || ruleValue.isNull()
                    ? null : ruleValue.toString());
            row.setViewId(textOrNull(node, "view_id"));
            rows.add(row);
        }
        return rows;
    }

    private static CheckDtos.Response replay(JsonNode testCase) {
        TenantContext.set(requiredText(testCase, "tenant_id"));
        try {
            return newService(testCase).check(toRequest(testCase));
        } finally {
            TenantContext.clear();
        }
    }

    private static JsonNode caseById(String caseId) {
        for (JsonNode testCase : ROOT.path("cases")) {
            if (caseId.equals(testCase.path("case_id").asText())) {
                return testCase;
            }
        }
        throw new IllegalStateException("fixture 缺少 case_id=" + caseId);
    }

    // ------------------------------------------------------------------
    // 断言/解析辅助
    // ------------------------------------------------------------------

    private static void assertRowFilters(String caseId, JsonNode expectedFilters,
                                         CheckDtos.Response response) {
        Set<String> expectedKeys = new LinkedHashSet<>();
        expectedFilters.forEach(node -> expectedKeys.add(filterKey(
                node.path("field").asText(),
                node.path("op").asText(),
                textOrNull(node, "value"))));
        Set<String> actualKeys = rowFilterKeys(response.rowFilters());
        assertEquals(expectedKeys, actualKeys,
                caseId + " row_filters 必须按 field|op|value 精确匹配（范围值直接比对，不锁顺序）");
    }

    private static void assertForbiddenValues(String caseId, JsonNode forbiddenValues,
                                              CheckDtos.Response response) {
        List<String> actualValues = new ArrayList<>();
        if (response.rowFilters() != null) {
            for (CheckDtos.RowFilter filter : response.rowFilters()) {
                if (filter.value() != null) {
                    actualValues.add(filter.value());
                }
            }
        }
        for (JsonNode forbidden : forbiddenValues) {
            String value = forbidden.asText();
            assertTrue(!actualValues.contains(value),
                    caseId + " 结果混入了另一维度的范围值 " + value + "，实际=" + actualValues);
        }
    }

    private static void assertCollectionScope(String caseId, JsonNode expected,
                                              CheckDtos.Response response) {
        assertNotNull(response.collectionScope(), caseId + " 命中集合必须回带 collection_scope");
        assertEquals(expected.path("reported_count").asInt(),
                response.collectionScope().reportedCount(), caseId + " collection_scope.reported_count");
        assertEquals(expected.path("visible_count").asInt(),
                response.collectionScope().visibleCount(), caseId + " collection_scope.visible_count");
        assertEquals(expected.path("filtered_out_count").asInt(),
                response.collectionScope().filteredOutCount(),
                caseId + " collection_scope.filtered_out_count");

        Set<String> expectedIds = new LinkedHashSet<>();
        expected.path("collection_ids").forEach(node -> expectedIds.add(node.asText()));
        Set<String> actualIds = new LinkedHashSet<>();
        for (CheckDtos.CollectionRef ref : response.collectionScope().collections()) {
            actualIds.add(ref.collectionId() + "@" + ref.collectionVersion());
        }
        assertEquals(expectedIds, actualIds, caseId + " collection_scope 只能包含本维度的集合");
    }

    private static Set<String> rowFilterKeys(List<CheckDtos.RowFilter> filters) {
        Set<String> keys = new LinkedHashSet<>();
        if (filters != null) {
            for (CheckDtos.RowFilter filter : filters) {
                keys.add(filterKey(filter.field(), filter.op(), filter.value()));
            }
        }
        return keys;
    }

    private static String filterKey(String field, String op, String value) {
        return field + "|" + op + "|" + (value == null ? "<null>" : value);
    }

    private static void assertErrorData(String caseId, JsonNode expectedData, Object actualData) {
        if (expectedData.isMissingNode() || expectedData.isNull()) {
            return;
        }
        assertNotNull(actualData, caseId + " 4xx 必须带 data，供调用方决定下一步");
        Map<?, ?> data = (Map<?, ?>) actualData;
        expectedData.fields().forEachRemaining(entry -> {
            String field = entry.getKey();
            JsonNode expectedValue = entry.getValue();
            Object actualValue = data.get(field);
            if (expectedValue.isArray()) {
                List<String> expectedList = new ArrayList<>();
                expectedValue.forEach(node -> expectedList.add(node.asText()));
                assertEquals(expectedList, actualValue, caseId + " data." + field);
            } else if (expectedValue.isNumber()) {
                assertNotNull(actualValue, caseId + " data." + field);
                assertEquals(expectedValue.asInt(), ((Number) actualValue).intValue(),
                        caseId + " data." + field);
            } else {
                assertEquals(expectedValue.asText(), actualValue, caseId + " data." + field);
            }
        });
    }

    private static Instant instantOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : Instant.parse(value.asText() + "T00:00:00Z");
    }

    private static String requiredText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || value.asText().isBlank()) {
            throw new IllegalArgumentException(
                    "fixture 缺字段 " + field + "（case=" + node.path("case_id").asText() + "）");
        }
        return value.asText();
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static JsonNode loadRoot() {
        Path path = locateFixture();
        try {
            return JSON.readTree(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("无法读取 v3 回归用例：" + path, e);
        }
    }

    private static Path locateFixture() {
        String override = System.getProperty("orgauth.authz.golden.cases.v3");
        if (override != null && !override.isBlank()) {
            Path path = Paths.get(override).toAbsolutePath();
            if (Files.isRegularFile(path)) {
                return path;
            }
            throw new IllegalStateException("orgauth.authz.golden.cases.v3 指向的文件不存在：" + path);
        }
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 8 && dir != null; depth++) {
            for (String relative : List.of("platform/test/authz-golden-cases-v3.json",
                    "test/authz-golden-cases-v3.json")) {
                Path candidate = dir.resolve(relative);
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到 platform/test/authz-golden-cases-v3.json（user.dir="
                + System.getProperty("user.dir") + "）");
    }
}
