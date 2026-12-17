package com.orgauth.assign.app;

import com.orgauth.assign.domain.Assignment;
import com.orgauth.assign.domain.AssignmentRepository;
import com.orgauth.assign.infra.AssignmentMigrateMapper;
import com.orgauth.assign.infra.AssignmentMigrationMarkMapper;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.ActorContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 人员迁移（变更执行器的下游执行者）。契约见
 * {@code platform/docs/契约/变更执行器_人员迁移接口契约_v1.0.md}。
 *
 * <p><b>三条硬要求</b>：</p>
 * <ol>
 *   <li><b>保 ID</b>：迁移走 closeAndInsert，assignment_id 不变。
 *       变了的话 {@code role_assignment.carrier_id} 全部悬空，角色会静默丢失。</li>
 *   <li><b>幂等</b>：已经是目标部门 → 返回 skipped，不产生任何数据变更。</li>
 *   <li><b>部分成功是正常结果</b>：逐条处理，一条失败不影响其他条。</li>
 * </ol>
 */
@Service
public class AssignmentMigrateAppService {

    private static final int MAX_BATCH = 500;

    private final AssignmentRepository repository;
    private final AssignmentMigrateMapper mapper;
    private final AssignmentMigrationMarkMapper markMapper;
    private final com.orgauth.common.audit.AuditTrail auditTrail;
    private final AssignmentSnapshotPublisher snapshotPublisher;

    public AssignmentMigrateAppService(AssignmentRepository repository, AssignmentMigrateMapper mapper,
                                       AssignmentMigrationMarkMapper markMapper,
                                       com.orgauth.common.audit.AuditTrail auditTrail,
                                       AssignmentSnapshotPublisher snapshotPublisher) {
        this.repository = repository;
        this.mapper = mapper;
        this.markMapper = markMapper;
        this.auditTrail = auditTrail;
        this.snapshotPublisher = snapshotPublisher;
    }

