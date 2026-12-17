package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * 契约 v2.0 回归回放（{@code platform/test/authz-golden-cases-v2.json}）。
 *
 * <p><b>与 {@link AuthorizationGoldenCasesTest} 的分工</b>：那个类锁"授权事实 → decision /
 * row_filters"，本类锁"请求 → 以哪个任职、哪个维度判"（契约 v2.0 §2/§3）以及响应举证字段
 * （§5）。v1 的黄金集只喂固定的一条任职，因此 0/1/≥2 任职与维度解析在契约层从未被锁定；
 * 本类用同一套"读 JSON fixture + mock mapper"的方式补齐，不建库、不改产品代码。</p>
 *
 * <p><b>每条 case 的断言</b>：
 * <ol>
 *   <li>4xx：{@link BizException} 的错误码、HTTP 状态、{@code data}（resolution / 候选 / 维度列表）；</li>
 *   <li>200：{@code decision} + {@code reason} 前缀；</li>
 *   <li>200 恒有：{@code subject_context}（三字段）、{@code dimension}、{@code decision_path}
 *       —— 这三个字段缺失时调用方无法区分"没权限"与"问错了任职/维度"（契约 §5）。</li>
 * </ol>
 *
 * <p><b>fixture 字段为什么是 snake_case</b>：与 wire 一致，避免"文档 snake_case、测试
 * camelCase"的双写漂移；{@code resolution.*} 只是 mock 的驱动数据，同样保持 snake_case。</p>
 */
class AuthorizationGoldenCasesV2Test {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper SERVICE_JSON =
            new ObjectMapper().registerModule(new JavaTimeModule());
    private static final Instant NOW = Instant.parse("2026-11-12T03:00:00Z");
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
    @DisplayName("契约 v2 回归：任职/维度解析、错误码与响应举证字段")
    @MethodSource("cases")
    void matchesContractV2(String caseId, JsonNode testCase) {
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
            if (expected.hasNonNull("reason_prefix")) {
                assertNotNull(response.reason(), caseId + " reason 不能为空");
                String prefix = expected.path("reason_prefix").asText();
                assertTrue(response.reason().startsWith(prefix),
                        caseId + " reason 应以 " + prefix + " 开头，实际=" + response.reason());
            }

            // 契约 v2.0 §5：200（含 DENY）恒有 subject_context + dimension + decision_path。
            JsonNode subjectContext = expected.path("subject_context");
            assertNotNull(response.subjectContext(), caseId + " 200 必须回带 subject_context");
            assertEquals(requiredText(subjectContext, "assignment_id"),
                    response.subjectContext().assignmentId(), caseId + " subject_context.assignment_id");
            assertEquals(requiredText(subjectContext, "legal_entity_id"),
                    response.subjectContext().legalEntityId(), caseId + " subject_context.legal_entity_id");
            assertEquals(requiredText(subjectContext, "org_unit_id"),
                    response.subjectContext().orgUnitId(), caseId + " subject_context.org_unit_id");
            // 回显的是"实际生效值"（含 0 维 default / N=1 回落），不是请求原值。
            assertEquals(requiredText(expected, "dimension"), response.dimension(),
                    caseId + " dimension 必须回带实际生效维度");
            assertEquals(requiredText(expected, "decision_path"), response.decisionPath(),
                    caseId + " decision_path 必须回带");
        } finally {
            TenantContext.clear();
        }
    }

    @Test
    @DisplayName("跨维度不取宽：同一主体 D1=ALLOW、D2=DENY，响应只回带声明维度")
    void crossDimensionNeverWidens() {
        CheckDtos.Response d1 = replay(caseById("TS-AUTHZ-V2-018"));
        CheckDtos.Response d2 = replay(caseById("TS-AUTHZ-V2-019"));

        assertEquals("D1", d1.dimension(), "D1 请求只回带 D1");
        assertEquals("D2", d2.dimension(), "D2 请求只回带 D2");
        assertEquals("ALLOW", d1.decision(), "D1 视图内的 ALL 只属于 D1");
        assertEquals("DENY", d2.decision(), "D1 的 ALL 不得让 D2 变宽");
        assertTrue(d2.reason().startsWith("ORG_TREE_UNRESOLVED"),
                "D2 只应看到自己的 ORG_TREE 行，实际 reason=" + d2.reason());
        assertTrue(d2.rowFilters().isEmpty(), "D2 不得返回 D1 的行过滤");
        assertEquals("ASG-PRIMARY", d2.subjectContext().assignmentId(),
                "跨维度用例必须仍以同一任职判定");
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
                mock(com.orgauth.authz.infra.CollectionMapper.class));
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

    /** 只实现解析/判定路径用到的查询；跨维度用例需要 selectOrgPath 返回 null 来驱动 DENY。 */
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

    // ------------------------------------------------------------------
    // 断言/解析辅助
    // ------------------------------------------------------------------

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
            throw new IllegalStateException("无法读取 v2 回归用例：" + path, e);
        }
    }

    private static Path locateFixture() {
        String override = System.getProperty("orgauth.authz.golden.cases.v2");
        if (override != null && !override.isBlank()) {
            Path path = Paths.get(override).toAbsolutePath();
            if (Files.isRegularFile(path)) {
                return path;
            }
            throw new IllegalStateException("orgauth.authz.golden.cases.v2 指向的文件不存在：" + path);
        }
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 8 && dir != null; depth++) {
            for (String relative : List.of("platform/test/authz-golden-cases-v2.json",
                    "test/authz-golden-cases-v2.json")) {
                Path candidate = dir.resolve(relative);
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到 platform/test/authz-golden-cases-v2.json（user.dir="
                + System.getProperty("user.dir") + "）");
    }
}
