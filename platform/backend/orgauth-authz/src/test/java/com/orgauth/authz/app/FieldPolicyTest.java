package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orgauth.authz.domain.FieldAccess;
import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.AuthzGrantRow;
import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.authz.infra.AuthzSessionMapper;
import com.orgauth.authz.infra.CollectionMapper;
import com.orgauth.authz.infra.ExplicitDenyMapper;
import com.orgauth.authz.infra.FieldAccessRuleMapper;
import com.orgauth.authz.infra.FieldAccessRuleRow;
import com.orgauth.authz.infra.IsolationMapper;
import com.orgauth.authz.infra.ResourceOwnershipMapper;
import com.orgauth.authz.infra.AssignmentSnapshotRow;
import com.orgauth.authz.spi.SpiContributor;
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

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * v1.3 S3 字段级权限机制：判定结果里的 {@code field_policy}。
 *
 * <p>覆盖验收：①有规则按规则返回 ②无规则全部 HIDDEN ③同字段多条取最严
 * ④DENY 时的 {@code field_policy} 行为。反向断言（代码里无具体字段名）在
 * {@link FieldAccessNoBusinessFieldNamesTest}。</p>
 *
 * <p>规则里的字段模式一律用机制化测试名（f1/f2/...）——测试 fixture 也刻意不写
 * 客户字段名，避免"从测试抄进内核"。</p>
 */
@ExtendWith(MockitoExtension.class)
class FieldPolicyTest {

    private static final String TENANT = "T-FIELD";
    private static final String PARTY = "P-FIELD";
    private static final String ACTION = "order:read";
    private static final String RESOURCE_TYPE = "order";
    private static final Instant NOW = Instant.parse("2026-11-16T03:00:00Z");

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
    @Mock
    private CollectionMapper collectionMapper;
    @Mock
    private FieldAccessRuleMapper fieldAccessRuleMapper;

    private AuthorizationAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        when(clock.now()).thenReturn(NOW);
        org.mockito.Mockito.lenient()
                .when(sessionMapper.selectValidAssignments(any(), any(), any(), any()))
                .thenReturn(List.of(assignment()));
        IsolationTestSupport.stubSameUnit(isolationMapper, "IU-FIELD");
        org.mockito.Mockito.lenient()
                .when(mapper.selectGrantsByAssignment(any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(grant()));
        service = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                collectionMapper, fieldAccessRuleMapper, SpiContributor.disabled());
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("① 有规则：按规则返回 fields，冲突无关；uncovered 恒为 HIDDEN")
    void returnsDeclaredRulesAndStrictUncovered() {
        when(fieldAccessRuleMapper.selectApplicableRules(
                eq(TENANT), eq(RESOURCE_TYPE), anyList(), anyList(), eq(NOW), eq(NOW)))
                .thenReturn(List.of(rule("f1", "FULL"), rule("f2*", "MASKED")));

        CheckDtos.Response response = check();

        assertEquals("ALLOW", response.decision());
        assertEquals("EXPLICIT", response.fieldPolicy().mode());
        assertEquals(FieldAccess.HIDDEN, response.fieldPolicy().uncovered());
        assertEquals(2, response.fieldPolicy().fields().size());
        assertEquals(FieldAccess.FULL, accessOf(response, "f1"));
        assertEquals(FieldAccess.MASKED, accessOf(response, "f2*"));
        assertTrue(response.fieldPolicy().fields().stream().noneMatch(
                entry -> entry.access() == FieldAccess.HIDDEN), "规则里没有 HIDDEN 就不该凭空出现");
        // 与行过滤/集合互不干扰：字段规则只新增 field_policy，不改 row_filters。
        assertEquals(1, response.rowFilters().size());
        assertEquals("ALL", response.rowFilters().get(0).op());
        assertNull(response.collectionScope());
    }