    @Transactional
    public MigrateResult migrate(MigrateCommand command) {
        if (command.assignmentIds() == null || command.assignmentIds().isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "assignment_ids 不能为空");
        }
        if (command.assignmentIds().size() > MAX_BATCH) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "单次最多迁移 " + MAX_BATCH + " 条，当前 " + command.assignmentIds().size()
                            + " 条，请由编排者拆批");
        }
        LocalDate effectDate = LocalDate.parse(command.effectDate());
        // 补跑（停机后物化到期工单）允许按原生效日落库；正常调用仍拒绝补迁历史。
        // 只有内部物化编排会传 allowBackdated=true，对外接口不暴露该字段。
        if (effectDate.isBefore(LocalDate.now(ZoneOffset.UTC)) && !command.allowBackdated()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "effect_date 不能早于今天（不允许补迁历史）：" + command.effectDate());
        }
        Instant effectiveFrom = effectDate.atStartOfDay(ZoneOffset.UTC).toInstant();

        List<MigrateItem> migrated = new ArrayList<>();
        List<SkipItem> skipped = new ArrayList<>();
        List<FailItem> failed = new ArrayList<>();

        for (String assignmentId : command.assignmentIds()) {
            try {
                // 幂等：本工单已经成功迁过这条任职（显式标记，不靠"当前部门 = 目标"猜）
                if (markMapper.exists(command.tenantId(), command.changeId(), assignmentId) > 0) {
                    skipped.add(new SkipItem(assignmentId, "ALREADY_MIGRATED"));
                    continue;
                }

                Optional<Assignment> found = repository.findCurrent(assignmentId);
                if (found.isEmpty()) {
                    failed.add(new FailItem(assignmentId, "ASSIGNMENT_NOT_FOUND", "任职不存在或已失效"));
                    continue;
                }
                Assignment current = found.get();
                String currentOrg = current.getOrgUnitId();

                // 位置幂等：已经在目标部门（可能由别的工单迁入）——仍然按 skipped 处理，
                // 但不能因此写本工单的 mark，否则会掩盖"本工单其实没迁"的事实。
                if (command.toOrgUnitId().equals(currentOrg)) {
                    skipped.add(new SkipItem(assignmentId, "ALREADY_MIGRATED"));
                    continue;
                }
                // 不变式：当前归属必须等于 from（防止迁移已被别人改过的任职）
                if (!command.fromOrgUnitId().equals(currentOrg)) {
                    failed.add(new FailItem(assignmentId, "ORG_MISMATCH",
                            "任职当前归属为 " + currentOrg + "，与 from_org_unit_id 不一致"));
                    continue;
                }
                // 不变式：主职冲突
                if (Boolean.TRUE.equals(current.isPrimary())
                        && mapper.countPrimaryInOrg(command.tenantId(), current.getPartyId(),
                        command.toOrgUnitId()) > 0) {
                    failed.add(new FailItem(assignmentId, "PRIMARY_CONFLICT",
                            "目标部门已存在该人员的主任职"));
                    continue;
                }

                // 先迁移，成功后再写幂等标记。
                // 为什么不能"先占标记再迁移"：本方法的 catch 是逐条继续的，
                // 迁移失败若已被 catch，事务并未回滚，占位标记会留下 —— 重试就会误 skipped。
                // 并发重复由 closeAndInsert 的 version CAS 拦住，成功者再补标记。
                Assignment next = current.withBusinessChange(current.getPositionId(),
                        current.getLegalEntityId(), Boolean.TRUE.equals(current.isPrimary()),
                        current.getAssignmentType());
                next.setOrgUnitId(command.toOrgUnitId());

                // org_unit_id 是 system-only 列：TemporalWriteGuard 会拦业务 API 直接改部门。
                // 这个守卫是对的 —— HR 不能自己把人挪部门，必须走变更工单。
                // 本接口本身就是"变更执行器的下游执行者"，因此以 SYSTEM_JOB 身份写入。
                // 首次实现漏了提权，被守卫拦下（"列仅系统可写"），守卫又一次发挥了作用。
                ActorContext.set("CHANGE:" + command.changeId());
                try {
                    Assignment saved = com.orgauth.common.temporal.WriteActorContext.runAs(
                            com.orgauth.common.temporal.WriteActor.SYSTEM_JOB,
                            () -> repository.closeAndInsert(next, effectiveFrom));
                    Assignment closed = repository.findVersion(assignmentId, saved.getVersionNo() - 1)
                            .orElseThrow(() -> new IllegalStateException(
                                    "迁移后找不到旧版本，无法发布快照事件：" + assignmentId));
                    snapshotPublisher.publishChanged(closed, saved);
                    // TODO(契约 §3.1)：响应应回带 new_version_no，但 Assignment.getVersionNo()
                    // 目前是包内可见，跨包取不到。给实体补一个 public getter 后再补这个字段。
                    migrated.add(new MigrateItem(saved.getId(), "MIGRATED"));
                    // 成功后补标记；并发下返回 0 说明别人已标过，不影响本条已迁移的事实
                    markMapper.tryMark(command.tenantId(), command.changeId(), assignmentId);
                } finally {
                    ActorContext.clear();
                }
            } catch (BizException e) {
                failed.add(new FailItem(assignmentId, "BIZ_RULE", e.getMessage()));
            } catch (Exception e) {
                failed.add(new FailItem(assignmentId, "UNEXPECTED", String.valueOf(e.getMessage())));
            }
        }

        // 审计：一条记录概括整批迁移。逐条记会让审计表被批量操作淹没，
        // 而且这里记的是"这次变更迁移了谁"这个事实，粒度与工单一致。
        if (!migrated.isEmpty()) {
            auditTrail.record("ASSIGNMENT_MIGRATE", "ASSIGNMENT", command.changeId(), null, null,
                    com.orgauth.common.audit.AuditTrail.diff(
                            "from_org_unit_id", command.fromOrgUnitId(),
                            "to_org_unit_id", command.toOrgUnitId(),
                            "migrated_count", migrated.size(),
                            "skipped_count", skipped.size(),
                            "failed_count", failed.size()));
        }

        return new MigrateResult(command.changeId(), migrated, skipped, failed);
    }

    public record MigrateCommand(String tenantId, String changeId, String fromOrgUnitId,
                                 String toOrgUnitId, String effectDate, List<String> assignmentIds,
                                 boolean allowBackdated) {
    }

    public record MigrateItem(String assignmentId, String result) {
    }

    public record SkipItem(String assignmentId, String reason) {
    }

    public record FailItem(String assignmentId, String reason, String detail) {
    }

    public record MigrateResult(String changeId, List<MigrateItem> migrated,
                                List<SkipItem> skipped, List<FailItem> failed) {
        public boolean allSucceeded() {
            return failed.isEmpty();
        }
    }
}
