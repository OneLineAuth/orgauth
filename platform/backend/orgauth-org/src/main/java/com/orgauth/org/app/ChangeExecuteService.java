package com.orgauth.org.app;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.temporal.WriteActor;
import com.orgauth.common.temporal.WriteActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.org.domain.LifecycleStatus;
import com.orgauth.org.domain.OrgUnit;
import com.orgauth.org.domain.OrgUnitRepository;
import com.orgauth.org.infra.ChangeEventMapper;
import com.orgauth.org.infra.ChangePreviewMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 变更执行：PENDING → EXECUTING → EFFECTIVE。
 *
 * <p>支持 DISSOLVE / MERGE（受限）/ SPLIT / MOVE / LEVEL_CHANGE / ROLLBACK。
 * MOVE 与 LEVEL_CHANGE 都委托 {@link MoveExecutionService} 做整棵子树重写，
 * 本类只负责状态机、校验复核与审计。</p>
 *
 * <p><b>MERGE 为什么是"受限"的</b>：完整的合并要做三件事——闭合源部门、把源部门的下级改挂到载体、
 * 把人员任职迁到载体。后两件在本版本<b>刻意没有实现</b>，遇到就直接阻断并说明原因：</p>
 * <ul>
 *   <li><b>人员迁移</b>要写 {@code orgauth_assign.assignment}，而 ADR-005 禁止跨 schema 写，
 *       ADR-010 只放开了 authz 的跨 schema <b>读</b>。正确做法是由 assign 服务提供迁移接口、
 *       由变更执行器编排（或走事件），这是一条需要先定的集成契约，不是一个能顺手写的 SQL。</li>
 *   <li><b>子树改挂</b>要把整棵子树重算 ltree path 与 depth，中途失败就是脏树，
 *       需要先有"整树快照 + 全量重写 + 校验"的专门实现。</li>
 * </ul>
 * <p>与其把它们写成半成品留在库里，不如明确拒绝：<b>能合并且确实安全的，是"没有人员、没有下级"的部门</b>。</p>
 *
 * <p><b>失败时不落 FAILED</b>：执行抛异常 → 整个事务回滚 → 工单退回 PENDING，HR 可以重试，
 * 不会卡在没人能推进的 EXECUTING 上。真正的失败处理（写 FAILED + 原因 + 人工介入）
 * 需要独立 REQUIRES_NEW 事务，留到变更引擎下一批。</p>
 */
@Service
public class ChangeExecuteService {

    private final ChangeEventMapper mapper;
    private final ChangePreviewService previewService;
    private final ChangePreviewMapper previewMapper;
    private final OrgUnitRepository orgUnitRepository;
    private final com.orgauth.org.infra.AssignMigrationClient migrationClient;
    private final MoveExecutionService moveExecutionService;
    private final com.orgauth.common.id.IdGenerator idGenerator;
    private final com.orgauth.common.audit.AuditTrail auditTrail;
    private final ClockProvider clock;
    private final ChangeExecutionLogWriter executionLogWriter;

    public ChangeExecuteService(ChangeEventMapper mapper, ChangePreviewService previewService,
                                ChangePreviewMapper previewMapper, OrgUnitRepository orgUnitRepository,
                                com.orgauth.org.infra.AssignMigrationClient migrationClient,
                                MoveExecutionService moveExecutionService,
                                com.orgauth.common.id.IdGenerator idGenerator,
                                com.orgauth.common.audit.AuditTrail auditTrail,
                                ClockProvider clock, ChangeExecutionLogWriter executionLogWriter) {
        this.mapper = mapper;
        this.previewService = previewService;
        this.previewMapper = previewMapper;
        this.orgUnitRepository = orgUnitRepository;
        this.migrationClient = migrationClient;
        this.moveExecutionService = moveExecutionService;
        this.idGenerator = idGenerator;
        this.auditTrail = auditTrail;
        this.clock = clock;
        this.executionLogWriter = executionLogWriter;
    }

    @Transactional
    public ChangeDtos.ExecuteResult execute(String changeId) {
        String tenantId = TenantContext.require();
        Map<String, Object> change = loadAndValidate(tenantId, changeId);
        try {
            return executeInternal(tenantId, changeId, change);
        } catch (RuntimeException e) {
            // REQUIRES_NEW 独立事务：业务回滚后，"失败在哪一步"仍要留痕。
            // 失败日志自身写不进去时由 writer 打 error，不替换这里的原始异常。
            executionLogWriter.failed(tenantId, changeId, e);
            throw e;
        }
    }

