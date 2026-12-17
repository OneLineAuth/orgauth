package com.orgauth.org.move;

import com.orgauth.common.exception.BizException;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.org.app.ChangeDetailQueryService;
import com.orgauth.org.app.ChangeDtos;
import com.orgauth.org.app.ChangeRetryService;
import com.orgauth.org.app.ChangeStaleQueryService;
import com.orgauth.org.app.OrgHierarchyAppService;
import com.orgauth.org.app.OrgTreeNodeView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MOVE 执行 · T1–T10（按实施计划 v1.0）。
 *
 * <p>每个用例都先看红再实现；T1 的红是"执行器拒绝 MOVE"，
 * 后续用例的红分别对应"没有原地校验 / 没有子树重写 / 没有回滚"。</p>
 */
class MoveExecutionTest extends AbstractMoveIT {

    @Autowired
    OrgHierarchyAppService hierarchyAppService;

    @Autowired
    ChangeRetryService retryService;

    @Autowired
    ChangeStaleQueryService staleQueryService;

    @Autowired
    ChangeDetailQueryService detailQueryService;

    @Test
    @DisplayName("T21 人工重试物化：未来单改为过期后可被列出并落库")
    void t21_retryMaterializesDueChange() {
        String future = LocalDate.now(ZoneOffset.UTC).plusDays(30).toString();
        ChangeDtos.SubmitResult submitted = submitOn(future, "MOVE", LEAF, B);
        executeService.execute(submitted.changeId());
        assertThat(isMaterialized(submitted.changeId())).isFalse();
        assertThat(pathOf(LEAF)).isEqualTo(pathOf(A) + "." + LEAF);

        makeEffectDate(submitted.changeId(),
                LocalDate.now(ZoneOffset.UTC).minusDays(2).toString());
        TenantContext.set(TENANT);
        var stale = staleQueryService.load(TENANT, 24);
        assertThat(stale).extracting(ChangeStaleQueryService.StaleChange::changeId)
                .contains(submitted.changeId());

        ChangeRetryService.Result retried = retryService.retry(TENANT, submitted.changeId());
        assertThat(retried.materialized()).isTrue();
        assertThat(isMaterialized(submitted.changeId())).isTrue();
        assertThat(pathOf(LEAF)).isEqualTo(pathOf(B) + "." + LEAF);
    }

    @Test
    @DisplayName("T1 叶子节点从 A 搬到 B：path/depth/父子指针/版本链全部正确")
    void t1_moveLeafToAnotherParent() {
        String bPath = pathOf(B);
        int bDepth = depthOf(B);

        ChangeDtos.SubmitResult submitted = submitAndExecute("MOVE", LEAF, B);

        assertThat(changeStatus(submitted.changeId())).isEqualTo("EFFECTIVE");

        // 时间线必须同时包含执行日志与审计（audit_log 合并）
        var detail = detailQueryService.detail(submitted.changeId());
        assertThat(detail.logs()).anyMatch(l -> "AUDIT_LOG".equals(l.source()));
        assertThat(detail.logs()).anyMatch(l -> "EXECUTION_LOG".equals(l.source()));

        Map<String, Object> current = currentHierarchy(LEAF);
        assertThat(current.get("path")).isEqualTo(bPath + "." + LEAF);
        assertThat(current.get("depth")).isEqualTo(bDepth + 1);
        assertThat(current.get("parentId")).isEqualTo(B);
        assertThat(current.get("transactionTo")).isEqualTo("infinity");

        List<Map<String, Object>> versions = allHierarchyVersions(LEAF);
        assertThat(versions).hasSize(2);

        Map<String, Object> oldVersion = versions.get(0);
        assertThat(oldVersion.get("versionNo")).isEqualTo(1);
        assertThat(oldVersion.get("parentId")).isEqualTo(A);
        // 历史行不被原地改写：旧 path 仍是 ROOT.A.LEAF
        assertThat(oldVersion.get("path")).isEqualTo(ROOT + "." + A + "." + LEAF);
        assertThat(oldVersion.get("transactionTo")).isNotEqualTo("infinity");

        Map<String, Object> newVersion = versions.get(1);
        assertThat(newVersion.get("versionNo")).isEqualTo(2);
        assertThat(newVersion.get("transactionTo")).isEqualTo("infinity");
        assertThat(newVersion.get("path")).isEqualTo(bPath + "." + LEAF);
        assertThat(newVersion.get("depth")).isEqualTo(bDepth + 1);

        assertHierarchyIntegrity();
    }

