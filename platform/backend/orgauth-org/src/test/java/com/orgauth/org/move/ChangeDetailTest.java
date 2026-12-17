package com.orgauth.org.move;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.org.app.ChangeDetailDtos;
import com.orgauth.org.app.ChangeDetailQueryService;
import com.orgauth.org.app.ChangeDtos;
import com.orgauth.org.app.ChangeMaterializeTx;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * G-18 详情 / 执行日志（契约 `变更详情与执行日志_契约_v1.0.md` §8）。
 *
 * <p>G4/G5/G6 验证日志真的在写；G8 验证旧工单不会被伪造步骤；
 * G7 验证物化步骤；G1–G3 验证详情与租户隔离。</p>
 */
class ChangeDetailTest extends AbstractMoveIT {

    private static final String TOMORROW = LocalDate.now(ZoneOffset.UTC).plusDays(1).toString();

    @Autowired
    ChangeDetailQueryService detailService;

    @Autowired
    ChangeMaterializeTx materializeTx;

    @Test
    @DisplayName("G1/G4 提交后详情：header/mapping 正确，日志有 SUBMITTED")
    void g1_submittedDetail() {
        ChangeDtos.SubmitResult submitted = submit("MOVE", LEAF, B);

        ChangeDetailDtos.Detail detail = detail(submitted.changeId());

        assertThat(detail.changeId()).isEqualTo(submitted.changeId());
        assertThat(detail.changeType()).isEqualTo("MOVE");
        assertThat(detail.status()).isEqualTo("PENDING");
        assertThat(detail.targetOrgUnitId()).isEqualTo(LEAF);
        assertThat(detail.targetOrgName()).isEqualTo("叶子");
        assertThat(detail.mappings()).hasSize(1);
        assertThat(detail.mappings().get(0).sourceId()).isEqualTo(LEAF);
        assertThat(detail.mappings().get(0).targetId()).isEqualTo(B);
        assertThat(detail.logsAvailable()).isTrue();
        assertThat(steps(detail)).contains("SUBMITTED");
    }

    @Test
    @DisplayName("G5 执行成功：日志依次有 EXECUTING / PRECHECK_PASSED / DATA_CHANGED / EFFECTIVE")
    void g5_executedDetail() {
        ChangeDtos.SubmitResult submitted = submitAndExecute("MOVE", LEAF, B);

        ChangeDetailDtos.Detail detail = detail(submitted.changeId());

        assertThat(detail.status()).isEqualTo("EFFECTIVE");
        assertThat(detail.executedAt()).isNotNull();
        assertThat(detail.materializedAt()).isNotNull();
        assertThat(steps(detail)).containsSubsequence(
                "SUBMITTED", "EXECUTING", "PRECHECK_PASSED", "DATA_CHANGED", "EFFECTIVE");
    }

    @Test
    @DisplayName("G6 执行失败：业务回滚为 PENDING，但 FAILED 日志仍在")
    void g6_failedLogSurvivesRollback() {
        String changeId = insertPendingChange("MOVE", A, A11);

        assertThatThrownBy(() -> executeService.execute(changeId)).isInstanceOf(BizException.class);

        ChangeDetailDtos.Detail detail = detail(changeId);
        assertThat(detail.status()).isEqualTo("PENDING");
        assertThat(detail.logsAvailable()).isTrue();
        assertThat(steps(detail)).contains("FAILED");
        assertThat(detail.logs().stream().filter(l -> "FAILED".equals(l.step()))
                .findFirst().orElseThrow().level()).isEqualTo("ERROR");
    }

    @Test
    @DisplayName("G8 旧工单：没有日志时不伪造步骤，logs_available=false")
    void g8_oldChangeHasNoLogs() {
        String changeId = insertPendingChange("MOVE", LEAF, B);

        ChangeDetailDtos.Detail detail = detail(changeId);

        assertThat(detail.logs()).isEmpty();
        assertThat(detail.logsAvailable()).isFalse();
    }

    @Test
    @DisplayName("G2 详情不存在：404")
    void g2_notFound() {
        BizException ex = catchThrowableOfType(
                () -> detailService.detail("NOT-EXIST"), BizException.class);
        assertThat(ex).isNotNull();
        assertThat(ex.getErrorCode()).isEqualTo(KernelErrorCode.RESOURCE_NOT_FOUND);
    }

    @Test
    @DisplayName("G3 跨租户详情：404，不能读到别的租户")
    void g3_crossTenantNotFound() {
        ChangeDtos.SubmitResult submitted = submit("MOVE", LEAF, B);
        try {
            TenantContext.set("T-OTHER");
            BizException ex = catchThrowableOfType(
                    () -> detailService.detail(submitted.changeId()), BizException.class);
            assertThat(ex).isNotNull();
            assertThat(ex.getErrorCode()).isEqualTo(KernelErrorCode.RESOURCE_NOT_FOUND);
        } finally {
            TenantContext.set(TENANT);
        }
    }

    @Test
    @DisplayName("G7 未来生效物化：日志有 MATERIALIZED")
    void g7_materializedLog() {
        ChangeDtos.SubmitResult submitted = submitOn(TOMORROW, "MOVE", LEAF, B);
        executeService.execute(submitted.changeId());
        assertThat(steps(detail(submitted.changeId())))
                .contains("EXECUTING", "EFFECTIVE");

        makeEffectDateDue(submitted.changeId());
        TenantContext.set(TENANT);
        assertThat(materializeTx.materializeOne(TENANT, submitted.changeId())).isEqualTo(1);

        ChangeDetailDtos.Detail detail = detail(submitted.changeId());
        assertThat(detail.status()).isEqualTo("EFFECTIVE");
        assertThat(steps(detail)).contains("MATERIALIZED");
    }

    private ChangeDetailDtos.Detail detail(String changeId) {
        TenantContext.set(TENANT);
        return detailService.detail(changeId);
    }

    private static List<String> steps(ChangeDetailDtos.Detail detail) {
        return detail.logs().stream().map(ChangeDetailDtos.LogEntry::step).toList();
    }
}
