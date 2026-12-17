package com.orgauth.org.app;

import com.orgauth.common.error.ChangeErrorCode;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.contract.change.ChangeConflictData;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.org.infra.ChangeEventMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 变更提交：DRAFT/PENDING 的分界（契约 §5「提交 ≠ 执行」）。
 *
 * <p><b>提交前重算预览，而不是信任前端传来的阻断结果</b>：
 * 从用户点「预览」到点「提交」之间，别人可能刚往这个部门调了人、加了子部门。
 * 信任前端结果就等于让界面上的旧快照决定数据库里的新事实。</p>
 */
@Service
public class ChangeSubmitService {

    private static final DateTimeFormatter NO_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final ChangeEventMapper mapper;
    private final ChangePreviewService previewService;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;
    private final ChangeExecutionLogWriter logWriter;
    private final com.orgauth.common.audit.AuditTrail auditTrail;

    public ChangeSubmitService(ChangeEventMapper mapper, ChangePreviewService previewService,
                               IdGenerator idGenerator, ClockProvider clock,
                               ChangeExecutionLogWriter logWriter,
                               com.orgauth.common.audit.AuditTrail auditTrail) {
        this.mapper = mapper;
        this.previewService = previewService;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.logWriter = logWriter;
        this.auditTrail = auditTrail;
    }

    @Transactional
    public ChangeDtos.SubmitResult submit(ChangeDtos.SubmitRequest request) {
        String tenantId = TenantContext.require();
        if (request == null || request.effectDate() == null || request.effectDate().isBlank()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "effect_date 不能为空（格式 YYYY-MM-DD）");
        }
        LocalDate effectDate;
        try {
            effectDate = LocalDate.parse(request.effectDate());
        } catch (Exception e) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "effect_date 格式应为 YYYY-MM-DD：" + request.effectDate());
        }

        // 1) 并发检查必须**先于**预览：同一个事实（该部门有进行中变更）预览里也会算成 R05 阻断，
        //    若预览先跑，用户拿到的是 400「存在阻断项」，而不是 409 + 单号 + 跳转。
        //    双重校验本身没问题，但顺序决定了用户看到的错误码质量。
        String activeId = mapper.selectActiveChangeId(tenantId, request.targetOrgUnitId());
        if (activeId != null) {
            // 结构化载荷：契约 §5 要求 data 里给 conflict_change_no 供前端跳转。
            // 只塞 message 的话前端只能正则抠单号——文案一改就断。
            Map<String, Object> active = mapper.selectChange(tenantId, activeId);
            String changeNo = activeNo(tenantId, activeId);
            String status = active == null ? null : String.valueOf(active.get("status"));
            String operator = active == null ? null : String.valueOf(active.get("operator"));
            throw new BizException(ChangeErrorCode.CHANGE_CONFLICT,
                    "该部门已有进行中的变更（change_no=" + changeNo + "），请先处理后再提交",
                    new ChangeConflictData(changeNo, status, operator));
        }

        // 2) 提交前重算：阻断项必须为空
        ChangeDtos.PreviewResult preview = previewService.preview(new ChangeDtos.PreviewRequest(
                request.changeType(), request.targetOrgUnitId(), request.sources(), request.effectDate(), null));
        if (!preview.blockings().isEmpty()) {
            String codes = preview.blockings().stream()
                    .map(ChangeDtos.Issue::code)
                    .collect(Collectors.joining(", "));
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "存在 " + preview.blockings().size() + " 条阻断项，不能提交（" + codes
                            + "）。请先在预览页按修复建议处理后重试");
        }

        // 3) 落工单：状态直接进 PENDING（本切片没有独立的 DRAFT 停留步骤）
        Instant now = clock.now();
        String changeId = idGenerator.nextId();
        String operatorId = ActorContext.current();
        // 单号在**提交时生成并落库**（V11）。这解决了三个问题：
        // 用户看到的号可以检索、提交与列表不会各算一次、外部系统能稳定引用。
        String changeNo = deriveChangeNo(changeId, effectDate);
        mapper.insertPendingChange(changeId, tenantId, changeNo, request.changeType(), "ORG",
                request.targetOrgUnitId(), effectDate, operatorId, now);

        // 人员分流方案必须在**提交时**落库（SPLIT 执行设计 §2）：
        // 从提交到执行可能隔几天，执行时前端不参与，届时无处可取这份方案。
        // 未提供方案时不阻塞提交（HR 可能先存草稿），但执行时会被强制要求。
        if (request.memberPlan() != null) {
            for (ChangeDtos.MemberPlanItem item : request.memberPlan()) {
                if (item == null || item.assignmentId() == null || item.assignmentId().isBlank()) {
                    continue;
                }
                String afterState = "{\"target_org_unit_id\":\"" + item.targetOrgUnitId() + "\"}";
                mapper.insertImpactItem(idGenerator.nextId(), tenantId, changeId,
                        item.assignmentId(), "MIGRATE",
                        "人员分流：迁往 " + item.targetOrgUnitId(), afterState, operatorId, now);
            }
        }

        // 不能等执行时再算——从提交到执行可能隔几天，那时组织结构已变，
        // 再推断"当初要合并谁"就可能推错（甚至推到别人身上）。
        if ("MERGE".equals(request.changeType()) && request.sources() != null) {
            for (ChangeDtos.SourceInput source : request.sources()) {
                if (source == null || source.orgUnitId() == null || source.orgUnitId().isBlank()) {
                    continue;
                }
                mapper.insertMapping(idGenerator.nextId(), tenantId, changeId, "ORG",
                        source.orgUnitId(), request.targetOrgUnitId(), operatorId, now);
            }
        }

        // MOVE / LEVEL_CHANGE 的映射方向与 MERGE 相反：source = 被调整节点（target_org_unit_id），
        // target = 新父部门（sources[0]）。执行时必须用这条已冻结的映射，
        // 不能执行时再问前端"搬到哪"——那等于让 UI 决定数据事实。
        if (("MOVE".equals(request.changeType()) || "LEVEL_CHANGE".equals(request.changeType()))
                && request.sources() != null) {
            String newParentId = request.sources().stream()
                    .filter(s -> s != null && s.orgUnitId() != null && !s.orgUnitId().isBlank())
                    .map(ChangeDtos.SourceInput::orgUnitId)
                    .findFirst()
                    .orElse(null);
            if (newParentId != null) {
                mapper.insertMapping(idGenerator.nextId(), tenantId, changeId, "ORG",
                        request.targetOrgUnitId(), newParentId, operatorId, now);
            }
        }

        logWriter.info(tenantId, changeId, "SUBMITTED", "变更已提交，状态 PENDING",
                Map.of("change_type", String.valueOf(request.changeType()),
                        "effect_date", request.effectDate()));
        auditTrail.record("CHANGE_SUBMIT", "ORG_CHANGE", changeId, null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "change_type", String.valueOf(request.changeType()),
                        "effect_date", request.effectDate()));

        return new ChangeDtos.SubmitResult(changeId, deriveChangeNo(changeId, effectDate), "PENDING");    }

    /** 冲突提示里优先给单号：用户认 CHG-xxx，不认 18 位 ID。 */
    private String activeNo(String tenantId, String changeId) {
        String no = mapper.selectChangeNo(tenantId, changeId);
        return no != null ? no : changeId;
    }

    /** 派生展示单号：CHG-yyyyMMdd-末6位。 */
    private String deriveChangeNo(String changeId, LocalDate effectDate) {
        String tail = changeId.length() <= 6 ? changeId : changeId.substring(changeId.length() - 6);
        return "CHG-" + effectDate.format(NO_DATE) + "-" + tail;
    }
}
