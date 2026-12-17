package com.orgauth.org.move;

import com.orgauth.common.exception.BizException;
import com.orgauth.org.app.ChangeDtos;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * LEVEL_CHANGE（层级调整）v1：一次只升/降一级的 MOVE。
 *
 * <p><b>为什么这样定义</b>：设计文档写"不需要选新父节点，只调整 depth 语义"，
 * 但现有契约请求体只有 {@code target_org_unit_id / sources[]}，没有 {@code target_depth}，
 * 前端也没有层级选择器。与其新增一个字段（要改契约 + 前端 + 兼容），
 * 不如把 v1 收敛为"仍然给新父节点，但跨级数必须恰好 1"，与 MOVE 共用同一段子树重写。</p>
 *
 * <p>这样 LEVEL_CHANGE 是 MOVE 的严格子集：多级跳请用 MOVE；
 * 一次升/降一级用 LEVEL_CHANGE。两者执行邏辑完全复用，避免两套重写逻辑走偏。</p>
 */
class LevelChangeTest extends AbstractMoveIT {

    @Test
    @DisplayName("T11 升一级：LEAF 从 A(depth3) 挂到 ROOT(depth2)，path/depth 正确")
    void t11_promoteOneLevel() {
        String rootPath = pathOf(ROOT);
        int rootDepth = depthOf(ROOT);

        ChangeDtos.SubmitResult submitted = submitAndExecute("LEVEL_CHANGE", LEAF, ROOT);

        assertThat(changeStatus(submitted.changeId())).isEqualTo("EFFECTIVE");
        Map<String, Object> current = currentHierarchy(LEAF);
        assertThat(current.get("path")).isEqualTo(rootPath + "." + LEAF);
        assertThat(current.get("depth")).isEqualTo(rootDepth + 1);
        assertThat(current.get("parentId")).isEqualTo(ROOT);
        assertThat(allHierarchyVersions(LEAF)).hasSize(2);
        assertHierarchyIntegrity();
    }

    @Test
    @DisplayName("T12 跨两级：A11(depth4) 直接挂到 ROOT(depth1) → R17 阻断，零变更")
    void t12_multiLevelJumpIsBlocked() {
        List<String> before = hierarchySnapshot();

        assertThatThrownBy(() -> submit("LEVEL_CHANGE", A11, ROOT))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getDetail()).contains("R17"));

        assertThat(hierarchySnapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("T13 平级移动：LEAF(depth3) 挂到 B(depth2) → Δdepth=0，R17 阻断")
    void t13_sameLevelMoveIsBlocked() {
        List<String> before = hierarchySnapshot();

        assertThatThrownBy(() -> submit("LEVEL_CHANGE", LEAF, B))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getDetail()).contains("R17"));

        assertThat(hierarchySnapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("T15 降一级：LEAF(depth3) 挂到 C41(depth3) → 新 depth4，允许")
    void t15_demoteOneLevel() {
        String c41Path = pathOf(C41);
        int c41Depth = depthOf(C41);

        submitAndExecute("LEVEL_CHANGE", LEAF, C41);

        assertThat(currentHierarchy(LEAF).get("path")).isEqualTo(c41Path + "." + LEAF);
        assertThat(currentHierarchy(LEAF).get("depth")).isEqualTo(c41Depth + 1);
        assertThat(currentHierarchy(LEAF).get("parentId")).isEqualTo(C41);
        assertHierarchyIntegrity();
    }

    @Test
    @DisplayName("T14 层级调整后回滚：LEAF 回到 A 下")
    void t14_rollbackLevelChange() {
        ChangeDtos.SubmitResult submitted = submitAndExecute("LEVEL_CHANGE", LEAF, ROOT);
        assertThat(currentHierarchy(LEAF).get("parentId")).isEqualTo(ROOT);

        ChangeDtos.SubmitResult rollback = rollbackService.createRollback(
                submitted.changeId(), EFFECT_DATE);
        executeService.execute(rollback.changeId());

        assertThat(currentHierarchy(LEAF).get("parentId")).isEqualTo(A);
        assertThat(currentHierarchy(LEAF).get("path")).isEqualTo(ROOT + "." + A + "." + LEAF);
        assertThat(allHierarchyVersions(LEAF)).hasSize(3);
        assertHierarchyIntegrity();
    }
}