    @Test
    @DisplayName("T2 搬到自己的子孙下：R06，抛异常且库中零变更")
    void t2_moveIntoOwnSubtree() {
        // 绕过提交时的预览，直接落 PENDING 工单，验证执行期的二次校验
        String changeId = insertPendingChange("MOVE", A, A11);
        List<String> before = hierarchySnapshot();

        assertThatThrownBy(() -> executeService.execute(changeId))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getDetail()).contains("R06"));

        assertThat(hierarchySnapshot()).isEqualTo(before);
        assertThat(changeStatus(changeId)).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("T3 搬到同一父节点下：拒绝，零变更")
    void t3_moveToSameParent() {
        String changeId = insertPendingChange("MOVE", LEAF, A);
        List<String> before = hierarchySnapshot();

        assertThatThrownBy(() -> executeService.execute(changeId))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getDetail()).contains("相同"));

        assertThat(hierarchySnapshot()).isEqualTo(before);
        assertThat(changeStatus(changeId)).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("T4 2 层子树（1 父 + 2 子）整体搬迁：三行 path 全改，行数不变")
    void t4_moveTwoLevelSubtree() {
        int beforeRows = rowCount();
        String bPath = pathOf(B);
        int bDepth = depthOf(B);

        submitAndExecute("MOVE", P4, B);

        String newP4Path = bPath + "." + P4;
        assertThat(currentHierarchy(P4).get("path")).isEqualTo(newP4Path);
        assertThat(currentHierarchy(P4).get("depth")).isEqualTo(bDepth + 1);
        assertThat(currentHierarchy(C41).get("path")).isEqualTo(newP4Path + "." + C41);
        assertThat(currentHierarchy(C42).get("path")).isEqualTo(newP4Path + "." + C42);
        assertThat(currentHierarchy(C41).get("depth")).isEqualTo(bDepth + 2);
        assertThat(currentHierarchy(C42).get("depth")).isEqualTo(bDepth + 2);

        // 3 行旧 + 3 行新；全表只多了 3 行（子树每节点多一个版本）
        assertThat(rowCount()).isEqualTo(beforeRows + 3);
        assertThat(allHierarchyVersions(P4)).hasSize(2);
        assertThat(allHierarchyVersions(C41)).hasSize(2);
        assertThat(allHierarchyVersions(C42)).hasSize(2);

        assertHierarchyIntegrity();
    }

    @Test
    @DisplayName("T5 3 层子树递归重写：最深节点也拿到正确 path/depth")
    void t5_moveThreeLevelSubtree() {
        int beforeRows = rowCount();
        String bPath = pathOf(B);
        int bDepth = depthOf(B);

        submitAndExecute("MOVE", P5, B);

        String newP5Path = bPath + "." + P5;
        String newC51Path = newP5Path + "." + C51;
        String newC511Path = newC51Path + "." + C511;

        assertThat(currentHierarchy(P5).get("path")).isEqualTo(newP5Path);
        assertThat(currentHierarchy(C51).get("path")).isEqualTo(newC51Path);
        assertThat(currentHierarchy(C511).get("path")).isEqualTo(newC511Path);
        assertThat(currentHierarchy(P5).get("depth")).isEqualTo(bDepth + 1);
        assertThat(currentHierarchy(C51).get("depth")).isEqualTo(bDepth + 2);
        assertThat(currentHierarchy(C511).get("depth")).isEqualTo(bDepth + 3);

        assertThat(rowCount()).isEqualTo(beforeRows + 3);
        assertHierarchyIntegrity();
    }

    @Test
    @DisplayName("T6 大子树搬迁后 H1–H5 全部为 0 行")
    void t6_hierarchyIntegrityAfterDeepMove() {
        int beforeRows = rowCount();

        // A 下有 LEAF / A1(A11) / A2，共 5 个节点
        submitAndExecute("MOVE", A, B);

        assertThat(currentHierarchy(A).get("parentId")).isEqualTo(B);
        assertThat((String) currentHierarchy(A11).get("path"))
                .startsWith(currentHierarchy(A).get("path") + ".");
        assertThat(rowCount()).isEqualTo(beforeRows + 5);
        assertHierarchyIntegrity();
    }

    @Test
    @DisplayName("T7 同一工单重复执行：状态机拒绝，零变更")
    void t7_executeTwiceIsRejectedWithoutChanges() {
        ChangeDtos.SubmitResult submitted = submitAndExecute("MOVE", LEAF, B);
        List<String> afterFirst = hierarchySnapshot();
        assertThat(changeStatus(submitted.changeId())).isEqualTo("EFFECTIVE");

        assertThatThrownBy(() -> executeService.execute(submitted.changeId()))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getDetail()).contains("EFFECTIVE"));

        assertThat(hierarchySnapshot()).isEqualTo(afterFirst);
        assertThat(changeStatus(submitted.changeId())).isEqualTo("EFFECTIVE");
    }

    @Test
    @DisplayName("T8 搬迁后按历史时点查：旧时点仍返回原位置")
    void t8_historyStillShowsOldPosition() {
        Instant yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1)
                .atTime(12, 0).toInstant(ZoneOffset.UTC);

        submitAndExecute("MOVE", LEAF, B);
        assertThat(currentHierarchy(LEAF).get("parentId")).isEqualTo(B);

        List<OrgTreeNodeView> historical = hierarchyAppService.listTree("ADMIN", null, yesterday, null);
        OrgTreeNodeView leafAtYesterday = historical.stream()
                .filter(node -> node.orgUnitId().equals(LEAF))
                .findFirst().orElseThrow();
        assertThat(leafAtYesterday.parentId())
                .as("历史时点必须仍挂在 A 下（否则就是原地 UPDATE 改坏了历史）")
                .isEqualTo(A);
        assertThat(leafAtYesterday.depth()).isEqualTo(3);
    }

    @Test
    @DisplayName("T9 写入中途失败：整棵树与执行前完全一致")
    void t9_failureMidwayRollsBackEverything() {
        // 人为注入一条冲突：先改父（P4）再改子（C41）时让 C41 的 UPDATE 抛错，
        // 验证"已经改过的 P4"是否也被回滚。这比只断言异常类型更能证明事务边界。
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION orgauth_org.it_fail_c41() RETURNS trigger AS $$
                BEGIN
                    RAISE EXCEPTION 'T9 injected failure on child C41';
                END;
                $$ LANGUAGE plpgsql
                """);
        jdbc.execute("""
                CREATE TRIGGER it_fail_c41 BEFORE UPDATE ON orgauth_org.org_hierarchy
                FOR EACH ROW WHEN (OLD.child_id = '910000000000000009')
                EXECUTE FUNCTION orgauth_org.it_fail_c41()
                """);

        try {
            String changeId = insertPendingChange("MOVE", P4, B);
            List<String> before = hierarchySnapshot();

            assertThatThrownBy(() -> executeService.execute(changeId))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("T9 injected failure");

            assertThat(hierarchySnapshot()).isEqualTo(before);
            assertThat(changeStatus(changeId)).isEqualTo("PENDING");
            assertHierarchyIntegrity();
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS it_fail_c41 ON orgauth_org.org_hierarchy");
            jdbc.execute("DROP FUNCTION IF EXISTS orgauth_org.it_fail_c41()");
        }
    }

    @Test
    @DisplayName("T10b MOVE 允许跨级：R17 只约束 LEVEL_CHANGE，不能误伤 MOVE")
    void t10b_moveAllowsMultiLevelJump() {
        String rootPath = pathOf(ROOT);

        // A11 当前 depth=4 → 挂到 ROOT 后 depth=2，跨两级
        submitAndExecute("MOVE", A11, ROOT);

        assertThat(currentHierarchy(A11).get("path")).isEqualTo(rootPath + "." + A11);
        assertThat(currentHierarchy(A11).get("depth")).isEqualTo(2);
        assertThat(currentHierarchy(A11).get("parentId")).isEqualTo(ROOT);
        assertHierarchyIntegrity();
    }

    @Test
    @DisplayName("T20 MOVE 写 ORG_HIERARCHY_SNAPSHOT 事件（TD-007 快照发布）")
    void t20_moveWritesHierarchySnapshotEvent() {
        submitAndExecute("MOVE", LEAF, B);

        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM orgauth_core.outbox_message
                WHERE tenant_id = ? AND event_type = 'ORG_HIERARCHY_SNAPSHOT'
                """, Integer.class, TENANT);
        assertThat(count).as("MOVE 必须为每个重写节点写一条快照事件").isGreaterThanOrEqualTo(1);

        String payload = jdbc.queryForObject("""
                SELECT payload::text FROM orgauth_core.outbox_message
                WHERE tenant_id = ? AND event_type = 'ORG_HIERARCHY_SNAPSHOT'
                ORDER BY created_at DESC LIMIT 1
                """, String.class, TENANT);
        assertThat(payload)
                .contains("\"entity_version\": 2")
                .contains("\"rows\"")
                .contains("\"child_id\"");
    }

    @Test
    @DisplayName("T10 搬迁后回滚：子树搬回，H1–H5 再次干净")
    void t10_rollbackMovesSubtreeBack() {
        int beforeRows = rowCount();
        ChangeDtos.SubmitResult submitted = submitAndExecute("MOVE", P4, B);
        assertThat(currentHierarchy(P4).get("parentId")).isEqualTo(B);

        ChangeDtos.SubmitResult rollback = rollbackService.createRollback(
                submitted.changeId(), EFFECT_DATE);
        executeService.execute(rollback.changeId());

        assertThat(currentHierarchy(P4).get("parentId")).isEqualTo(ROOT);
        assertThat(currentHierarchy(P4).get("path")).isEqualTo(ROOT + "." + P4);
        assertThat(currentHierarchy(C41).get("path")).isEqualTo(ROOT + "." + P4 + "." + C41);
        assertThat(currentHierarchy(C42).get("path")).isEqualTo(ROOT + "." + P4 + "." + C42);
        // 每个节点现在有 3 个版本：原始 / 搬走 / 搬回
        assertThat(allHierarchyVersions(P4)).hasSize(3);
        // 回滚同样不物理删除：行数 = 基线 + 2 次搬迁各 3 行
        assertThat(rowCount()).isEqualTo(beforeRows + 6);
        assertThat(auditActions()).contains("ORG_HIERARCHY_MOVE_ROLLBACK");
        assertHierarchyIntegrity();
    }
}
