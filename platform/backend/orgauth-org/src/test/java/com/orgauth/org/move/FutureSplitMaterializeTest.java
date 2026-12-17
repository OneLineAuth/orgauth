package com.orgauth.org.move;

import com.orgauth.common.exception.BizException;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.org.app.ChangeDtos;
import com.orgauth.org.app.SplitMaterializationOrchestrator;
import com.orgauth.org.infra.AssignMigrationClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SPLIT 未来生效的两段式物化（S1–S6）。
 *
 * <p>assign 用 mock：这里验证的是<b>编排</b>（认领/分组/释放/收尾），
 * 人员迁移的 SQL 语义由 assign 模块的 {@code AssignmentMigrateAppServiceTest} 覆盖。
 * 真正打两个服务的端到端联调留给交付前的手工验收。</p>
 */
class FutureSplitMaterializeTest extends AbstractMoveIT {

    private static final String P1 = "P-SPLIT-1";
    private static final String P2 = "P-SPLIT-2";
    private static final String ASG1 = "ASG-SPLIT-1";
    private static final String ASG2 = "ASG-SPLIT-2";
    private static final String TOMORROW = LocalDate.now(ZoneOffset.UTC).plusDays(1).toString();
    private static final String YESTERDAY = LocalDate.now(ZoneOffset.UTC).minusDays(1).toString();

    @MockBean
    AssignMigrationClient migrationClient;

    @Autowired
    SplitMaterializationOrchestrator orchestrator;

    @BeforeEach
    void seedPeople() {
        party(P1, "PC-SPLIT-1", "拆分人员1");
        party(P2, "PC-SPLIT-2", "拆分人员2");
        assignment(ASG1, P1, A);
        assignment(ASG2, P2, A);
    }

    @Test
    @DisplayName("S0 立即 SPLIT：执行阶段写 ORG_UNIT_SPLIT 审计")
    void s0_immediateSplitWritesAudit() {
        List<ChangeDtos.MemberPlanItem> plan = List.of(
                new ChangeDtos.MemberPlanItem(ASG1, B),
                new ChangeDtos.MemberPlanItem(ASG2, C41));
        ChangeDtos.SubmitResult submitted = submitSplitOn(EFFECT_DATE, A, plan, B, C41);
        executeService.execute(submitted.changeId());

        assertThat(changeStatus(submitted.changeId())).isEqualTo("EFFECTIVE");
        assertThat(auditActions()).contains("ORG_UNIT_SPLIT");
    }

    @Test
    @DisplayName("S1 未来 SPLIT：执行不动人，到期物化按目标分组迁人并写映射")
    void s1_futureSplitMaterializes() {
        ChangeDtos.SubmitResult submitted = futureSplit();
        executeService.execute(submitted.changeId());

        assertThat(changeStatus(submitted.changeId())).isEqualTo("EFFECTIVE");
        assertThat(isMaterialized(submitted.changeId())).isFalse();
        assertThat(lifecycleOf(A)).isEqualTo("NORMAL");

        makeEffectDateDue(submitted.changeId());
        assertThat(orchestrator.materialize(TENANT, submitted.changeId())).isEqualTo(1);

        verify(migrationClient).migrate(eq(TENANT), eq(submitted.changeId()), eq(A), eq(B),
                eq(EFFECT_DATE), eq(List.of(ASG1)), eq(false));
        verify(migrationClient).migrate(eq(TENANT), eq(submitted.changeId()), eq(A), eq(C41),
                eq(EFFECT_DATE), eq(List.of(ASG2)), eq(false));
        assertThat(mappingCount(submitted.changeId())).isEqualTo(2);
        assertThat(isMaterialized(submitted.changeId())).isTrue();
        assertThat(isMaterializing(submitted.changeId())).isFalse();
        assertThat(lifecycleOf(A)).as("拆分不闭合原部门").isEqualTo("NORMAL");
        // 未来生效的 SPLIT 在执行阶段只定状态；ORG_UNIT_SPLIT 只在立即执行分支写
        assertThat(auditActions()).contains("ORG_UNIT_SPLIT_MATERIALIZED");

        // 幂等：再扫一次不重复调 assign、不重复写映射
        assertThat(orchestrator.materialize(TENANT, submitted.changeId())).isZero();
        verify(migrationClient, times(2)).migrate(anyString(), anyString(), anyString(),
                anyString(), anyString(), anyList(), anyBoolean());
        assertThat(mappingCount(submitted.changeId())).isEqualTo(2);
    }

