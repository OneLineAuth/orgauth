package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.orgauth.authz.infra.CollectionMapper;
import com.orgauth.authz.infra.CollectionRow;
import com.orgauth.authz.infra.IsolationMapper;
import com.orgauth.authz.infra.IsolationUnitRow;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.outbox.OutboxEventWriter;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADR-016 管理面：创建字段白名单、编码冲突、成员「闭合旧行 + 插新行」、规则枚举、
 * 展开按主体隔离单元过滤并给 filtered_out_count。
 */
@ExtendWith(MockitoExtension.class)
class CollectionAppServiceTest {

    private static final String TENANT = "T-API";
    private static final String COLLECTION = "COL-API";
    private static final Instant NOW = Instant.parse("2026-11-16T05:00:00Z");

    @Mock
    private CollectionMapper mapper;
    @Mock
    private CollectionMaterializationService materialization;
    @Mock
    private SessionResolutionService sessionResolution;
    @Mock
    private IsolationMapper isolationMapper;
    @Mock
    private OutboxEventWriter outboxWriter;
    @Mock
    private AuditTrail auditTrail;
    @Mock
    private IdGenerator idGenerator;
    @Mock
    private ClockProvider clock;

    private CollectionAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        lenient().when(clock.now()).thenReturn(NOW);
        lenient().when(idGenerator.nextId()).thenReturn("ID-1");
        service = new CollectionAppService(mapper, materialization, sessionResolution, isolationMapper,
                outboxWriter, auditTrail, idGenerator, clock, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("创建：出现 type 等多余字段 → 400，且绝不落库")
    void createRejectsForbiddenTypeField() {
        CollectionDtos.CreateRequest request = new CollectionDtos.CreateRequest();
        request.setCollectionCode("BOARD_A");
        request.setCollectionName("板块 A");
        request.putUnknownField("type", "BOARD");

        BizException ex = assertThrows(BizException.class, () -> service.create(request));

        assertEquals("TS-COM-9001", ex.getCode());
        assertTrue(ex.getDetail().contains("type"), ex.getDetail());
        verify(mapper, never()).insertCollection(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("创建：编码重复 → 409 TS-COL-1001")
    void createDuplicateCodeConflicts() {
        CollectionDtos.CreateRequest request = new CollectionDtos.CreateRequest();
        request.setCollectionCode("BOARD_A");
        request.setCollectionName("板块 A");
        when(mapper.countByCode(TENANT, "BOARD_A")).thenReturn(1);

        BizException ex = assertThrows(BizException.class, () -> service.create(request));

        assertEquals("TS-COL-1001", ex.getCode());
        assertEquals(409, ex.getHttpStatus());
        verify(mapper, never()).insertCollection(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("创建：编码不符合 ^[A-Z][A-Z0-9_]*$ → 400")
    void createRejectsInvalidCode() {
        CollectionDtos.CreateRequest request = new CollectionDtos.CreateRequest();
        request.setCollectionCode("board-a");
        request.setCollectionName("板块 A");

        BizException ex = assertThrows(BizException.class, () -> service.create(request));

        assertEquals("TS-COM-9001", ex.getCode());
        assertTrue(ex.getDetail().contains("collection_code"), ex.getDetail());
    }

    @Test
    @DisplayName("显式成员：闭合旧行 + 插新行，同事务物化并整体切换")
    void memberChangeClosesThenInsertsAndMaterializes() {
        when(mapper.selectCollection(TENANT, COLLECTION)).thenReturn(collection(1, 2, true));
        when(materialization.materialize(TENANT, COLLECTION))
                .thenReturn(new CollectionMaterializationService.Result(
                        COLLECTION, 2, 3, "OK", List.of()));

        CollectionDtos.MemberChangeResult result = service.changeMembers(COLLECTION,
                new CollectionDtos.MemberChangeRequest(List.of("OU-1"), List.of("OU-2")));

        assertEquals(2, result.collectionVersion());
        assertEquals(3, result.memberCount());
        assertEquals(1, result.added());
        assertEquals(1, result.removed());
        // 删除：闭合旧行；新增：先闭合旧行再插新行
        verify(mapper).closeCurrentExplicitMember(eq(TENANT), eq(COLLECTION), eq("OU-2"), anyString(), eq(NOW));
        verify(mapper).closeCurrentExplicitMember(eq(TENANT), eq(COLLECTION), eq("OU-1"), anyString(), eq(NOW));
        verify(mapper).insertExplicitMember(anyString(), eq(TENANT), eq(COLLECTION), eq("OU-1"),
                eq(1), anyString(), eq(NOW));
        verify(materialization).materialize(TENANT, COLLECTION);
        verify(outboxWriter).publish(eq(COLLECTION), eq("COLLECTION_CHANGED"), eq(2), any());
        verify(outboxWriter).publish(eq(COLLECTION), eq("COLLECTION_SNAPSHOT"), eq(2), any());
    }

    @Test
    @DisplayName("显式成员：错误结构 {action,org_unit_id} 反序列化后可见 → 400，绝不留假成功")
    void memberChangeRejectsWrongShapePayload() throws Exception {
        ObjectMapper json = new ObjectMapper();
        json.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        CollectionDtos.MemberChangeRequest request = json.readValue(
                "{\"action\":\"add\",\"org_unit_id\":\"OU-1\"}",
                CollectionDtos.MemberChangeRequest.class);
        assertTrue(request.extraFields().containsKey("action"), "未知字段必须被捕获而非静默忽略");
        assertTrue(request.extraFields().containsKey("org_unit_id"));
        when(mapper.selectCollection(TENANT, COLLECTION)).thenReturn(collection(1, 2, true));

        BizException ex = assertThrows(BizException.class,
                () -> service.changeMembers(COLLECTION, request));

        assertEquals("TS-COM-9001", ex.getCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getDetail().contains("action"), ex.getDetail());
        assertTrue(ex.getDetail().contains("\"add\""), ex.getDetail());
        verify(mapper, never()).insertExplicitMember(any(), any(), any(), any(), anyInt(), any(), any());
        verify(mapper, never()).closeCurrentExplicitMember(any(), any(), any(), any(), any());
        verify(materialization, never()).materialize(any(), any());
    }

    @Test
    @DisplayName("显式成员：add/remove 同时为空或都未传 → 400，不物化、不写行")
    void memberChangeRejectsEmptyChange() {
        when(mapper.selectCollection(TENANT, COLLECTION)).thenReturn(collection(1, 2, true));

        for (CollectionDtos.MemberChangeRequest request : List.of(
                new CollectionDtos.MemberChangeRequest(null, null),
                new CollectionDtos.MemberChangeRequest(List.of(), List.of()))) {
            BizException ex = assertThrows(BizException.class,
                    () -> service.changeMembers(COLLECTION, request));
            assertEquals("TS-COM-9001", ex.getCode());
            assertEquals(400, ex.getHttpStatus());
            assertTrue(ex.getDetail().contains("期望结构"), ex.getDetail());
        }
        verify(mapper, never()).insertExplicitMember(any(), any(), any(), any(), anyInt(), any(), any());
        verify(mapper, never()).closeCurrentExplicitMember(any(), any(), any(), any(), any());
        verify(materialization, never()).materialize(any(), any());
    }

    @Test
    @DisplayName("规则：只接受 ORG_VIEW_SUBTREE / ORG_VIEW_DEPTH，其它 400 且不落库")
    void ruleRejectsNonMechanismType() {
        when(mapper.selectCollection(TENANT, COLLECTION)).thenReturn(collection(1, 2, true));

        BizException ex = assertThrows(BizException.class, () -> service.addRule(COLLECTION,
                new CollectionDtos.RuleRequest("ORG_VIEW_CHILD", "OU-1", "VIEW-1", null, Map.of())));

        assertEquals("TS-COM-9001", ex.getCode());
        assertTrue(ex.getDetail().contains("ORG_VIEW_SUBTREE"), ex.getDetail());
        verify(mapper, never()).insertRule(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any());
        verify(materialization, never()).materialize(any(), any());
    }

    @Test
    @DisplayName("展开：按主体隔离单元过滤后返回 id，并给 filtered_out_count")
    void expandFiltersBySubjectIsolationUnit() {
        when(mapper.selectCollection(TENANT, COLLECTION)).thenReturn(collection(2, 6, true));
        when(mapper.countSnapshotMembers(TENANT, COLLECTION, 2)).thenReturn(6);
        when(sessionResolution.resolveSubject(eq(TENANT), any(CheckDtos.Request.class), any(), any()))
                .thenReturn(new SessionResolutionService.ResolvedSubject("P-1", "ASG-1", "LE-1", "OU-SUBJ"));
        IsolationUnitRow unit = new IsolationUnitRow();
        unit.setIsolationUnitId("IU-A");
        unit.setIsolationPath("ROOT.A");
        when(isolationMapper.selectCurrentIsolationUnit(TENANT, "OU-SUBJ")).thenReturn(unit);
        when(mapper.selectSnapshotOrgUnitIds(TENANT, COLLECTION, 2, List.of("IU-A"), null, NOW, NOW))
                .thenReturn(List.of("OU-1", "OU-2", "OU-3", "OU-4"));

        CollectionDtos.MemberPage page = service.expandMembers(COLLECTION, null, "P-1", null,
                null, null, null);

        assertEquals(6, page.memberCount());
        assertEquals(4, page.visibleCount());
        assertEquals(2, page.filteredOutCount(), "R1：展开也必须给过滤数字");
        assertFalse(page.empty());
        assertEquals("IU-A", page.isolationUnitId());
        assertEquals(4, page.orgUnitIds().size());
    }

    @Test
    @DisplayName("展开：有成员但全部被隔离过滤 → empty=true + filtered_out_count=总数")
    void expandAllFilteredReturnsEmptyFlag() {
        when(mapper.selectCollection(TENANT, COLLECTION)).thenReturn(collection(2, 3, true));
        when(mapper.countSnapshotMembers(TENANT, COLLECTION, 2)).thenReturn(3);
        when(sessionResolution.resolveSubject(eq(TENANT), any(CheckDtos.Request.class), any(), any()))
                .thenReturn(new SessionResolutionService.ResolvedSubject("P-1", "ASG-1", "LE-1", "OU-SUBJ"));
        IsolationUnitRow unit = new IsolationUnitRow();
        unit.setIsolationUnitId("IU-B");
        unit.setIsolationPath("ROOT.B");
        when(isolationMapper.selectCurrentIsolationUnit(TENANT, "OU-SUBJ")).thenReturn(unit);
        when(mapper.selectSnapshotOrgUnitIds(TENANT, COLLECTION, 2, List.of("IU-B"), null, NOW, NOW))
                .thenReturn(List.of());

        CollectionDtos.MemberPage page = service.expandMembers(COLLECTION, 2, "P-1", null,
                null, null, null);

        assertTrue(page.empty());
        assertEquals(3, page.filteredOutCount());
        assertEquals(0, page.visibleCount());
    }

    @Test
    @DisplayName("详情：返回编码/名称/版本/成员数/启用状态/创建时间")
    void detailReturnsCollectionFields() {
        CollectionRow row = collection(3, 5, true);
        row.setCreatedAt(NOW);
        when(mapper.selectCollection(TENANT, COLLECTION)).thenReturn(row);

        CollectionDtos.CollectionDetail detail = service.detail(COLLECTION);

        assertEquals(COLLECTION, detail.collectionId());
        assertEquals("COL_API", detail.collectionCode());
        assertEquals("接口测试", detail.collectionName());
        assertEquals(3, detail.currentVersion());
        assertEquals(5, detail.memberCount());
        assertTrue(detail.active());
        assertEquals(NOW, detail.createdAt());
    }

    @Test
    @DisplayName("详情：集合不存在 → 404")
    void detailMissingCollectionReturns404() {
        when(mapper.selectCollection(TENANT, COLLECTION)).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> service.detail(COLLECTION));

        assertEquals("TS-COM-9005", ex.getCode());
        assertEquals(404, ex.getHttpStatus());
    }

    private static CollectionRow collection(int version, int memberCount, boolean active) {
        CollectionRow row = new CollectionRow();
        row.setCollectionId(COLLECTION);
        row.setCollectionCode("COL_API");
        row.setCollectionName("接口测试");
        row.setCurrentVersion(version);
        row.setMemberCount(memberCount);
        row.setActive(active);
        return row;
    }
}
