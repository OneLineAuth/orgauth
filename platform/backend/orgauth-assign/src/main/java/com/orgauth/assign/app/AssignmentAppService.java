package com.orgauth.assign.app;

import com.orgauth.assign.domain.Assignment;
import com.orgauth.assign.domain.AssignmentType;
import com.orgauth.assign.infra.AssignmentRepositoryImpl;
import com.orgauth.common.error.AssignErrorCode;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.time.ClockProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * 任职应用服务：事务边界与编排。
 *
 * <p><b>主职唯一的两道防线</b>（这是本类唯一值得细看的地方）：
 * <ol>
 *   <li><b>可读性前置检查</b>：先查一次"当前是否已有主任职"，有就抛 {@code TS-ASG-1001}
 *       并带上冲突信息。目的是让调用方拿到一句人话，而不是 SQLState。</li>
 *   <li><b>数据库 X01 排他约束</b>：前置检查有并发窗口（两人同时提交都查不到对方），
 *       所以真正的裁判是 PG 的 GiST 排他约束。它抛出 23P01 时，这里翻译成同一个业务码。</li>
 * </ol>
 * 两道都要有：只有前置检查 → 并发下会插入两条主职；只有约束 → 用户看到的是数据库异常。</p>
 */
@Service
public class AssignmentAppService {

    private final AssignmentRepositoryImpl repository;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;
    private final com.orgauth.common.audit.AuditTrail auditTrail;
    private final AssignmentSnapshotPublisher snapshotPublisher;
    /** ADR-019 T0：写入侧岗位引用守卫。{@code null} 仅用于存量单测（生产由 Spring 注入）。 */
    private final PositionReferenceGuard positionGuard;

    @Autowired
    public AssignmentAppService(AssignmentRepositoryImpl repository, IdGenerator idGenerator,
                                ClockProvider clock,
                                com.orgauth.common.audit.AuditTrail auditTrail,
                                AssignmentSnapshotPublisher snapshotPublisher,
                                PositionReferenceGuard positionGuard) {
        this.repository = repository;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.auditTrail = auditTrail;
        this.snapshotPublisher = snapshotPublisher;
        this.positionGuard = positionGuard;
    }

    /** 兼容存量单测：不装配岗位守卫（不校验 position_id）。 */
    public AssignmentAppService(AssignmentRepositoryImpl repository, IdGenerator idGenerator,
                                ClockProvider clock,
                                com.orgauth.common.audit.AuditTrail auditTrail,
                                AssignmentSnapshotPublisher snapshotPublisher) {
        this(repository, idGenerator, clock, auditTrail, snapshotPublisher, null);
    }

    /**
     * 字符串版入口（供 api 层使用）。
     *
     * <p>为什么不让 Controller 自己把字符串转成 {@link AssignmentType}：
     * 那会让 {@code api} 包依赖 {@code domain} 包，破坏 A7（api 不得依赖 domain）。
     * 枚举解析属于**入参校验**，本来就应该在应用层做——它也正好能把非法值翻译成业务错误码，
     * 而不是让 IllegalArgumentException 冒到全局处理器变成 500。</p>
     */
    @Transactional
    public AssignmentView create(String partyId, String orgUnitId, String positionId,
                                 String orgNature, String legalEntityId,
                                 boolean primary, String assignmentTypeCode,
                                 Instant effectiveFrom) {
        return create(partyId, orgUnitId, positionId, orgNature, legalEntityId, primary,
                parseType(assignmentTypeCode), effectiveFrom);
    }

    @Transactional
    public AssignmentView update(String assignmentId, String positionId, String legalEntityId,
                                 boolean primary, String assignmentTypeCode, Instant effectiveFrom) {
        return update(assignmentId, positionId, legalEntityId, primary,
                parseType(assignmentTypeCode), effectiveFrom);
    }