    /**
     * 只做"工单存在 / 状态 PENDING / 类型受支持"三项前置校验。
     * 放在 try 外面，避免"重复执行一个 EFFECTIVE 工单"也被记成 FAILED。
     */
    private Map<String, Object> loadAndValidate(String tenantId, String changeId) {
        Map<String, Object> change = mapper.selectChange(tenantId, changeId);
        if (change == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "变更不存在：" + changeId);
        }
        String status = str(change, "status");
        if (!"PENDING".equals(status)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "当前状态为 " + status + "，只有 PENDING 的变更可以执行");
        }
        String changeType = str(change, "changeType");
        if (!"DISSOLVE".equals(changeType) && !"MERGE".equals(changeType)
                && !"ROLLBACK".equals(changeType) && !"SPLIT".equals(changeType)
                && !"MOVE".equals(changeType) && !"LEVEL_CHANGE".equals(changeType)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "执行暂支持 DISSOLVE / MERGE / ROLLBACK / SPLIT / MOVE / LEVEL_CHANGE，当前为 " + changeType);
        }
        return change;
    }

    private ChangeDtos.ExecuteResult executeInternal(String tenantId, String changeId,
                                                     Map<String, Object> change) {
        String changeType = str(change, "changeType");
        String targetOrgUnitId = str(change, "targetOrgUnitId");
        String effectDateText = str(change, "effectDate");
        Instant now = clock.now();
        String actorId = ActorContext.current();
        Instant effectiveFrom = LocalDate.parse(effectDateText).atStartOfDay(ZoneOffset.UTC).toInstant();

        // 1) 抢占：PENDING → EXECUTING（带状态条件的更新，天然防并发双执行）
        if (mapper.markExecuting(tenantId, changeId, actorId, now) == 0) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "变更状态已被其他请求改变，请刷新后重试");
        }
        executionLogWriter.info(tenantId, changeId, "EXECUTING", "开始执行",
                Map.of("change_type", changeType));

        List<String> sourceIds = new ArrayList<>();
        List<ChangeDtos.SourceInput> sourceInputs = null;

        // SPLIT 的校验必须在"未来生效提前返回"之前：
        // 未来 SPLIT 执行时虽然不写数据，但必须确认分流方案存在，
        // 否则到期物化会因"没有方案"永远卡住，而 HR 在提交时得不到任何反馈。
        if ("SPLIT".equals(changeType)) {
            // 拆分目标只存在于人员分流方案的 after_state 里，没有单独字段。
            // 执行前的复核要重新算预览，而预览需要 sources —— 因此从方案里推导。
            java.util.Set<String> targets = new java.util.LinkedHashSet<>();
            for (Map<String, Object> item : mapper.selectMemberPlan(tenantId, changeId)) {
                String target = str(item, "targetOrgUnitId");
                if (target != null && !target.isBlank()) {
                    targets.add(target);
                }
            }
            if (targets.isEmpty()) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "该拆分变更没有有效的目标部门（检查人员分流方案），变更仍为 PENDING");
            }
            List<ChangeDtos.SourceInput> inputs = new ArrayList<>();
            for (String target : targets) {
                inputs.add(new ChangeDtos.SourceInput(target, null));
            }
            sourceInputs = inputs;
        }

        // 2) 生效日在未来 → 只定状态，不写组织数据。
        //    为什么不能现在就写：写的话旧版本会被立即事务闭合、新版本要等生效日才有效，
        //    中间这段就出现"没有任何当前版本"的空窗（2026-11-06 实测：详情 404、合并 CAS 失败）。
        //    而 DDL 限制每个实体只能一行事务开口，也不能靠"两行都开着"绕。
        //    所以数据变更推迟到生效日，由 ChangeMaterializer 物化。
        //    MOVE / LEVEL_CHANGE 走单事务物化；SPLIT 走两段式（认领 → 事务外迁人 → 收尾）。
        if (LocalDate.parse(effectDateText).isAfter(LocalDate.now(ZoneOffset.UTC))) {
            mapper.markEffective(tenantId, changeId, actorId, now);
            executionLogWriter.info(tenantId, changeId, "EFFECTIVE", "已定状态，等待到期物化",
                    Map.of("deferred", true, "effect_date", effectDateText));
            auditTrail.record("CHANGE_EXECUTE", "ORG_CHANGE", changeId, null, null,
                    com.orgauth.common.audit.AuditTrail.diff(
                            "change_type", changeType,
                            "deferred", true,
                            "effect_date", effectDateText));
            return new ChangeDtos.ExecuteResult(changeId, "EFFECTIVE", now);
        }

        if ("MERGE".equals(changeType)) {
            for (Map<String, Object> mapping : mapper.selectOrgMappings(tenantId, changeId)) {
                String sourceId = str(mapping, "sourceId");
                if (sourceId != null && !sourceIds.contains(sourceId)) {
                    sourceIds.add(sourceId);
                }
            }
            if (sourceIds.isEmpty()) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "该合并变更没有记录源部门映射，无法执行");
            }
            // 子树改挂（ltree 整树重写）仍未实现，遇到就拒绝；
            // 人员迁移已实现，走 assign 的内部接口，在"数据变更"阶段执行。
            for (String sourceId : sourceIds) {
                int children = previewMapper.countChildren(tenantId, sourceId);
                if (children > 0) {
                    throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                            "源部门仍有 " + children + " 个下级部门。子树改挂需要 ltree 整树重写，"
                                    + "本版本未开放，变更仍为 PENDING");
                }
            }
            sourceInputs = sourceIds.stream().map(id -> new ChangeDtos.SourceInput(id, null)).toList();
        }

        if ("MOVE".equals(changeType) || "LEVEL_CHANGE".equals(changeType)) {
            // 提交时已把"节点 → 新父"落成 mapping；执行时以库里的映射为准，
            // 不能信前端在执行这一刻临时传来的 sources（那等于让 UI 决定数据变更）。
            String newParentId = moveTargetParent(tenantId, changeId, targetOrgUnitId);
            sourceInputs = List.of(new ChangeDtos.SourceInput(newParentId, null));
        }

        // 2) 执行前重算阻断：以当下的组织事实为准（提交时的预览只是当时的快照）。
        //    ROLLBACK 不复算预览：它的语义是"反向合并"，用合并的预览规则会得出相反的结论
        //    （例如回滚时源部门已 DISSOLVED，按合并规则会判 R07 阻断，而回滚恰恰是要恢复它）。
        if (!"ROLLBACK".equals(changeType)) {
            ChangeDtos.PreviewResult preview = previewService.preview(new ChangeDtos.PreviewRequest(
                    changeType, targetOrgUnitId, sourceInputs, effectDateText, changeId));
            if (!preview.blockings().isEmpty()) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "执行前复核未通过（" + preview.blockings().get(0).code() + "）："
                                + preview.blockings().get(0).message() + "，变更仍为 PENDING");
            }
            executionLogWriter.info(tenantId, changeId, "PRECHECK_PASSED", "执行前复核通过",
                    Map.of("blocking_count", 0));
        }

        // 3) 真正的数据变更
        if ("DISSOLVE".equals(changeType)) {
            closeOut(targetOrgUnitId, effectiveFrom);
        } else if ("MERGE".equals(changeType)) {
            for (String sourceId : sourceIds) {
                // 先把人员迁到载体部门（跨服务调用，契约 v1.0 §3）。
                // 顺序很关键：先迁人、再闭合源部门 —— 反过来的话，人员的 org_unit_id
                // 会短暂指向一个已闭合的部门，任何"当前态"查询都会出现悬空。
                List<String> assignmentIds = new ArrayList<>();
                for (Map<String, Object> row : previewMapper.selectActiveAssignments(tenantId, sourceId)) {
                    assignmentIds.add(str(row, "assignmentId"));
                }
                List<String> failures = migrationClient.migrate(
                        tenantId, changeId, sourceId, targetOrgUnitId, effectDateText, assignmentIds);
                if (!failures.isEmpty()) {
                    throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                            "人员迁移未全部成功，变更仍为 PENDING：" + String.join("; ", failures));
                }
                closeOut(sourceId, effectiveFrom);
            }
        } else if ("SPLIT".equals(changeType)) {
            splitOut(tenantId, changeId, targetOrgUnitId, effectDateText, actorId, now);
        } else if ("MOVE".equals(changeType) || "LEVEL_CHANGE".equals(changeType)) {
            String newParentId = moveTargetParent(tenantId, changeId, targetOrgUnitId);
            moveExecutionService.move(targetOrgUnitId, newParentId, effectiveFrom, changeId);
        } else {
            // ROLLBACK：先看原工单是什么类型，再决定反向动作。
            // MOVE 的反向不是"把人迁回去"，而是"把子树搬回上一版本的位置"，
            // 用合并/拆分那套人员迁移会误伤人员任职。
            String parentChangeId = mapper.selectParentChangeId(tenantId, changeId);
            String parentType = parentChangeId == null
                    ? null : mapper.selectChangeType(tenantId, parentChangeId);
            if ("MOVE".equals(parentType) || "LEVEL_CHANGE".equals(parentType)) {
                moveExecutionService.moveBackByHistory(targetOrgUnitId, effectiveFrom, changeId);
            } else if ("SPLIT".equals(parentType)) {
                rollbackSplitOut(tenantId, changeId, parentChangeId, targetOrgUnitId, effectDateText);
            } else {
                // 对每条映射：把人从 source 迁回 target，然后把 target（原被撤销的部门）重新开启。
                List<Map<String, Object>> mappings = mapper.selectOrgMappings(tenantId, changeId);
                if (mappings.isEmpty()) {
                    // DISSOLVE 的回滚：不涉及人员迁移（撤销前提就是部门已空），
                    // 直接把被撤销的部门重新开启即可。
                    reopen(targetOrgUnitId, effectiveFrom);
                }
                for (Map<String, Object> mapping : mappings) {
                    String from = str(mapping, "sourceId");
                    String to = str(mapping, "targetId");
                    List<String> assignmentIds = new ArrayList<>();
                    for (Map<String, Object> row : previewMapper.selectActiveAssignments(tenantId, from)) {
                        assignmentIds.add(str(row, "assignmentId"));
                    }
                    List<String> failures = migrationClient.migrate(
                            tenantId, changeId, from, to, effectDateText, assignmentIds);
                    if (!failures.isEmpty()) {
                        throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                                "回滚时人员迁移未全部成功，变更仍为 PENDING：" + String.join("; ", failures));
                    }
                    reopen(to, effectiveFrom);
                }
            }
        }

        // 4) EXECUTING → EFFECTIVE
        executionLogWriter.info(tenantId, changeId, "DATA_CHANGED", "组织/人员数据已变更",
                Map.of("change_type", changeType));
        mapper.markEffective(tenantId, changeId, actorId, now);

        // 5) 必须同时标记"已物化"：本方法在生效日当天是**立即写数据**的，
        //    如果只改状态不写 materialized_at，物化驱动器下次启动会把它当成
        //    "还没落库"，再执行一遍。DISSOLVE/MERGE 都不是幂等写入，
        //    结果是同一个部门被撤销两次、版本行多出一条（2026-11-06 实测踩过：
        //    回滚恢复后的部门在重启时又被撤销了）。
        mapper.markMaterialized(tenantId, changeId, actorId, now);
        executionLogWriter.info(tenantId, changeId, "EFFECTIVE", "变更已生效",
                Map.of("materialized", true));
        auditTrail.record("CHANGE_EXECUTE", "ORG_CHANGE", changeId, null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "change_type", changeType,
                        "deferred", false,
                        "materialized", true));

        return new ChangeDtos.ExecuteResult(changeId, "EFFECTIVE", now);
    }

    /**
     * 把一个组织闭合为 DISSOLVED 版本。
     *
     * <p>用 closeAndInsert 而不是 close：撤销是"业务状态变更"，不是"实体消失"。
     * lifecycle_status 是 system-only 列，必须提权为 SYSTEM_JOB ——
     * 这正是"变更工单执行器"该有的身份（首次实现没提权，被守卫 409 拦下，守卫是对的）。</p>
     */
    private void closeOut(String orgUnitId, Instant effectiveFrom) {
        OrgUnit unit = orgUnitRepository.findCurrent(orgUnitId)
                .orElseThrow(() -> new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                        "组织不存在或已失效：" + orgUnitId));
        // ⚠️ lifecycleStatus 是枚举：必须转字符串再比（直接 equals 枚举恒为 false）
        String lifecycle = String.valueOf(unit.getLifecycleStatus());
        if (!"NORMAL".equals(lifecycle)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "组织 " + orgUnitId + " 当前为 " + lifecycle + "，只有 NORMAL 状态可以参与变更");
        }
        WriteActorContext.runAs(WriteActor.SYSTEM_JOB,
                () -> orgUnitRepository.closeAndInsert(unit.withLifecycle(LifecycleStatus.DISSOLVED), effectiveFrom));
        // 审计：在 closeAndInsert 之后写，记录的是"实际发生的事实"。
        // 注：它与业务同事务 —— 若审计失败，AuditTrail 内部已吞掉异常，
        // 但 PG 的事务可能已进入 aborted 状态。高合规场景应改为 REQUIRES_NEW 独立事务。
        auditTrail.record("ORG_UNIT_DISSOLVE", "ORG_UNIT", orgUnitId, null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "lifecycle_status", lifecycle, "effective_from", effectiveFrom.toString()));
    }

    /**
     * SPLIT 执行：按人员分流方案逐人迁移，**不闭合原部门**。
     *
     * <p>三个要点（见 SPLIT 执行设计 v1.0）：</p>
     * <ol>
     *   <li><b>没有方案就拒绝</b>：没有 member_plan 的 SPLIT 等于"全员原地不动"，和没拆一样。</li>
     *   <li><b>原部门保留</b>：拆分不是撤销。把人拆走之后部门仍然存在，只是人少了。</li>
     *   <li><b>写映射</b>：回滚要靠它知道"拆出去的人该还给谁"。</li>
     * </ol>
     */
    private void splitOut(String tenantId, String changeId, String sourceOrgUnitId,
                          String effectDateText, String actorId, Instant now) {
        List<Map<String, Object>> plan = mapper.selectMemberPlan(tenantId, changeId);
        if (plan.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "该拆分变更没有人员分流方案（member_plan），不能执行。"
                            + "没有方案的拆分等于全员原地不动，请先补充方案后重新提交");
        }

        // 按目标部门分组，一次调用迁一批（减少跨服务往返）
        Map<String, List<String>> byTarget = new LinkedHashMap<>();
        for (Map<String, Object> item : plan) {
            String target = str(item, "targetOrgUnitId");
            if (target == null || target.isBlank()) {
                continue;
            }
            byTarget.computeIfAbsent(target, k -> new ArrayList<>()).add(str(item, "entityId"));
        }
        if (byTarget.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "人员分流方案里没有任何有效的目标部门");
        }

        for (Map.Entry<String, List<String>> entry : byTarget.entrySet()) {
            List<String> failures = migrationClient.migrate(
                    tenantId, changeId, sourceOrgUnitId, entry.getKey(), effectDateText, entry.getValue());
            if (!failures.isEmpty()) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "拆分迁移未全部成功，变更仍为 PENDING：" + String.join("; ", failures));
            }
            // 映射：source=被拆部门, target=拆分目标（回滚时反向使用）
            mapper.insertMapping(idGenerator.nextId(), tenantId, changeId, "ORG",
                    sourceOrgUnitId, entry.getKey(), actorId, now);
        }
        // 注意：不调用 closeOut —— 拆分后原部门继续存在
        auditTrail.record("ORG_UNIT_SPLIT", "ORG_UNIT", sourceOrgUnitId, null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "migrated_targets", String.join(",", byTarget.keySet()),
                        "migrated_count", plan.size(),
                        "effective_from", effectDateText));
    }

    /**
     * 重新开启一个已撤销的部门（ROLLBACK 用）：闭合 DISSOLVED 版本，插入 NORMAL 版本。
     *
     * <p>与 {@link #closeOut} 对称：撤销是"版本变成 DISSOLVED"，恢复是"版本变回 NORMAL"。
     * 两者都走 closeAndInsert，因此**历史上的每个状态都能查回来**。</p>
     */
    private void reopen(String orgUnitId, Instant effectiveFrom) {
        OrgUnit unit = orgUnitRepository.findCurrent(orgUnitId)
                .orElseThrow(() -> new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                        "组织不存在或已失效：" + orgUnitId));
        String lifecycle = String.valueOf(unit.getLifecycleStatus());
        if ("NORMAL".equals(lifecycle)) {
            return;   // 已经是开启状态（幂等）
        }
        WriteActorContext.runAs(WriteActor.SYSTEM_JOB,
                () -> orgUnitRepository.closeAndInsert(unit.withLifecycle(LifecycleStatus.NORMAL), effectiveFrom));
        auditTrail.record("ORG_UNIT_REOPEN", "ORG_UNIT", orgUnitId, null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "lifecycle_status", lifecycle, "new_status", "NORMAL",
                        "effective_from", effectiveFrom.toString()));
    }

    /**
     * SPLIT 回滚：只把"原工单确实迁过、且当前仍在拆分目标部门"的人迁回原部门。
     *
     * <p><b>为什么不能复用 MERGE 的通用分支</b>：那个分支会把目标部门的<b>全部</b>在职人员迁回。
     * 拆分目标在拆分前可能本来就有自己的员工，全员迁回会把这些无关人员一起拖走。
     * 这里用 {@code assignment_migration_mark} 精确定位迁移名单。</p>
     *
     * <p>原部门不闭合，所以不需要 reopen；人员迁回后原部门仍是 NORMAL。</p>
     */
    private void rollbackSplitOut(String tenantId, String rollbackChangeId, String originalChangeId,
                                  String sourceOrgId, String effectDateText) {
        // 回迁目标（原部门）必须仍然可用：拆分后它可能已被别的工单撤销/冻结。
        Map<String, Object> source = previewMapper.selectOrgUnit(tenantId, sourceOrgId);
        if (source == null || !"NORMAL".equals(str(source, "lifecycleStatus"))) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "原部门当前不是 NORMAL，不能作为回迁目标：" + sourceOrgId
                            + "（当前=" + (source == null ? "不存在" : str(source, "lifecycleStatus")) + "）");
        }

        List<Map<String, Object>> marked = previewMapper.selectSplitRollbackAssignments(
                tenantId, originalChangeId);
        if (marked.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "找不到原拆分工单的迁移标记（或迁移人员已不在拆分目标部门），无法安全回滚；"
                            + "拒绝把目标部门全员迁回（会误伤原有人员），请人工核对 assignment_migration_mark");
        }

        Map<String, List<String>> byTarget = new LinkedHashMap<>();
        for (Map<String, Object> row : marked) {
            String targetOrgId = str(row, "targetOrgUnitId");
            String assignmentId = str(row, "assignmentId");
            if (targetOrgId == null || targetOrgId.isBlank()
                    || assignmentId == null || assignmentId.isBlank()) {
                continue;
            }
            byTarget.computeIfAbsent(targetOrgId, k -> new ArrayList<>()).add(assignmentId);
        }
        if (byTarget.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "原拆分工单没有可回迁的任职，无法生成有效回滚");
        }

        boolean backdated = LocalDate.parse(effectDateText)
                .isBefore(LocalDate.now(ZoneOffset.UTC));
        int restored = 0;
        for (Map.Entry<String, List<String>> group : byTarget.entrySet()) {
            List<String> failures = migrationClient.migrate(
                    tenantId, rollbackChangeId, group.getKey(), sourceOrgId,
                    effectDateText, group.getValue(), backdated);
            if (!failures.isEmpty()) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "拆分回滚人员迁移未全部成功，变更仍为 PENDING："
                                + String.join("; ", failures));
            }
            restored += group.getValue().size();
        }

        auditTrail.record("ORG_UNIT_SPLIT_ROLLBACK", "ORG_UNIT", sourceOrgId, null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "change_id", rollbackChangeId,
                        "original_change_id", originalChangeId,
                        "restored_count", restored,
                        "effect_date", effectDateText));
    }

    /** 从落库映射里取"搬迁目标父部门"（source=被搬节点, target=新父）。 */
    private String moveTargetParent(String tenantId, String changeId, String movedId) {
        String newParentId = mapper.selectOrgMappingTarget(tenantId, changeId, movedId);
        if (newParentId == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "该搬迁变更没有记录新父部门映射，无法执行（change_id=" + changeId + "）");
        }
        return newParentId;
    }

    private static String str(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v == null) {
            v = row.get(key.toLowerCase());
        }
        return v == null ? null : String.valueOf(v);
    }
}
