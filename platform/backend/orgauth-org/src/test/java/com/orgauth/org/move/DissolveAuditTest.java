package com.orgauth.org.move;

import com.orgauth.common.tenant.TenantContext;
import com.orgauth.org.app.ChangeDtos;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DISSOLVE / REOPEN 审计写入点（变更执行路径，不是直接撤销）。
 */
class DissolveAuditTest extends AbstractMoveIT {

    @Test
    @DisplayName("AUDIT-DISSOLVE 变更撤销与回滚重开都写 audit_log")
    void dissolveAndReopenWriteAudit() {
        ChangeDtos.SubmitResult dissolved = submitAndExecute("DISSOLVE", LEAF);
        assertThat(lifecycleOf(LEAF)).isEqualTo("DISSOLVED");
        assertThat(auditActions()).contains("ORG_UNIT_DISSOLVE");

        TenantContext.set(TENANT);
        ChangeDtos.SubmitResult rollback = rollbackService.createRollback(
                dissolved.changeId(), EFFECT_DATE);
        TenantContext.set(TENANT);
        executeService.execute(rollback.changeId());

        assertThat(lifecycleOf(LEAF)).isEqualTo("NORMAL");
        assertThat(auditActions()).contains("ORG_UNIT_REOPEN");
        assertHierarchyIntegrity();
    }
}
