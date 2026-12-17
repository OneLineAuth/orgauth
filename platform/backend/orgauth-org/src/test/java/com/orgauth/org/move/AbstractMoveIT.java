package com.orgauth.org.move;

import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.org.OrgApplication;
import com.orgauth.org.app.ChangeDtos;
import com.orgauth.org.app.ChangeExecuteService;
import com.orgauth.org.app.ChangePreviewService;
import com.orgauth.org.app.ChangeRollbackService;
import com.orgauth.org.app.ChangeSubmitService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MOVE 执行集成测试基类。
 *
 * <p><b>为什么要连真库</b>：MOVE 的实现对象是 ltree path / depth / 双时态版本链，
 * 这些行为在 H2 或 mock 上都不成立。测试必须打 PostgreSQL，才能验证
 * "旧版本被闭合、新版本仍为 infinity、子树每一行的 path 都重写"。</p>
 *
 * <p><b>为什么用独立库 orgauth_move_it</b>：见 application-move-it.yml。
 * 基类在每个用例前重建租户 T-MOVE-IT 的整棵树，用例之间互不影响。</p>
 */
@SpringBootTest(classes = OrgApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("move-it")
@EnabledIfSystemProperty(named = "orgauth.move.it", matches = "true")
abstract class AbstractMoveIT {

    static final String TENANT = "T-MOVE-IT";
    static final String VIEW_ID = "V-MOVE-ADMIN";

    /** 固定树：ROOT ─┬─ A ─┬─ LEAF
     *                    │     ├─ A1 ── A11
     *                    │     └─ A2
     *                    ├─ B
     *                    ├─ P4 ─┬─ C41
     *                    │      └─ C42
     *                    └─ P5 ── C51 ── C511 */
    static final String ROOT = "910000000000000001";
    static final String A = "910000000000000002";
    static final String B = "910000000000000003";
    static final String LEAF = "910000000000000004";
    static final String A1 = "910000000000000005";
    static final String A11 = "910000000000000006";
    static final String A2 = "910000000000000007";
    static final String P4 = "910000000000000008";
    static final String C41 = "910000000000000009";
    static final String C42 = "910000000000000010";
    static final String P5 = "910000000000000011";
    static final String C51 = "910000000000000012";
    static final String C511 = "910000000000000013";

    static final String EFFECT_DATE = LocalDate.now(ZoneOffset.UTC).toString();

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ChangeSubmitService submitService;

    @Autowired
    ChangeExecuteService executeService;

    @Autowired
    ChangePreviewService previewService;

    @Autowired
    ChangeRollbackService rollbackService;

    @BeforeEach
    void resetFixture() {
        TenantContext.set(TENANT);
        ActorContext.set("IT-MOVE");

        deleteFixture();
        jdbc.update("INSERT INTO orgauth_core.tenant (tenant_id, tenant_name) VALUES (?, ?)",
                TENANT, "MOVE IT Tenant");
        ensureTenantRoot();
        jdbc.update("""
                INSERT INTO orgauth_org.org_view_definition
                    (view_id, tenant_id, view_code, view_name)
                VALUES (?, ?, 'ADMIN', '行政视图')
                """, VIEW_ID, TENANT);

        orgUnit(ROOT, "M-ROOT", "根");
        orgUnit(A, "M-A", "A 部门");
        orgUnit(B, "M-B", "B 部门");
        orgUnit(LEAF, "M-LEAF", "叶子");
        orgUnit(A1, "M-A1", "A1 部门");
        orgUnit(A11, "M-A11", "A11 部门");
        orgUnit(A2, "M-A2", "A2 部门");
        orgUnit(P4, "M-P4", "P4 部门");
        orgUnit(C41, "M-C41", "C41 部门");
        orgUnit(C42, "M-C42", "C42 部门");
        orgUnit(P5, "M-P5", "P5 部门");
        orgUnit(C51, "M-C51", "C51 部门");
        orgUnit(C511, "M-C511", "C511 部门");

        hierarchy(ROOT, null, ROOT, ROOT, 1);
        hierarchy(A, ROOT, A, ROOT + "." + A, 2);
        hierarchy(B, ROOT, B, ROOT + "." + B, 2);
        hierarchy(LEAF, A, LEAF, ROOT + "." + A + "." + LEAF, 3);
        hierarchy(A1, A, A1, ROOT + "." + A + "." + A1, 3);
        hierarchy(A11, A1, A11, ROOT + "." + A + "." + A1 + "." + A11, 4);
        hierarchy(A2, A, A2, ROOT + "." + A + "." + A2, 3);
        hierarchy(P4, ROOT, P4, ROOT + "." + P4, 2);
        hierarchy(C41, P4, C41, ROOT + "." + P4 + "." + C41, 3);
        hierarchy(C42, P4, C42, ROOT + "." + P4 + "." + C42, 3);
        hierarchy(P5, ROOT, P5, ROOT + "." + P5, 2);
        hierarchy(C51, P5, C51, ROOT + "." + P5 + "." + C51, 3);
        hierarchy(C511, C51, C511, ROOT + "." + P5 + "." + C51 + "." + C511, 4);
    }

    @AfterEach
    void clearContext() {
        // ADR-015：IT 不经 outbox 消费者，补投影快照，保证跑完 IT 后 verify.sql 的
        // “快照缺行数=0”仍成立（只写 authz 快照，不写 org_isolation_membership）。
        syncIsolationSnapshots();
        TenantContext.clear();
        ActorContext.clear();
    }

    /* ============================ 提交 / 执行 ============================ */

    ChangeDtos.SubmitResult submit(String type, String target, String... sources) {
        return submitOn(EFFECT_DATE, type, target, sources);
    }

    ChangeDtos.SubmitResult submitOn(String effectDate, String type, String target, String... sources) {
        List<ChangeDtos.SourceInput> inputs = new ArrayList<>();
        for (String source : sources) {
            inputs.add(new ChangeDtos.SourceInput(source, null));
        }
        return submitService.submit(new ChangeDtos.SubmitRequest(type, target, inputs, effectDate, null));
    }

    /** SPLIT 提交：人员分流方案必须随提交落库，执行/物化时只认这份方案。 */
    ChangeDtos.SubmitResult submitSplitOn(String effectDate, String source,
                                          List<ChangeDtos.MemberPlanItem> plan, String... targets) {
        List<ChangeDtos.SourceInput> inputs = new ArrayList<>();
        for (String target : targets) {
            inputs.add(new ChangeDtos.SourceInput(target, null));
        }
        return submitService.submit(new ChangeDtos.SubmitRequest(
                "SPLIT", source, inputs, effectDate, plan));
    }

    ChangeDtos.SubmitResult submitAndExecute(String type, String target, String... sources) {
        ChangeDtos.SubmitResult submitted = submit(type, target, sources);
        executeService.execute(submitted.changeId());
        return submitted;
    }

    /* ============================ 查询辅助 ============================ */

    Map<String, Object> currentHierarchy(String childId) {
        return jdbc.queryForMap("""
                SELECT hierarchy_id AS "hierarchyId", parent_id AS "parentId", child_id AS "childId",
                       path::text AS "path", depth, version_no AS "versionNo",
                       transaction_to::text AS "transactionTo", valid_to::text AS "validTo",
                       record_status AS "recordStatus"
                FROM orgauth_org.org_hierarchy
                WHERE tenant_id = ? AND view_id = ? AND child_id = ?
                  AND transaction_to = 'infinity'::timestamptz
                """, TENANT, VIEW_ID, childId);
    }

    List<Map<String, Object>> allHierarchyVersions(String childId) {
        return jdbc.queryForList("""
                SELECT version_no AS "versionNo", parent_id AS "parentId",
                       path::text AS "path", depth,
                       transaction_to::text AS "transactionTo", valid_to::text AS "validTo"
                FROM orgauth_org.org_hierarchy
                WHERE tenant_id = ? AND view_id = ? AND child_id = ?
                ORDER BY version_no
                """, TENANT, VIEW_ID, childId);
    }

    String pathOf(String childId) {
        return jdbc.queryForObject("""
                SELECT path::text FROM orgauth_org.org_hierarchy
                WHERE tenant_id = ? AND view_id = ? AND child_id = ?
                  AND transaction_to = 'infinity'::timestamptz
                """, String.class, TENANT, VIEW_ID, childId);
    }

    int depthOf(String childId) {
        return jdbc.queryForObject("""
                SELECT depth FROM orgauth_org.org_hierarchy
                WHERE tenant_id = ? AND view_id = ? AND child_id = ?
                  AND transaction_to = 'infinity'::timestamptz
                """, Integer.class, TENANT, VIEW_ID, childId);
    }

    int rowCount() {
        return jdbc.queryForObject(
                "SELECT count(*) FROM orgauth_org.org_hierarchy WHERE tenant_id = ?",
                Integer.class, TENANT);
    }

    /** 全表快照：T2/T3/T7/T9 的"零变更"必须用它比对，不能只看异常是否抛出。 */
    List<String> hierarchySnapshot() {
        return jdbc.queryForList("""
                SELECT hierarchy_id || '|' || version_no || '|' || path::text || '|' || depth
                       || '|' || COALESCE(parent_id, '') || '|' || transaction_to::text
                       || '|' || valid_to::text AS "row"
                FROM orgauth_org.org_hierarchy
                WHERE tenant_id = ?
                ORDER BY hierarchy_id, version_no
                """, String.class, TENANT);
    }

    String changeStatus(String changeId) {
        return jdbc.queryForObject(
                "SELECT status FROM orgauth_org.org_change_event WHERE tenant_id = ? AND change_id = ?",
                String.class, TENANT, changeId);
    }

    /** 物化时间戳非空 = 变更已真正落库（物化驱动器不会再处理）。 */
    boolean isMaterialized(String changeId) {
        java.sql.Timestamp materializedAt = jdbc.queryForObject("""
                SELECT materialized_at FROM orgauth_org.org_change_event
                WHERE tenant_id = ? AND change_id = ?
                """, java.sql.Timestamp.class, TENANT, changeId);
        return materializedAt != null;
    }

    /** 租约非空 = 某实例正在物化（或进程崩溃后尚未过期）。 */
    boolean isMaterializing(String changeId) {
        java.sql.Timestamp materializingAt = jdbc.queryForObject("""
                SELECT materializing_at FROM orgauth_org.org_change_event
                WHERE tenant_id = ? AND change_id = ?
                """, java.sql.Timestamp.class, TENANT, changeId);
        return materializingAt != null;
    }

    void clearMaterializing(String changeId) {
        jdbc.update("""
                UPDATE orgauth_org.org_change_event
                   SET materializing_at = NULL
                 WHERE tenant_id = ? AND change_id = ?
                """, TENANT, changeId);
    }

    String lifecycleOf(String orgUnitId) {
        return jdbc.queryForObject("""
                SELECT lifecycle_status FROM orgauth_org.org_unit
                WHERE tenant_id = ? AND org_unit_id = ?
                  AND transaction_to = 'infinity'::timestamptz
                """, String.class, TENANT, orgUnitId);
    }

    /** 审计写入点烟测用：当前租户已落库的 audit action。 */
    List<String> auditActions() {
        return jdbc.queryForList("""
                SELECT action_type FROM orgauth_core.audit_log
                WHERE tenant_id = ?
                ORDER BY created_at, log_id
                """, String.class, TENANT);
    }

    /** 把生效日改到今天，模拟"时间到了"，让物化驱动器下一轮能扫到。 */
    void makeEffectDateDue(String changeId) {
        makeEffectDate(changeId, EFFECT_DATE);
    }

    /** 指定生效日（补跑测试用：改成昨天，验证 allow_backdated）。 */
    void makeEffectDate(String changeId, String date) {
        jdbc.update("""
                UPDATE orgauth_org.org_change_event
                   SET effect_date = ?::date
                 WHERE tenant_id = ? AND change_id = ?
                """, date, TENANT, changeId);
    }

    int mappingCount(String changeId) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM orgauth_org.org_change_mapping
                WHERE tenant_id = ? AND change_id = ?
                """, Integer.class, TENANT, changeId);
    }

    /** 直接落一张 PENDING 工单（绕过提交时的预览），用来测执行期的二次校验。 */
    String insertPendingChange(String type, String target, String newParent) {
        String changeId = "C-" + System.nanoTime();
        jdbc.update("""
                INSERT INTO orgauth_org.org_change_event
                    (change_id, tenant_id, change_no, change_type, target_scope,
                     target_org_unit_id, status, effect_date, operator_id,
                     created_by, created_at, updated_by, updated_at)
                VALUES (?, ?, ?, ?, 'ORG', ?, 'PENDING', ?::date, 'IT-MOVE',
                        'IT-MOVE', now(), 'IT-MOVE', now())
                """, changeId, TENANT, "CHG-IT-" + changeId, type, target, EFFECT_DATE);
        if (newParent != null) {
            jdbc.update("""
                    INSERT INTO orgauth_org.org_change_mapping
                        (mapping_id, tenant_id, change_id, entity_type, source_id, target_id,
                         created_by, created_at, updated_by, updated_at)
                    VALUES (?, ?, ?, 'ORG', ?, ?, 'IT-MOVE', now(), 'IT-MOVE', now())
                    """, "M-" + changeId, TENANT, changeId, target, newParent);
        }
        return changeId;
    }

    /* ============================ 树完整性校验 ============================ */

    /**
     * 等价于 sql/checks/hierarchy_integrity.sql 的 H1–H5。
     * MOVE 之后每个用例都应调用；任何一项非 0 都是脏树。
     */
    void assertHierarchyIntegrity() {
        assertThat(count("""
                SELECT count(*) FROM orgauth_org.org_hierarchy h
                WHERE h.tenant_id = ? AND h.transaction_to = 'infinity'::timestamptz
                  AND subpath(h.path, nlevel(h.path) - 1, 1)::text <> h.child_id
                """)).as("H1 path 末尾 label 必须等于 child_id").isZero();

        assertThat(count("""
                SELECT count(*) FROM orgauth_org.org_hierarchy h
                WHERE h.tenant_id = ? AND h.transaction_to = 'infinity'::timestamptz
                  AND h.depth <> nlevel(h.path)
                """)).as("H2 depth 必须等于 nlevel(path)").isZero();

        assertThat(count("""
                SELECT count(*) FROM (
                    SELECT 1 FROM orgauth_org.org_hierarchy h
                    WHERE h.tenant_id = ? AND h.transaction_to = 'infinity'::timestamptz
                    GROUP BY h.tenant_id, h.view_id, h.path
                    HAVING count(*) > 1
                ) d
                """)).as("H3 同一视图下不允许 path 重复").isZero();

        assertThat(count("""
                SELECT count(*) FROM orgauth_org.org_hierarchy c
                WHERE c.tenant_id = ? AND c.transaction_to = 'infinity'::timestamptz
                  AND c.parent_id IS NOT NULL
                  AND NOT EXISTS (
                      SELECT 1 FROM orgauth_org.org_hierarchy p
                      WHERE p.transaction_to = 'infinity'::timestamptz
                        AND p.tenant_id = c.tenant_id
                        AND p.view_id = c.view_id
                        AND p.child_id = c.parent_id
                  )
                """)).as("H4 父节点必须存在且在同一视图内").isZero();

        assertThat(count("""
                SELECT count(*) FROM orgauth_org.org_hierarchy c
                JOIN orgauth_org.org_hierarchy p
                  ON p.tenant_id = c.tenant_id
                 AND p.view_id = c.view_id
                 AND p.child_id = c.parent_id
                 AND p.transaction_to = 'infinity'::timestamptz
                WHERE c.tenant_id = ?
                  AND c.transaction_to = 'infinity'::timestamptz
                  AND c.parent_id IS NOT NULL
                  AND NOT (c.path <@ p.path)
                """)).as("H5 子 path 必须位于父 path 之下").isZero();
    }

    private int count(String sql) {
        Integer value = jdbc.queryForObject(sql, Integer.class, TENANT);
        return value == null ? 0 : value;
    }

    /* ============================ 造数 ============================ */

    /**
     * ADR-015 / V26：MOVE 夹具的租户也要有 ROOT 隔离单元。
     *
     * <p>与 {@code platform/sql/ops/ensure-tenant-root.sql} 同一口径：已存在则跳过。
     * 集中放在夹具重置处，避免每个 MOVE 用例各写一遍。</p>
     */
    private void ensureTenantRoot() {
        jdbc.update("""
                INSERT INTO orgauth_org.isolation_unit
                    (isolation_unit_id, tenant_id, unit_code, unit_name,
                     parent_unit_id, path, depth, is_root, is_active)
                SELECT ?, ?, 'ROOT', '隔离根单元', NULL, 'ROOT'::ltree, 1, TRUE, TRUE
                 WHERE NOT EXISTS (
                       SELECT 1 FROM orgauth_org.isolation_unit
                        WHERE tenant_id = ? AND is_root)
                ON CONFLICT DO NOTHING
                """, "IU-ROOT-" + TENANT, TENANT, TENANT);
    }

    /** 与 outbox 消费者同口径：把当前归属投影为 authz 当前快照（测试专用，不写归属表）。 */
    private void syncIsolationSnapshots() {
        jdbc.update("""
                INSERT INTO orgauth_authz.authz_org_isolation_snapshot
                    (tenant_id, org_unit_id, version_no, isolation_unit_id, isolation_path,
                     record_status, valid_from, valid_to,
                     transaction_from, transaction_to, source_message_id, synced_at)
                SELECT m.tenant_id, m.org_unit_id, u.version_no, m.isolation_unit_id, iu.path,
                       m.record_status, m.valid_from, m.valid_to,
                       now(), 'infinity'::timestamptz, NULL, now()
                  FROM orgauth_org.org_isolation_membership m
                  JOIN orgauth_org.org_unit u
                    ON u.tenant_id = m.tenant_id
                   AND u.org_unit_id = m.org_unit_id
                   AND u.transaction_to = 'infinity'::timestamptz
                  JOIN orgauth_org.isolation_unit iu
                    ON iu.tenant_id = m.tenant_id
                   AND iu.isolation_unit_id = m.isolation_unit_id
                 WHERE m.tenant_id = ?
                   AND m.transaction_to = 'infinity'::timestamptz
                   AND NOT EXISTS (
                         SELECT 1 FROM orgauth_authz.authz_org_isolation_snapshot s
                          WHERE s.tenant_id = m.tenant_id
                            AND s.org_unit_id = m.org_unit_id
                            AND s.transaction_to = 'infinity'::timestamptz)
                ON CONFLICT DO NOTHING
                """, TENANT);
    }

    private void orgUnit(String id, String code, String name) {
        jdbc.update("""
                INSERT INTO orgauth_org.org_unit
                    (org_unit_id, tenant_id, org_code, org_name, org_nature, lifecycle_status,
                     ext, record_status, version_no, valid_from, valid_to,
                     transaction_from, transaction_to, created_by, created_at, updated_by, updated_at)
                VALUES (?, ?, ?, ?, 'EMPLOYMENT', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1,
                        '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity',
                        'IT-MOVE', now(), 'IT-MOVE', now())
                """, id, TENANT, code, name);
    }

    /** SPLIT 物化测试用：人员主体（assignment 有 party 外键）。 */
    void party(String id, String code, String name) {
        jdbc.update("""
                INSERT INTO orgauth_core.party
                    (party_id, tenant_id, party_code, party_type, name, is_active,
                     created_by, created_at, updated_by, updated_at)
                VALUES (?, ?, ?, 'PERSON', ?, TRUE, 'IT-MOVE', now(), 'IT-MOVE', now())
                """, id, TENANT, code, name);
    }

    /** SPLIT 物化测试用：源部门下一条主任职（当前有效）。 */
    void assignment(String id, String partyId, String orgUnitId) {
        jdbc.update("""
                INSERT INTO orgauth_assign.assignment
                    (assignment_id, tenant_id, party_id, org_unit_id, org_nature,
                     is_primary, assignment_type, record_status, version_no,
                     valid_from, valid_to, transaction_from, transaction_to,
                     created_by, created_at, updated_by, updated_at)
                VALUES (?, ?, ?, ?, 'EMPLOYMENT', TRUE, 'PRIMARY', 'ACTIVE', 1,
                        '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity',
                        'IT-MOVE', now(), 'IT-MOVE', now())
                """, id, TENANT, partyId, orgUnitId);
    }

    /** 模拟 assign 已经迁移成功：当前任职落在目标部门（测试用，直接改当前行）。 */
    void moveAssignmentTo(String assignmentId, String orgUnitId) {
        jdbc.update("""
                UPDATE orgauth_assign.assignment
                   SET org_unit_id = ?
                 WHERE tenant_id = ? AND assignment_id = ?
                   AND transaction_to = 'infinity'::timestamptz
                """, orgUnitId, TENANT, assignmentId);
    }

    /** 模拟 assign 写下的幂等标记（真实链路由 AssignMigrationMarkMapper 写）。 */
    void markMigrated(String changeId, String assignmentId) {
        jdbc.update("""
                INSERT INTO orgauth_assign.assignment_migration_mark
                    (tenant_id, change_id, assignment_id, migrated_at)
                VALUES (?, ?, ?, now())
                """, TENANT, changeId, assignmentId);
    }

    private void hierarchy(String hierarchyId, String parentId, String childId, String path, int depth) {
        jdbc.update("""
                INSERT INTO orgauth_org.org_hierarchy
                    (hierarchy_id, tenant_id, view_id, parent_id, child_id, path, depth,
                     record_status, version_no, valid_from, valid_to,
                     transaction_from, transaction_to, created_by, created_at, updated_by, updated_at)
                VALUES (?, ?, ?, ?, ?, ?::ltree, ?, 'ACTIVE', 1,
                        '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity',
                        'IT-MOVE', now(), 'IT-MOVE', now())
                """, hierarchyId, TENANT, VIEW_ID, parentId, childId, path, depth);
    }

    private void deleteFixture() {
        // outbox 事件属于 TD-007 快照链路，测试后清理（FK 指向 tenant）
        jdbc.update("DELETE FROM orgauth_core.outbox_message WHERE tenant_id = ?", TENANT);
        // SPLIT 物化测试会造任职与人员；先清子表再清 party
        jdbc.update("DELETE FROM orgauth_assign.assignment_migration_mark WHERE tenant_id = ?", TENANT);
        jdbc.update("DELETE FROM orgauth_assign.assignment WHERE tenant_id = ?", TENANT);
        jdbc.update("DELETE FROM orgauth_core.party WHERE tenant_id = ?", TENANT);
        // ADR-015：归属/快照先删，否则 isolation_unit 的 tenant 外键会挡住租户清理。
        // org_isolation_membership 以逻辑外键引用 org_unit，必须先于 isolation_unit 删除。
        jdbc.update("DELETE FROM orgauth_authz.authz_org_isolation_snapshot WHERE tenant_id = ?", TENANT);
        jdbc.update("DELETE FROM orgauth_org.org_isolation_membership WHERE tenant_id = ?", TENANT);
        jdbc.update("DELETE FROM orgauth_org.isolation_unit WHERE tenant_id = ?", TENANT);
        for (String table : Arrays.asList(
                "orgauth_org.org_change_execution_log",
                "orgauth_org.org_change_impact_item",
                "orgauth_org.org_change_mapping",
                "orgauth_org.org_change_event",
                "orgauth_org.org_hierarchy",
                "orgauth_org.org_unit")) {
            jdbc.update("DELETE FROM " + table + " WHERE tenant_id = ?", TENANT);
        }
        jdbc.update("DELETE FROM orgauth_org.org_view_definition WHERE tenant_id = ?", TENANT);
        jdbc.update("DELETE FROM orgauth_core.tenant WHERE tenant_id = ?", TENANT);
    }
}
