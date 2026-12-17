package com.orgauth.authz.app;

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
import com.orgauth.authz.infra.IsolationUnitRow;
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

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADR-016 判定集成：集合是「范围来源」，隔离是硬边界。
 *
 * <p>覆盖任务要求的 6 组判定用例：跨 4 节点范围、跨隔离单元过滤 + filtered_out_count、
 * 不存在/停用、空集合/全过滤、热路径不加载成员列表、同维度两集合并集。</p>
 */
@ExtendWith(MockitoExtension.class)
class AuthorizationCollectionScopeTest {

    private static final String TENANT = "T-COL";
    private static final String PARTY = "P-COL";
    private static final String ACTION = "order:read";
    private static final String SUBJECT_ORG = "OU-SUBJ";
    private static final String RESOURCE_ORG = "OU-RES";
    private static final String UNIT_A = "IU-A";
    private static final String VIEW_ID = "VIEW-1";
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

    private AuthorizationAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        lenient().when(clock.now()).thenReturn(NOW);
        lenient().when(idGenerator.nextId()).thenReturn("LOG-COL");
        lenient().when(sessionMapper.selectValidAssignments(anyString(), anyString(), any(), any()))
                .thenReturn(List.of(assignment()));
        lenient().when(sessionMapper.selectDimensions(anyString())).thenReturn(List.of());
        lenient().when(mapper.selectPolicyVersion(TENANT)).thenReturn(9);
        lenient().when(explicitDenyMapper.match(anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(null);
        lenient().when(isolationMapper.selectCurrentIsolationUnit(TENANT, SUBJECT_ORG))
                .thenReturn(unit(UNIT_A, "ROOT.A"));
        lenient().when(isolationMapper.selectCurrentIsolationUnit(TENANT, RESOURCE_ORG))
                .thenReturn(unit(UNIT_A, "ROOT.A"));

        service = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail, collectionMapper);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("1 集合跨 4 个组织节点授权：范围以 id@version 表达，不展开 IN(...)")
    void collectionAcrossFourOrgNodesGivesCorrectRange() {
        stubGrant(collectionGrant("COL-1"));
        when(collectionMapper.selectCollectionForCheck(TENANT, "COL-1"))
                .thenReturn(collection("COL-1", 3, 4, true));
        when(collectionMapper.sumVisibleUnitCounts(eq(TENANT), eq("COL-1"), eq(3),
                any(), eq(VIEW_ID))).thenReturn(4);

        CheckDtos.Response response = service.check(request());

        assertEquals("ALLOW", response.decision());
        assertEquals(1, response.rowFilters().size());
        CheckDtos.RowFilter filter = response.rowFilters().get(0);
        assertEquals("org_id", filter.field());
        assertEquals("COLLECTION", filter.op());
        assertEquals("COL-1@3", filter.value(), "行过滤必须带版本，且不得展开成 IN(...)");
        assertNotNull(response.collectionScope());
        assertEquals(4, response.collectionScope().visibleCount());
        assertEquals(0, response.collectionScope().filteredOutCount());
        assertLogged("COL-1", 3, 0);
    }

    @Test
    @DisplayName("2 成员跨隔离单元：判定时过滤，响应 + 日志都带 filtered_out_count")
    void membersOutsideIsolationUnitAreFilteredAndCounted() {
        stubGrant(collectionGrant("COL-1"));
        when(collectionMapper.selectCollectionForCheck(TENANT, "COL-1"))
                .thenReturn(collection("COL-1", 1, 6, true));
        // 6 个成员里 4 个落在主体单元；另外 2 个在别的单元 → 过滤
        when(collectionMapper.sumVisibleUnitCounts(eq(TENANT), eq("COL-1"), eq(1),
                any(), eq(VIEW_ID))).thenReturn(4);

        CheckDtos.Response response = service.check(request());

        assertEquals("ALLOW", response.decision());
        assertNotNull(response.collectionScope());
        assertEquals(6, response.collectionScope().reportedCount());
        assertEquals(4, response.collectionScope().visibleCount());
        assertEquals(2, response.collectionScope().filteredOutCount(), "R1：过滤必须可解释");
        assertLogged("COL-1", 1, 2);
    }

    @Test
    @DisplayName("3 集合不存在：DENY COLLECTION_UNRESOLVED（200 DENY），不查成员快照")
    void missingCollectionIsUnresolved() {
        stubGrant(collectionGrant("COL-MISSING"));
        when(collectionMapper.selectCollectionForCheck(TENANT, "COL-MISSING")).thenReturn(null);

        CheckDtos.Response response = service.check(request());

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("COLLECTION_UNRESOLVED:"), response.reason());
        verify(collectionMapper, never()).sumVisibleUnitCounts(any(), any(), anyInt(),
                any(), any());
        verify(collectionMapper, never()).selectSnapshotOrgUnitIds(any(), any(), anyInt(),
                any(), any(), any(), any());
        assertLogged("COL-MISSING", null, 0);
    }