    private static AssignmentType parseType(String code) {
        if (code == null || code.isBlank()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "assignment_type 不能为空");
        }
        try {
            return AssignmentType.valueOf(code);
        } catch (IllegalArgumentException e) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "assignment_type 非法：" + code + "（允许 PRIMARY / CONCURRENT）");
        }
    }

    @Transactional
    public AssignmentView create(String partyId, String orgUnitId, String positionId,
                                 String orgNature, String legalEntityId,
                                 boolean primary, AssignmentType assignmentType,
                                 Instant effectiveFrom) {
        if (primary && repository.countActivePrimary(partyId, effectiveFrom) > 0) {
            throw new BizException(AssignErrorCode.PRIMARY_ASSIGNMENT_CONFLICT,
                    "该人员当前已有主任职，不能在同一时段再建第二段主职（party_id=" + partyId + "）");
        }
        // ADR-019 T0：position_id 是引用而不是自由文本。存在 / 同租户 / 启用 / 所属组织一致
        // 四条任一不满足 → 400 并带明确原因；为空仍允许（P3：空 = 无岗位授权来源）。
        if (positionGuard != null) {
            positionId = positionGuard.validateForAssignment(
                    com.orgauth.common.tenant.TenantContext.require(),
                    orgUnitId, positionId);
        }

        Assignment assignment = Assignment.create(
                idGenerator.nextId(), partyId, orgUnitId, positionId,
                orgNature, legalEntityId, primary, assignmentType);

        try {
            Assignment saved = repository.insert(assignment, effectiveFrom);
            snapshotPublisher.publishCreated(saved);
            auditTrail.record("ASSIGNMENT_CREATE", "ASSIGNMENT", saved.getId(), null, null,
                    com.orgauth.common.audit.AuditTrail.diff(
                            "party_id", partyId, "org_unit_id", orgUnitId,
                            "is_primary", primary, "assignment_type", String.valueOf(assignmentType),
                            "effective_from", String.valueOf(effectiveFrom)));
            return AssignmentView.of(saved);
        } catch (DataIntegrityViolationException e) {
            // 并发窗口内被对方抢先：数据库排他约束 X01 兜底，翻译成同一个业务码
            String message = String.valueOf(e.getMostSpecificCause().getMessage());
            if (message.contains("ex_primary_uniq")) {
                throw new BizException(AssignErrorCode.PRIMARY_ASSIGNMENT_CONFLICT,
                        "同一时段已有主任职（数据库排他约束 ex_primary_uniq 拒绝）");
            }
            throw e;
        }
    }

    @Transactional(readOnly = true)
    public AssignmentView get(String assignmentId) {
        return repository.findCurrent(assignmentId)
                .map(AssignmentView::of)
                .orElseThrow(() -> new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                        "任职不存在或当前无有效行：" + assignmentId));
    }

    /**
     * 改岗（业务可变列）：走 {@code closeAndInsert}，即"闭合旧行 + 插入新行"。
     *
     * <p>这是双时态的核心写入姿势：旧版本不会被覆盖，历史可回放。
     * 若改成 {@code UPDATE}，历史任职记录当场消失，而这类错误在功能测试里看不出来。</p>
     */
    @Transactional
    public AssignmentView update(String assignmentId, String positionId, String legalEntityId,
                                 boolean primary, AssignmentType assignmentType, Instant effectiveFrom) {
        Assignment current = repository.findCurrent(assignmentId)
                .orElseThrow(() -> new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                        "任职不存在或已结束：" + assignmentId));

        // ADR-019 D5 / T3：调岗 = 新建任职，禁止原地改 position_id。
        // position 参数在 v1.6 起只能传当前值；改值即视为调岗（旧任职闭合 + 新任职生成）。
        String requestedPosition = positionId == null ? null : positionId.trim();
        if (requestedPosition != null && requestedPosition.isEmpty()) {
            requestedPosition = null;
        }
        if (!java.util.Objects.equals(requestedPosition, current.getPositionId())) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "调岗必须新建任职：不允许原地修改 position_id（当前=" + current.getPositionId()
                            + "，请求=" + requestedPosition + "）；请走调岗接口生成新任职");
        }

        // 从"非主职"改成"主职"时才有冲突风险；保持主职或降为非主职都不需要检查
        if (primary && !current.isPrimary()
                && repository.countActivePrimary(current.getPartyId(), effectiveFrom) > 0) {
            throw new BizException(AssignErrorCode.PRIMARY_ASSIGNMENT_CONFLICT,
                    "该人员当前已有主任职，不能把本段任职改为主职（party_id=" + current.getPartyId() + "）");
        }

        Assignment next = current.withBusinessChange(positionId, legalEntityId, primary, assignmentType);
        try {
            Assignment saved = repository.closeAndInsert(next, effectiveFrom);
            Assignment closed = repository.findVersion(assignmentId, saved.getVersionNo() - 1)
                    .orElseThrow(() -> new IllegalStateException(
                            "改岗后找不到旧版本，无法发布快照事件：" + assignmentId));
            snapshotPublisher.publishChanged(closed, saved);
            auditTrail.record("ASSIGNMENT_UPDATE", "ASSIGNMENT", assignmentId, null, null,
                    com.orgauth.common.audit.AuditTrail.diff(
                            "position_id", positionId, "legal_entity_id", legalEntityId,
                            "is_primary", primary, "assignment_type", String.valueOf(assignmentType),
                            "effective_from", String.valueOf(effectiveFrom)));
            return AssignmentView.of(saved);
        } catch (DataIntegrityViolationException e) {
            String message = String.valueOf(e.getMostSpecificCause().getMessage());
            if (message.contains("ex_primary_uniq")) {
                throw new BizException(AssignErrorCode.PRIMARY_ASSIGNMENT_CONFLICT,
                        "同一时段已有主任职（数据库排他约束 ex_primary_uniq 拒绝）");
            }
            throw e;
        }
    }

    /**
     * 结束任职（离职 / 调出）：走 {@code close}，只闭合 valid_to，不删除任何行。
     *
     * <p>返回体取自"结束前一瞬间"的视图，因此能看到最终的 valid_to —— 
     * 直接返回闭合前的对象会丢失这个信息，前端就没法显示"已于 X 日结束"。</p>
     */
    @Transactional
    public AssignmentView end(String assignmentId, Instant effectiveFrom) {
        Assignment current = repository.findCurrent(assignmentId)
                .orElseThrow(() -> new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                        "任职不存在或已结束：" + assignmentId));

        // 关键：闭合会把这行的 transaction_to 从 infinity 改成"闭合时刻"。
        // 之后回读必须走双轴，且 as_known_at 要**严格早于**闭合时刻：
        // 谓词是 transaction_to > as_known_at（闭开区间），相等就不命中。
        //
        // 坑：不能减 1 纳秒（2026-11-06 实测仍不命中）——PostgreSQL 的 timestamptz
        // 只保留到微秒，纳秒级差值入库后被舍入回同一时刻。减 1 毫秒才可靠。
        Instant knownAtBeforeClose = clock.now().minusMillis(1);

        repository.close(current, effectiveFrom);
        Assignment closed = repository.findVersion(assignmentId, current.getVersionNo())
                .orElseThrow(() -> new IllegalStateException(
                        "离职后找不到被闭合的版本，无法发布快照事件：" + assignmentId));
        snapshotPublisher.publishClosed(closed);
        auditTrail.record("ASSIGNMENT_END", "ASSIGNMENT", assignmentId, null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "party_id", current.getPartyId(),
                        "org_unit_id", current.getOrgUnitId(),
                        "effective_from", String.valueOf(effectiveFrom)));

        return repository.findAsOf(assignmentId, effectiveFrom.minusSeconds(1), knownAtBeforeClose)
                .map(AssignmentView::of)
                .orElseThrow(() -> new IllegalStateException(
                        "结束任职后回读失败（as_of + as_known_at 应能查到闭合前的行）：" + assignmentId));
    }
}
