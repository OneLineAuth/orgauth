package com.orgauth.org.move;

import com.orgauth.common.tenant.TenantContext;
import com.orgauth.org.app.ChangeDtos;
import com.orgauth.org.app.ChangeMaterializeTx;
import com.orgauth.org.app.ChangeMaterializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 未来生效的 MOVE / LEVEL_CHANGE 由物化驱动器落库（T16–T17）。
 *
 * <p>核心语义：执行时<b>不动数据</b>，只把工单定成 EFFECTIVE；
 * 到期后由 materializer 用生效日作为 valid_from 真正重写子树。
 * 这两条用例同时验证：物化幂等（重复扫描不再产生版本行）。</p>
 */
class FutureMoveMaterializeTest extends AbstractMoveIT {

    private static final String TOMORROW = LocalDate.now(ZoneOffset.UTC).plusDays(1).toString();

    @Autowired
    ChangeMaterializeTx materializeTx;

    @Autowired
    ChangeMaterializer materializer;

    @Test
    @DisplayName("T16 未来生效的 MOVE：执行不动树，到期物化后子树才搬走")
    void t16_futureMoveMaterializedWhenDue() {
        ChangeDtos.SubmitResult submitted = submitOn(TOMORROW, "MOVE", LEAF, B);
        executeService.execute(submitted.changeId());

        assertThat(changeStatus(submitted.changeId())).isEqualTo("EFFECTIVE");
        assertThat(isMaterialized(submitted.changeId())).isFalse();
        assertThat(currentHierarchy(LEAF).get("parentId"))
                .as("未来生效执行时不能提前改数据").isEqualTo(A);

        makeEffectDateDue(submitted.changeId());
        assertThat(materialize(submitted.changeId())).isEqualTo(1);

        assertThat(currentHierarchy(LEAF).get("parentId")).isEqualTo(B);
        assertThat(currentHierarchy(LEAF).get("path")).isEqualTo(pathOf(B) + "." + LEAF);
        assertThat(isMaterialized(submitted.changeId())).isTrue();
        assertThat(allHierarchyVersions(LEAF)).hasSize(2);
        assertHierarchyIntegrity();

        // 幂等：再扫一遍不能再产生版本行
        assertThat(materialize(submitted.changeId())).isZero();
        assertThat(allHierarchyVersions(LEAF)).hasSize(2);
    }

    @Test
    @DisplayName("T17 未来生效的 LEVEL_CHANGE：到期物化，一次一级的路径正确")
    void t17_futureLevelChangeMaterializedWhenDue() {
        ChangeDtos.SubmitResult submitted = submitOn(TOMORROW, "LEVEL_CHANGE", LEAF, ROOT);
        executeService.execute(submitted.changeId());

        assertThat(isMaterialized(submitted.changeId())).isFalse();
        assertThat(currentHierarchy(LEAF).get("parentId")).isEqualTo(A);

        makeEffectDateDue(submitted.changeId());
        assertThat(materialize(submitted.changeId())).isEqualTo(1);

        assertThat(currentHierarchy(LEAF).get("parentId")).isEqualTo(ROOT);
        assertThat(currentHierarchy(LEAF).get("path")).isEqualTo(ROOT + "." + LEAF);
        assertThat(currentHierarchy(LEAF).get("depth")).isEqualTo(2);
        assertThat(allHierarchyVersions(LEAF)).hasSize(2);
        assertHierarchyIntegrity();
    }

    /**
     * 直接在测试里调物化事务体（而不是 scheduler），避免依赖 60 秒调度节拍。
     * TenantContext 由本方法显式设置：RLS 切面在进入 @Transactional 方法体之前就要读它。
     */
    private int materialize(String changeId) {
        TenantContext.set(TENANT);
        return materializeTx.materializeOne(TENANT, changeId);
    }

    @Test
    @DisplayName("T18 同一租户两条到期工单：逐条物化，第二条不因租户上下文被清而失败")
    void t18_twoDueChangesInOneSweep() {
        ChangeDtos.SubmitResult first = submitOn(TOMORROW, "MOVE", LEAF, B);
        ChangeDtos.SubmitResult second = submitOn(TOMORROW, "MOVE", P4, B);
        executeService.execute(first.changeId());
        executeService.execute(second.changeId());

        makeEffectDateDue(first.changeId());
        makeEffectDateDue(second.changeId());
        materializer.sweep();

        assertThat(currentHierarchy(LEAF).get("parentId")).isEqualTo(B);
        assertThat(currentHierarchy(P4).get("parentId")).isEqualTo(B);
        assertThat(isMaterialized(first.changeId())).isTrue();
        assertThat(isMaterialized(second.changeId())).isTrue();
        assertHierarchyIntegrity();
    }
}