    @Test
    @DisplayName("S2 assign 部分失败：释放租约、不写映射；修好后重试成功")
    void s2_partialFailureReleasesAndRetries() {
        ChangeDtos.SubmitResult submitted = futureSplit();
        executeService.execute(submitted.changeId());
        makeEffectDateDue(submitted.changeId());

        when(migrationClient.migrate(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyList(), anyBoolean())).thenReturn(List.of(ASG1 + ": PRIMARY_CONFLICT"));

        assertThat(orchestrator.materialize(TENANT, submitted.changeId())).isZero();
        assertThat(mappingCount(submitted.changeId())).isZero();
        assertThat(isMaterialized(submitted.changeId())).isFalse();
        assertThat(isMaterializing(submitted.changeId())).as("失败必须释放租约").isFalse();
        assertThat(auditActions()).contains("ORG_UNIT_SPLIT_MATERIALIZE_FAILED");

        when(migrationClient.migrate(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyList(), anyBoolean())).thenReturn(List.of());

        assertThat(orchestrator.materialize(TENANT, submitted.changeId())).isEqualTo(1);
        assertThat(mappingCount(submitted.changeId())).isEqualTo(2);
        assertThat(isMaterialized(submitted.changeId())).isTrue();
    }

    @Test
    @DisplayName("S3 补跑：生效日已过，assign 必须收到 allow_backdated=true")
    void s3_lateMaterializationIsBackdated() {
        ChangeDtos.SubmitResult submitted = futureSplit();
        executeService.execute(submitted.changeId());
        makeEffectDate(submitted.changeId(), YESTERDAY);

        when(migrationClient.migrate(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyList(), anyBoolean())).thenReturn(List.of());

        assertThat(orchestrator.materialize(TENANT, submitted.changeId())).isEqualTo(1);
        verify(migrationClient).migrate(eq(TENANT), eq(submitted.changeId()), eq(A), eq(B),
                eq(YESTERDAY), eq(List.of(ASG1)), eq(true));
        assertThat(isMaterialized(submitted.changeId())).isTrue();
    }

    @Test
    @DisplayName("S4 目标部门在提交后被撤销：认领后拒绝，零迁移、零映射")
    void s4_targetDissolvedBlocks() {
        ChangeDtos.SubmitResult submitted = futureSplit();
        executeService.execute(submitted.changeId());
        makeEffectDateDue(submitted.changeId());
        jdbc.update("""
                UPDATE orgauth_org.org_unit
                   SET lifecycle_status = 'DISSOLVED'
                 WHERE tenant_id = ? AND org_unit_id = ?
                   AND transaction_to = 'infinity'::timestamptz
                """, TENANT, B);

        assertThat(orchestrator.materialize(TENANT, submitted.changeId())).isZero();
        verify(migrationClient, never()).migrate(anyString(), anyString(), anyString(),
                anyString(), anyString(), anyList(), anyBoolean());
        assertThat(mappingCount(submitted.changeId())).isZero();
        assertThat(isMaterialized(submitted.changeId())).isFalse();
        assertThat(isMaterializing(submitted.changeId())).isFalse();
    }

    @Test
    @DisplayName("S5 收尾失败：租约保留；过期重试成功")
    void s5_finalizeFailureLeavesLeaseThenRecovers() {
        ChangeDtos.SubmitResult submitted = futureSplit();
        executeService.execute(submitted.changeId());
        makeEffectDateDue(submitted.changeId());
        when(migrationClient.migrate(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyList(), anyBoolean())).thenReturn(List.of());

        jdbc.execute("""
                CREATE OR REPLACE FUNCTION orgauth_org.it_fail_split_mapping() RETURNS trigger AS $$
                BEGIN
                    RAISE EXCEPTION 'S5 injected mapping failure';
                END;
                $$ LANGUAGE plpgsql
                """);
        jdbc.execute("CREATE TRIGGER it_fail_split_mapping BEFORE INSERT ON orgauth_org.org_change_mapping "
                + "FOR EACH ROW WHEN (NEW.change_id = '" + submitted.changeId() + "') "
                + "EXECUTE FUNCTION orgauth_org.it_fail_split_mapping()");
        try {
            assertThatThrownBy(() -> orchestrator.materialize(TENANT, submitted.changeId()))
                    .hasMessageContaining("S5 injected mapping failure");
            assertThat(isMaterialized(submitted.changeId())).isFalse();
            assertThat(isMaterializing(submitted.changeId()))
                    .as("收尾失败时认领事务已提交，租约应保留到过期").isTrue();
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS it_fail_split_mapping ON orgauth_org.org_change_mapping");
            jdbc.execute("DROP FUNCTION IF EXISTS orgauth_org.it_fail_split_mapping()");
        }

        // 模拟租约过期（生产由 10 分钟条件自动完成），重试应成功
        clearMaterializing(submitted.changeId());
        assertThat(orchestrator.materialize(TENANT, submitted.changeId())).isEqualTo(1);
        assertThat(mappingCount(submitted.changeId())).isEqualTo(2);
        assertThat(isMaterialized(submitted.changeId())).isTrue();
    }

