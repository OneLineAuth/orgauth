package com.orgauth.authz.app;

import com.orgauth.authz.infra.CollectionMapper;
import com.orgauth.authz.infra.CollectionRow;
import com.orgauth.authz.infra.CollectionRuleRow;
import com.orgauth.authz.infra.CollectionSnapshotRow;
import com.orgauth.authz.infra.OrgIsolationRow;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADR-016 物化：规则失败降级不回退、5 万上限写入拒绝。
 */
@ExtendWith(MockitoExtension.class)
class CollectionMaterializationTest {

    private static final String TENANT = "T-MAT";
    private static final String COLLECTION = "COL-MAT";
    private static final Instant NOW = Instant.parse("2026-11-16T04:00:00Z");

    @Mock
    private CollectionMapper mapper;
    @Mock
    private CollectionRuleEvaluator ruleEvaluator;
    @Mock
    private IdGenerator idGenerator;
    @Mock
    private ClockProvider clock;

    private CollectionMaterializationService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        lenient().when(clock.now()).thenReturn(NOW);
        service = new CollectionMaterializationService(mapper, ruleEvaluator, idGenerator, clock);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        ActorContext.clear();
    }

    @Test
    @DisplayName("6 规则求值失败：贡献 0 成员 + 版本 DEGRADED，不回退上一版")
    void failedRuleContributesZeroAndMarksDegradedWithoutRollingBack() {
        when(mapper.selectCollectionForUpdate(TENANT, COLLECTION))
                .thenReturn(collection(1, 3));
        when(mapper.selectCurrentExplicitOrgUnitIds(TENANT, COLLECTION)).thenReturn(List.of("OU-1"));

        CollectionRuleRow bad = rule("R-BAD", "ORG_VIEW_SUBTREE", null);
        CollectionRuleRow good = rule("R-GOOD", "ORG_VIEW_SUBTREE", null);
        when(mapper.selectCurrentRules(TENANT, COLLECTION)).thenReturn(List.of(bad, good));
        when(ruleEvaluator.evaluate(TENANT, bad, NOW)).thenThrow(new IllegalStateException("快照缺失"));
        when(ruleEvaluator.evaluate(TENANT, good, NOW)).thenReturn(List.of("OU-2"));
        when(mapper.selectOrgIsolationUnits(eq(TENANT), anyList())).thenReturn(List.of(
                isolation("OU-1", "IU-A"), isolation("OU-2", "IU-A")));
        when(mapper.updateCollectionSwitch(eq(TENANT), eq(COLLECTION), eq(1), eq(2), eq(2),
                anyString(), eq(NOW))).thenReturn(1);

        CollectionMaterializationService.Result result = service.materialize(TENANT, COLLECTION);

        assertEquals(2, result.collectionVersion(), "必须前进到新版本，不能回退到上一版");
        assertEquals(2, result.memberCount(), "失败规则贡献 0 成员；显式 + 好规则共 2");
        assertEquals("DEGRADED", result.snapshotStatus());
        assertEquals(List.of("R-BAD"), result.degradedRuleIds());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<CollectionSnapshotRow>> rows =
                ArgumentCaptor.forClass((Class<List<CollectionSnapshotRow>>) (Class<?>) List.class);
        verify(mapper).insertSnapshotRows(rows.capture());
        assertEquals(2, rows.getValue().size());
        assertEquals("EXPLICIT", rows.getValue().get(0).getSourceKind());
        assertEquals("RULE", rows.getValue().get(1).getSourceKind());
        assertEquals("R-GOOD", rows.getValue().get(1).getRuleId());
        assertEquals("IU-A", rows.getValue().get(1).getIsolationUnitId());

        // 整体切换：CAS 用旧版本 1，写入新版本 2 —— 不半更新，也不回退
        verify(mapper).updateCollectionSwitch(eq(TENANT), eq(COLLECTION), eq(1), eq(2), eq(2),
                anyString(), eq(NOW));

        // P0-2：同事务生成两种预聚合计数，判定侧不再扫描成员快照
        verify(mapper).insertUnitCounts(TENANT, COLLECTION, 2, NOW);
        verify(mapper).insertViewUnitCounts(TENANT, COLLECTION, 2, NOW);
    }

    @Test
    @DisplayName("7 超过 5 万成员：写入拒绝，不截断、不写任何快照、不切换版本")
    void overMemberLimitIsRejectedBeforeAnyWrite() {
        when(mapper.selectCollectionForUpdate(TENANT, COLLECTION)).thenReturn(collection(1, 0));
        List<String> tooMany = new ArrayList<>(50_001);
        for (int i = 0; i < 50_001; i++) {
            tooMany.add("OU-" + i);
        }
        when(mapper.selectCurrentExplicitOrgUnitIds(TENANT, COLLECTION)).thenReturn(tooMany);
        when(mapper.selectCurrentRules(TENANT, COLLECTION)).thenReturn(List.of());

        BizException ex = assertThrows(BizException.class,
                () -> service.materialize(TENANT, COLLECTION));

        assertEquals("TS-COL-1002", ex.getCode());
        assertTrue(ex.getDetail().contains("50000"), ex.getDetail());
        verify(mapper, never()).insertSnapshotRows(anyList());
        verify(mapper, never()).insertUnitCounts(any(), any(), anyInt(), any());
        verify(mapper, never()).insertViewUnitCounts(any(), any(), anyInt(), any());
        verify(mapper, never()).updateCollectionSwitch(any(), any(), anyInt(), anyInt(), anyInt(),
                any(), any());
        verify(mapper, never()).selectOrgIsolationUnits(any(), anyList());
    }

    private static CollectionRow collection(int version, int memberCount) {
        CollectionRow row = new CollectionRow();
        row.setCollectionId(COLLECTION);
        row.setCollectionCode("COL_MAT");
        row.setCollectionName("物化测试");
        row.setCurrentVersion(version);
        row.setMemberCount(memberCount);
        row.setActive(true);
        return row;
    }

    private static CollectionRuleRow rule(String ruleId, String type, Integer depth) {
        CollectionRuleRow row = new CollectionRuleRow();
        row.setRuleId(ruleId);
        row.setRuleType(type);
        row.setOrgUnitId("OU-ROOT");
        row.setViewId("VIEW-1");
        row.setDepth(depth);
        row.setRuleValue("{}");
        return row;
    }

    private static OrgIsolationRow isolation(String orgUnitId, String unitId) {
        OrgIsolationRow row = new OrgIsolationRow();
        row.setOrgUnitId(orgUnitId);
        row.setIsolationUnitId(unitId);
        return row;
    }
}
