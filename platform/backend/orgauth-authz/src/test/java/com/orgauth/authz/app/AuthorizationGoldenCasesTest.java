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
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 权限黄金用例回放（{@code platform/test/authz-golden-cases.json}，v2.0）。
 *
 * <p><b>为什么用 mock mapper 而不是建库回放</b>：黄金集会随 fixture 演进，但建库回放要维护
 * 一整套 DDL + 种子数据，改一条用例的成本远高于收益；而且这里的被测对象是
 * {@link AuthorizationAppService} 的判定/拒绝分支，不是 SQL 本身（SQL 由 IT 覆盖）。</p>
 *
 * <p><b>用什么驱动 mapper</b>：每条用例用 {@code effective_role_ids} 声明"该 as_of/as_known_at
 * 下 SQL 会返回哪些角色的授权行"，测试再按 fixture 的 {@code roles} / {@code scope_policies}
 * 展开成 {@link AuthzGrantRow}。时态过滤不在测试里重算——否则就是拿测试实现去验证测试实现。</p>
 *
 * <p><b>断言范围</b>：{@code decision} + {@code reason} 前缀（代码的 reason 是
 * {@code CODE: message} 形态，前缀就是码）；用例给了 {@code row_filters} 时按
 * (field, op, value) 集合断言（代码不排序，不能断言顺序）。{@code http_status >= 400}
 * （或显式给了 {@code expected.error_code}）时断言抛 {@link BizException}，并核对
 * <b>具体错误码与 HTTP 状态</b>——4xx 是请求缺陷，走统一错误信封，不返回 Response。</p>
 */
class AuthorizationGoldenCasesTest {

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

    static Stream<Arguments> goldenCases() {
        List<Arguments> args = new ArrayList<>();
        for (JsonNode testCase : ROOT.path("cases")) {
            args.add(Arguments.of(testCase.path("case_id").asText(), testCase));
        }
        return args.stream();
    }

    @ParameterizedTest(name = "{0}")
    @DisplayName("黄金用例：decision / reason 前缀 / 4xx 错误码与代码现状一致")
    @MethodSource("goldenCases")
    void matchesCurrentCodeBehaviour(String caseId, JsonNode testCase) {
        String tenantId = requiredText(testCase, "tenant_id");
        TenantContext.set(tenantId);
        try {
            JsonNode expected = testCase.path("expected");
            CheckDtos.Request request = toRequest(testCase, tenantId);
            AuthorizationAppService service = newService(testCase);

            // 4xx 是请求缺陷（如缺 org_id、tenant 不符、时点非法），实现抛 BizException，
            // 不会返回 200 Response；这里必须断言具体码 + HTTP，不能用 try/catch 吞掉。
            int expectedStatus = expected.path("http_status").asInt(200);
            if (expected.hasNonNull("error_code") || expectedStatus >= 400) {
                String expectedCode = requiredText(expected, "error_code");
                BizException error = assertThrows(BizException.class, () -> service.check(request),
                        caseId + " 期望抛业务异常 " + expectedCode);
                assertEquals(expectedCode, error.getCode(), caseId + " 错误码");
                assertEquals(expectedStatus, error.getHttpStatus(), caseId + " HTTP 状态");
                return;
            }

            CheckDtos.Response response = service.check(request);
            assertEquals(expected.path("decision").asText(), response.decision(),
                    caseId + " decision");
            String prefix = requiredText(expected, "reason_prefix");
            assertNotNull(response.reason(), caseId + " reason 不能为空");
            assertTrue(response.reason().startsWith(prefix),
                    caseId + " reason 应以 " + prefix + " 开头，实际=" + response.reason());
            if (expected.has("row_filters")) {
                assertEquals(rowFilterKeys(expected.path("row_filters")),
                        rowFilterKeys(response.rowFilters()), caseId + " row_filters");
            }
        } finally {
            TenantContext.clear();
        }
    }