    @Test
    @DisplayName("S6 SPLIT 回滚：只按迁移标记回迁，不把目标部门全员迁回")
    void s6_splitRollbackUsesMigrationMarks() {
        ChangeDtos.SubmitResult submitted = futureSplit();
        executeService.execute(submitted.changeId());
        makeEffectDateDue(submitted.changeId());
        when(migrationClient.migrate(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyList(), anyBoolean())).thenReturn(List.of());
        assertThat(orchestrator.materialize(TENANT, submitted.changeId())).isEqualTo(1);
        clearInvocations(migrationClient);

        // 模拟 assign 已经迁过：任职当前落在拆分目标，且原工单写了幂等标记
        moveAssignmentTo(ASG1, B);
        moveAssignmentTo(ASG2, C41);
        markMigrated(submitted.changeId(), ASG1);
        markMigrated(submitted.changeId(), ASG2);

        TenantContext.set(TENANT);
        ChangeDtos.SubmitResult rollback = rollbackService.createRollback(
                submitted.changeId(), EFFECT_DATE);
        TenantContext.set(TENANT);
        executeService.execute(rollback.changeId());

        // 回迁名单来自 mark，且 from 必须是"当前所在的目标部门"
        verify(migrationClient).migrate(eq(TENANT), eq(rollback.changeId()), eq(B), eq(A),
                eq(EFFECT_DATE), eq(List.of(ASG1)), eq(false));
        verify(migrationClient).migrate(eq(TENANT), eq(rollback.changeId()), eq(C41), eq(A),
                eq(EFFECT_DATE), eq(List.of(ASG2)), eq(false));
        assertThat(changeStatus(rollback.changeId())).isEqualTo("EFFECTIVE");
        assertThat(lifecycleOf(A)).isEqualTo("NORMAL");
        assertThat(auditActions()).contains("ORG_UNIT_SPLIT_ROLLBACK");
        // 反向映射已写：B→A、C41→A
        assertThat(mappingCount(rollback.changeId())).isEqualTo(2);
    }

    @Test
    @DisplayName("S7 没有迁移标记：拒绝回滚，不把目标部门全员迁回")
    void s7_splitRollbackWithoutMarksIsRejected() {
        ChangeDtos.SubmitResult submitted = futureSplit();
        executeService.execute(submitted.changeId());
        makeEffectDateDue(submitted.changeId());
        when(migrationClient.migrate(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyList(), anyBoolean())).thenReturn(List.of());
        assertThat(orchestrator.materialize(TENANT, submitted.changeId())).isEqualTo(1);
        clearInvocations(migrationClient);

        TenantContext.set(TENANT);
        ChangeDtos.SubmitResult rollback = rollbackService.createRollback(
                submitted.changeId(), EFFECT_DATE);

        assertThatThrownBy(() -> executeService.execute(rollback.changeId()))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getDetail()).contains("迁移标记"));
        assertThat(changeStatus(rollback.changeId())).isEqualTo("PENDING");
        verify(migrationClient, never()).migrate(anyString(), anyString(), anyString(),
                anyString(), anyString(), anyList(), anyBoolean());
    }

    @Test
    @DisplayName("S8 未物化的 SPLIT 不允许生成回滚单")
    void s8_unmaterializedSplitCannotRollback() {
        ChangeDtos.SubmitResult submitted = futureSplit();
        executeService.execute(submitted.changeId());

        assertThatThrownBy(() -> rollbackService.createRollback(submitted.changeId(), EFFECT_DATE))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getDetail()).contains("尚未物化"));
    }

    @Test
    @DisplayName("S9 原部门在拆分后被撤销：拒绝回迁")
    void s9_sourceDissolvedBlocksRollback() {
        ChangeDtos.SubmitResult submitted = futureSplit();
        executeService.execute(submitted.changeId());
        makeEffectDateDue(submitted.changeId());
        when(migrationClient.migrate(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyList(), anyBoolean())).thenReturn(List.of());
        assertThat(orchestrator.materialize(TENANT, submitted.changeId())).isEqualTo(1);

        moveAssignmentTo(ASG1, B);
        markMigrated(submitted.changeId(), ASG1);
        jdbc.update("""
                UPDATE orgauth_org.org_unit
                   SET lifecycle_status = 'DISSOLVED'
                 WHERE tenant_id = ? AND org_unit_id = ?
                   AND transaction_to = 'infinity'::timestamptz
                """, TENANT, A);

        TenantContext.set(TENANT);
        ChangeDtos.SubmitResult rollback = rollbackService.createRollback(
                submitted.changeId(), EFFECT_DATE);
        TenantContext.set(TENANT);
        assertThatThrownBy(() -> executeService.execute(rollback.changeId()))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getDetail())
                        .contains("原部门当前不是 NORMAL"));
        assertThat(changeStatus(rollback.changeId())).isEqualTo("PENDING");
    }

    private ChangeDtos.SubmitResult futureSplit() {
        List<ChangeDtos.MemberPlanItem> plan = List.of(
                new ChangeDtos.MemberPlanItem(ASG1, B),
                new ChangeDtos.MemberPlanItem(ASG2, C41));
        return submitSplitOn(TOMORROW, A, plan, B, C41);
    }
}