    @Test
    @DisplayName("② 无规则：mode=EXPLICIT、fields=[]、uncovered=HIDDEN（最严，不是全部可见）")
    void noRuleMeansEverythingHidden() {
        // fieldAccessRuleMapper 未 stub → Mockito 对 List 返回空列表 = "没有任何声明"
        CheckDtos.Response response = check();

        assertEquals("ALLOW", response.decision());
        assertNotNull(response.fieldPolicy(), "DENY/ALLOW 都必须有字段策略，不能 null");
        assertEquals("EXPLICIT", response.fieldPolicy().mode());
        assertTrue(response.fieldPolicy().fields().isEmpty());
        assertEquals(FieldAccess.HIDDEN, response.fieldPolicy().uncovered(),
                "未声明 = 最严：没有规则时必须全部 HIDDEN（调用方按 uncovered 处理所有字段）");
    }

    @Test
    @DisplayName("③ 同字段多条：取最严 HIDDEN > MASKED > FULL")
    void conflictingRulesTakeStrictest() {
        when(fieldAccessRuleMapper.selectApplicableRules(
                eq(TENANT), eq(RESOURCE_TYPE), anyList(), anyList(), eq(NOW), eq(NOW)))
                .thenReturn(List.of(
                        rule("f1", "FULL"),
                        rule("f1", "HIDDEN"),
                        rule("f1", "MASKED"),
                        rule("f2", "FULL"),
                        rule("f2", "MASKED")));

        CheckDtos.Response response = check();

        assertEquals(FieldAccess.HIDDEN, accessOf(response, "f1"), "HIDDEN 必须压过 MASKED/FULL");
        assertEquals(FieldAccess.MASKED, accessOf(response, "f2"), "MASKED 必须压过 FULL");
    }

    @Test
    @DisplayName("③b 未知 access 值：按 HIDDEN 收紧，不按 FULL 放行")
    void unknownAccessFailsClosed() {
        when(fieldAccessRuleMapper.selectApplicableRules(
                eq(TENANT), eq(RESOURCE_TYPE), anyList(), anyList(), eq(NOW), eq(NOW)))
                .thenReturn(List.of(rule("f1", "SOMETHING_NEW")));

        CheckDtos.Response response = check();

        assertEquals(FieldAccess.HIDDEN, accessOf(response, "f1"));
    }

    @Test
    @DisplayName("④ DENY：field_policy 是最严全集，且不读取字段规则")
    void denyHasStrictFieldPolicyAndSkipsRuleLookup() {
        when(explicitDenyMapper.match(any(), any(), any(), any(), any()))
                .thenReturn("explicit rule");

        CheckDtos.Response response = check();

        assertEquals("DENY", response.decision());
        assertNotNull(response.fieldPolicy());
        assertEquals("EXPLICIT", response.fieldPolicy().mode());
        assertTrue(response.fieldPolicy().fields().isEmpty());
        assertEquals(FieldAccess.HIDDEN, response.fieldPolicy().uncovered());
        verifyNoInteractions(fieldAccessRuleMapper);
    }

    private CheckDtos.Response check() {
        return service.check(new CheckDtos.Request(
                TENANT,
                new CheckDtos.Principal(PARTY),
                ACTION,
                new CheckDtos.Resource(RESOURCE_TYPE, "O-1", Map.of("org_id", "ORG-1")),
                new CheckDtos.Context(null, null)));
    }

    private static FieldAccess accessOf(CheckDtos.Response response, String field) {
        return response.fieldPolicy().fields().stream()
                .filter(entry -> entry.field().equals(field))
                .map(CheckDtos.FieldAccessEntry::access)
                .findFirst()
                .orElse(FieldAccess.HIDDEN);
    }

    private static FieldAccessRuleRow rule(String pattern, String access) {
        FieldAccessRuleRow row = new FieldAccessRuleRow();
        row.setResourceType(RESOURCE_TYPE);
        row.setFieldPattern(pattern);
        row.setAccess(access);
        return row;
    }

    private static AssignmentSnapshotRow assignment() {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId("ASG-FIELD");
        row.setPartyId(PARTY);
        row.setOrgUnitId("ORG-1");
        row.setVersionNo(1);
        return row;
    }

    private static AuthzGrantRow grant() {
        AuthzGrantRow row = new AuthzGrantRow();
        row.setRoleCode("R-FIELD");
        row.setRoleId("ROLE-FIELD");
        row.setPermissionCode(ACTION);
        row.setPermissionId("PERM-FIELD");
        row.setScopeType("ORG");
        row.setScopeRuleType("ALL");
        return row;
    }
}
