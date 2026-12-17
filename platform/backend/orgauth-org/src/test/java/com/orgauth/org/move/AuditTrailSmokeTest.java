package com.orgauth.org.move;

import com.orgauth.contract.org.CreateOrgUnitRequest;
import com.orgauth.contract.org.OrgUnitResponse;
import com.orgauth.contract.org.UpdateOrgUnitRequest;
import com.orgauth.org.app.ChangeDtos;
import com.orgauth.org.app.OrgHierarchyAppService;
import com.orgauth.org.app.OrgUnitAppService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 审计写入点烟测（org 域）：不只验证"代码里调了 AuditTrail"，
 * 而是真实写库后查 {@code orgauth_core.audit_log}。
 */
class AuditTrailSmokeTest extends AbstractMoveIT {

    @Autowired
    OrgUnitAppService orgUnitService;

    @Autowired
    OrgHierarchyAppService hierarchyService;

    @Test
    @DisplayName("AUDIT-ORG 建/改/挂载/变更提交执行/回滚/直接撤销 都落 audit_log")
    void orgAuditPointsWriteRows() {
        String suffix = String.valueOf(System.nanoTime());
        LocalDate today = LocalDate.now(ZoneOffset.UTC);

        OrgUnitResponse created = orgUnitService.create(new CreateOrgUnitRequest(
                "AUD-" + suffix, "审计烟测部门", "EMPLOYMENT", ROOT, "ADMIN",
                null, today, Map.of()));
        String nodeId = created.orgUnitId();
        // 2026-11-19：create 已在同一事务里写 org_hierarchy（可见于任何视图树），
        // 不能再手工 attach —— 否则会撞 uk_org_hierarchy_current（同视图重复挂载）。
        // ORG_HIERARCHY_ATTACH 审计仍由 create 写入，下面的断言不变。

        orgUnitService.update(nodeId, new UpdateOrgUnitRequest("审计烟测部门-改", Map.of()));

        // 立即生效的 MOVE：执行时写 CHANGE_SUBMIT / CHANGE_EXECUTE / ORG_HIERARCHY_MOVE
        ChangeDtos.SubmitResult moved = submitAndExecute("MOVE", LEAF, B);
        // 原单已物化，允许生成回滚单 → CHANGE_ROLLBACK_CREATE
        ChangeDtos.SubmitResult rollback = rollbackService.createRollback(moved.changeId(), null);
        assertThat(rollback.status()).isEqualTo("PENDING");

        // 直接撤销：ORG_UNIT_DISSOLVE_DIRECT
        orgUnitService.dissolve(nodeId, Instant.now());

        List<String> actions = jdbc.queryForList("""
                SELECT action_type FROM orgauth_core.audit_log
                WHERE tenant_id = ?
                ORDER BY created_at, log_id
                """, String.class, TENANT);

        assertThat(actions).contains(
                "ORG_UNIT_CREATE",
                "ORG_UNIT_UPDATE",
                "ORG_HIERARCHY_ATTACH",
                "CHANGE_SUBMIT",
                "CHANGE_EXECUTE",
                "ORG_HIERARCHY_MOVE",
                "CHANGE_ROLLBACK_CREATE",
                "ORG_UNIT_DISSOLVE_DIRECT");

        Map<String, Object> createRow = jdbc.queryForMap("""
                SELECT operator_id, row_diff::text AS "rowDiff"
                FROM orgauth_core.audit_log
                WHERE tenant_id = ? AND action_type = 'ORG_UNIT_CREATE' AND entity_id = ?
                ORDER BY created_at DESC LIMIT 1
                """, TENANT, nodeId);
        assertThat(createRow.get("operator_id")).isEqualTo("IT-MOVE");
        assertThat(createRow.get("rowDiff")).isNotNull();
    }
}