    @Test
    @DisplayName("3b 集合已停用：DENY COLLECTION_UNRESOLVED")
    void inactiveCollectionIsUnresolved() {
        stubGrant(collectionGrant("COL-OFF"));
        when(collectionMapper.selectCollectionForCheck(TENANT, "COL-OFF"))
                .thenReturn(collection("COL-OFF", 2, 5, false));

        CheckDtos.Response response = service.check(request());

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("COLLECTION_UNRESOLVED:"), response.reason());
        verify(collectionMapper, never()).sumVisibleUnitCounts(any(), any(), anyInt(),
                any(), any());
    }

    @Test
    @DisplayName("4a 空集合：DENY COLLECTION_EMPTY")
    void emptyCollectionIsDenied() {
        stubGrant(collectionGrant("COL-EMPTY"));
        when(collectionMapper.selectCollectionForCheck(TENANT, "COL-EMPTY"))
                .thenReturn(collection("COL-EMPTY", 1, 0, true));

        CheckDtos.Response response = service.check(request());

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("COLLECTION_EMPTY:"), response.reason());
        verify(collectionMapper, never()).selectSnapshotOrgUnitIds(any(), any(), anyInt(),
                any(), any(), any(), any());
        assertLogged("COL-EMPTY", 1, 0);
    }

    @Test
    @DisplayName("4b 有成员但全被隔离过滤：DENY COLLECTION_EMPTY_AFTER_ISOLATION")
    void allMembersFilteredByIsolationIsDenied() {
        stubGrant(collectionGrant("COL-ISO"));
        when(collectionMapper.selectCollectionForCheck(TENANT, "COL-ISO"))
                .thenReturn(collection("COL-ISO", 4, 5, true));
        when(collectionMapper.sumVisibleUnitCounts(eq(TENANT), eq("COL-ISO"), eq(4),
                any(), eq(VIEW_ID))).thenReturn(0);

        CheckDtos.Response response = service.check(request());

        assertEquals("DENY", response.decision());
        assertTrue(response.reason().startsWith("COLLECTION_EMPTY_AFTER_ISOLATION:"), response.reason());
        assertNotNull(response.collectionScope());
        assertEquals(5, response.collectionScope().filteredOutCount());
        assertLogged("COL-ISO", 4, 5);
    }

    @Test
    @DisplayName("5 热路径只取 version + 计数：从不加载成员 id 列表 / 成员行 / 规则")
    void hotPathNeverLoadsMemberIdList() {
        stubGrant(collectionGrant("COL-1"));
        when(collectionMapper.selectCollectionForCheck(TENANT, "COL-1"))
                .thenReturn(collection("COL-1", 2, 4, true));
        when(collectionMapper.sumVisibleUnitCounts(eq(TENANT), eq("COL-1"), eq(2),
                any(), eq(VIEW_ID))).thenReturn(4);

        service.check(request());

        verify(collectionMapper, never()).selectSnapshotOrgUnitIds(any(), any(), anyInt(),
                any(), any(), any(), any());
        verify(collectionMapper, never()).selectCurrentExplicitOrgUnitIds(any(), any());
        verify(collectionMapper, never()).selectCurrentRules(any(), any());
        verify(collectionMapper, never()).countSnapshotMembers(any(), any(), anyInt());
    }

    @Test
    @DisplayName("8 同一维度内两个集合取并集：两个 COLLECTION 行过滤同时存在，不互斥")
    void twoCollectionsInSameDimensionAreUnioned() {
        AuthzGrantRow first = collectionGrant("COL-1");
        AuthzGrantRow second = collectionGrant("COL-2");
        when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-COL"),
                eq(ACTION), any(), any())).thenReturn(List.of(first, second));
        when(collectionMapper.selectCollectionForCheck(TENANT, "COL-1"))
                .thenReturn(collection("COL-1", 1, 2, true));
        when(collectionMapper.selectCollectionForCheck(TENANT, "COL-2"))
                .thenReturn(collection("COL-2", 5, 3, true));
        when(collectionMapper.sumVisibleUnitCounts(eq(TENANT), eq("COL-1"), eq(1),
                any(), eq(VIEW_ID))).thenReturn(2);
        when(collectionMapper.sumVisibleUnitCounts(eq(TENANT), eq("COL-2"), eq(5),
                any(), eq(VIEW_ID))).thenReturn(3);

        CheckDtos.Response response = service.check(request());

        assertEquals("ALLOW", response.decision());
        Set<String> values = response.rowFilters().stream()
                .filter(filter -> "COLLECTION".equals(filter.op()))
                .map(CheckDtos.RowFilter::value)
                .collect(Collectors.toSet());
        assertEquals(Set.of("COL-1@1", "COL-2@5"), values,
                "同维度内两个集合必须取并（§11 P5），不能只剩一个生效");
        assertEquals(5, response.collectionScope().reportedCount());
        assertEquals(5, response.collectionScope().visibleCount());
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private void stubGrant(AuthzGrantRow grant) {
        lenient().when(mapper.selectGrantsByAssignment(eq(TENANT), eq(PARTY), eq("ASG-COL"),
                eq(ACTION), any(), any())).thenReturn(List.of(grant));
    }

    private static AuthzGrantRow collectionGrant(String collectionId) {
        AuthzGrantRow grant = new AuthzGrantRow();
        grant.setRoleCode("R-COL");
        grant.setScopeType("ORG");
        grant.setScopeRuleType("COLLECTION");
        grant.setScopeRuleValue("{\"collection_id\":\"" + collectionId + "\"}");
        grant.setViewId(VIEW_ID);
        return grant;
    }

    private static CollectionRow collection(String id, int version, int memberCount, boolean active) {
        CollectionRow row = new CollectionRow();
        row.setCollectionId(id);
        row.setCollectionCode(id);
        row.setCollectionName(id);
        row.setCurrentVersion(version);
        row.setMemberCount(memberCount);
        row.setActive(active);
        return row;
    }

    private static IsolationUnitRow unit(String unitId, String path) {
        IsolationUnitRow row = new IsolationUnitRow();
        row.setIsolationUnitId(unitId);
        row.setIsolationPath(path);
        return row;
    }

    private static AssignmentSnapshotRow assignment() {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId("ASG-COL");
        row.setPartyId(PARTY);
        row.setLegalEntityId("LE-COL");
        row.setOrgUnitId(SUBJECT_ORG);
        row.setVersionNo(1);
        row.setValidFrom(NOW.minusSeconds(86_400 * 365));
        row.setValidTo(NOW.plusSeconds(86_400 * 365));
        row.setTransactionFrom(NOW.minusSeconds(86_400 * 365));
        row.setTransactionTo(NOW.plusSeconds(86_400 * 365));
        return row;
    }

    private static CheckDtos.Request request() {
        return new CheckDtos.Request(TENANT,
                new CheckDtos.Subject(PARTY, null),
                null,
                ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", RESOURCE_ORG)),
                new CheckDtos.Context(null, null, null));
    }

    private void assertLogged(String collectionId, Integer version, int filteredOutCount) {
        if (version == null) {
            verify(logMapper).insert(any(), any(), any(), any(), any(), anyInt(), anyLong(),
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    eq(collectionId), isNull(), eq(filteredOutCount), nullable(String.class),
                    nullable(String.class), nullable(String.class),
                    // Agent 与委托 / V38：agent_id / on_behalf_of / delegation_id（普通请求为 null）
                    nullable(String.class), nullable(String.class), nullable(String.class),
                    nullable(String.class));
        } else {
            verify(logMapper).insert(any(), any(), any(), any(), any(), anyInt(), anyLong(),
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    eq(collectionId), eq(version), eq(filteredOutCount), nullable(String.class),
                    nullable(String.class), nullable(String.class),
                    // Agent 与委托 / V38：agent_id / on_behalf_of / delegation_id（普通请求为 null）
                    nullable(String.class), nullable(String.class), nullable(String.class),
                    nullable(String.class));
        }
    }
}