    private static AuthorizationAppService newService(JsonNode testCase) {
        AuthzSessionMapper sessionMapper = mock(AuthzSessionMapper.class);
        // 黄金用例聚焦"授权事实 → decision"，任职会话给一条固定的即可；
        // 0/1/≥2 任职的行为由 AuthorizationSubjectSessionTest 单独锁定。
        org.mockito.Mockito.lenient()
                .when(sessionMapper.selectValidAssignments(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any()))
                .thenReturn(List.of(assignment(
                        testCase.path("principal").path("party_id").asText())));
        // 黄金集只锁"授权事实 → decision"，维度解析不在此覆盖：显式给 0 维，
        // 让 SessionResolutionService 走保留维度 default（1/≥2 维由 V2 测试锁定）。
        org.mockito.Mockito.lenient()
                .when(sessionMapper.selectDimensions(org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(List.of());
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

    private static AssignmentSnapshotRow assignment(String partyId) {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId("ASG-GOLDEN");
        row.setPartyId(partyId);
        row.setOrgUnitId("OU-GOLDEN");
        row.setVersionNo(1);
        return row;
    }

    private static CheckDtos.Request toRequest(JsonNode testCase, String tenantId) {
        JsonNode resource = testCase.path("resource");
        Map<String, String> attributes = new LinkedHashMap<>();
        resource.path("context_attributes").fields()
                .forEachRemaining(entry -> attributes.put(entry.getKey(), entry.getValue().asText()));
        JsonNode context = testCase.path("context");
        return new CheckDtos.Request(
                tenantId,
                new CheckDtos.Principal(requiredText(testCase.path("principal"), "party_id")),
                requiredText(testCase, "action"),
                new CheckDtos.Resource(requiredText(resource, "type"), requiredText(resource, "id"),
                        attributes),
                new CheckDtos.Context(instantOrNull(context, "as_of"),
                        instantOrNull(context, "as_known_at")));
    }

    private static Instant instantOrNull(JsonNode context, String field) {
        JsonNode value = context.get(field);
        return value == null || value.isNull() ? null : Instant.parse(value.asText() + "T00:00:00Z");
    }

    private static List<String> rowFilterKeys(JsonNode filters) {
        List<String> keys = new ArrayList<>();
        for (JsonNode filter : filters) {
            JsonNode value = filter.get("value");
            keys.add(filterKey(filter.path("field").asText(), filter.path("op").asText(),
                    value == null || value.isNull() ? null : value.asText()));
        }
        Collections.sort(keys);
        return keys;
    }

    private static List<String> rowFilterKeys(List<CheckDtos.RowFilter> filters) {
        List<String> keys = new ArrayList<>();
        for (CheckDtos.RowFilter filter : filters) {
            keys.add(filterKey(filter.field(), filter.op(), filter.value()));
        }
        Collections.sort(keys);
        return keys;
    }

    private static String filterKey(String field, String op, String value) {
        return field + "|" + op + "|" + (value == null ? "<null>" : value);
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

    /** 只实现判定路径用到的两个查询；其余方法保持空实现（黄金用例不走这些接口）。 */
    private static final class FixtureQueryMapper implements AuthzQueryMapper {

        private final List<AuthzGrantRow> grants;
        private final Map<String, String> orgPaths;

        FixtureQueryMapper(JsonNode testCase) {
            this.grants = buildGrants(testCase.path("effective_role_ids"));
            this.orgPaths = buildOrgPaths();
        }

        @Override
        public List<AuthzGrantRow> selectGrants(String tenantId, String partyId,
                                                String permissionCode, Instant asOf,
                                                Instant asKnownAt) {
            return grants;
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
            return orgPaths.get(orgUnitId);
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

    private static List<AuthzGrantRow> buildGrants(JsonNode effectiveRoleIds) {
        List<AuthzGrantRow> rows = new ArrayList<>();
        for (JsonNode roleNode : effectiveRoleIds) {
            rows.add(buildGrant(roleNode.asText()));
        }
        return rows;
    }

    private static AuthzGrantRow buildGrant(String roleId) {
        AuthzGrantRow row = new AuthzGrantRow();
        row.setRoleCode(roleId);
        row.setScopeType(textOrNull(FIXTURE.path("roles").path(roleId), "scope_type"));

        Iterator<Map.Entry<String, JsonNode>> policies = FIXTURE.path("scope_policies").fields();
        while (policies.hasNext()) {
            Map.Entry<String, JsonNode> entry = policies.next();
            JsonNode policy = entry.getValue();
            if (!roleId.equals(policy.path("role_id").asText())) {
                continue;
            }
            row.setPolicyId(entry.getKey());
            row.setScopeRuleType(textOrNull(policy, "scope_rule_type"));
            JsonNode ruleValue = policy.get("scope_rule_value");
            row.setScopeRuleValue(ruleValue == null || ruleValue.isNull() ? null : ruleValue.toString());
            row.setViewId(textOrNull(policy, "view_id"));
            break;
        }
        return row;
    }

    private static Map<String, String> buildOrgPaths() {
        Map<String, String> paths = new LinkedHashMap<>();
        FIXTURE.path("org_units").fieldNames()
                .forEachRemaining(orgUnitId -> paths.put(orgUnitId, orgPath(orgUnitId)));
        return paths;
    }

    /** ADR-009：ltree 的 label 是 org_unit_id，按 fixture 的 parent 链拼接。 */
    private static String orgPath(String orgUnitId) {
        JsonNode parent = FIXTURE.path("org_units").path(orgUnitId).path("parent");
        if (parent == null || parent.isNull() || parent.isMissingNode()) {
            return orgUnitId;
        }
        return orgPath(parent.asText()) + "." + orgUnitId;
    }

    private static JsonNode loadRoot() {
        Path path = locateFixture();
        try {
            return JSON.readTree(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("无法读取权限黄金用例：" + path, e);
        }
    }

    private static Path locateFixture() {
        String override = System.getProperty("orgauth.authz.golden.cases");
        if (override != null && !override.isBlank()) {
            Path path = Paths.get(override).toAbsolutePath();
            if (Files.isRegularFile(path)) {
                return path;
            }
            throw new IllegalStateException("orgauth.authz.golden.cases 指向的文件不存在：" + path);
        }
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 8 && dir != null; depth++) {
            for (String relative : List.of("platform/test/authz-golden-cases.json",
                    "test/authz-golden-cases.json")) {
                Path candidate = dir.resolve(relative);
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到 platform/test/authz-golden-cases.json（user.dir="
                + System.getProperty("user.dir") + "）");
    }
}
