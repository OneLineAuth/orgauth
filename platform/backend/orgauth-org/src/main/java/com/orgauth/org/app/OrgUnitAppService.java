package com.orgauth.org.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.error.OrgErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.contract.org.CreateOrgUnitRequest;
import com.orgauth.contract.org.OrgCodeOccupiedData;
import com.orgauth.contract.org.OrgConflictData;
import com.orgauth.contract.org.OrgUnitResponse;
import com.orgauth.contract.org.UpdateOrgUnitRequest;
import com.orgauth.contract.org.event.OrgUnitChangedEvent;
import com.orgauth.org.domain.OrgUnit;
import com.orgauth.org.domain.OrgHierarchy;
import com.orgauth.org.domain.OrgUnitNature;
import com.orgauth.org.domain.OrgUnitRepository;
import com.orgauth.org.domain.event.DomainEventPublisher;
import com.orgauth.org.infra.OrgHierarchyRepositoryImpl;
import com.orgauth.org.infra.OrgIsolationHint;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;

/**
 * 组织应用服务：事务边界、编排、事件发布。
 *
 * <p><b>为什么 @Transactional 只在这一层（规范 §2 / ArchUnit A4）：</b>
 * 一次修改要同时完成：读热行、守卫校验、闭合+插入、写 outbox。四步必须同生共死，
 * 因此事务边界只能有一个，且必须包住"仓储 + 事件"。
 * 若下沉到 repository，outbox 会落在事务外，事件可能丢；若上移到 Controller，
 * 事务会包住 JSON 序列化，长事务风险直线上升。
 *
 * <p><b>为什么 effect_date 在这里转 Instant：</b>
 * 契约只给业务日期（LocalDate），时态轴要的是 Instant。
 * 按 UTC 当日零点换算，避免依赖服务器默认时区（冻结包 N18 的教训就是时区依赖）。
 * 换算只发生在 app 层这一处，domain 与 infra 都看不到 LocalDate。
 */
@Service
public class OrgUnitAppService {

    private final OrgUnitRepository repository;
    private final DomainEventPublisher eventPublisher;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;
    private final ObjectMapper objectMapper;
    private final com.orgauth.common.audit.AuditTrail auditTrail;
    private final OrgIsolationHint isolationHint;
    /**
     * 新建部门必须在同一事务里挂到视图树（B-11 相邻问题：只建 org_unit 会变成
     * "部门建成功了，但任何视图都查不到"的半成品）。直接复用层级仓储，
     * 保证 path/depth 规则与 {@link OrgHierarchyAppService#attach} 完全一致。
     */
    private final OrgHierarchyRepositoryImpl hierarchyRepository;
    private final OrgHierarchySnapshotPublisher hierarchySnapshotPublisher;

    public OrgUnitAppService(OrgUnitRepository repository,
                             DomainEventPublisher eventPublisher,
                             IdGenerator idGenerator,
                             ClockProvider clock,
                             ObjectMapper objectMapper,
                             com.orgauth.common.audit.AuditTrail auditTrail,
                             OrgIsolationHint isolationHint,
                             OrgHierarchyRepositoryImpl hierarchyRepository,
                             OrgHierarchySnapshotPublisher hierarchySnapshotPublisher) {
        this.repository = repository;
        this.eventPublisher = eventPublisher;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.objectMapper = objectMapper;
        this.auditTrail = auditTrail;
        this.isolationHint = isolationHint;
        this.hierarchyRepository = hierarchyRepository;
        this.hierarchySnapshotPublisher = hierarchySnapshotPublisher;
    }

    /* ==================== 写 ==================== */

    @Transactional
    public OrgUnitResponse create(CreateOrgUnitRequest request) {
        // U01：编码全局唯一且永不复用（含已撤销），所以查的是全表而不是热行。
        // 409 的 data 必须带 conflict_field + existing_org_name（契约 §3），
        // 否则前端只能弹一句"操作失败"，HR 无法判断是编码被哪个部门占了。
        if (repository.existsByCode(request.orgCode())) {
            // 契约 §0.3 把"编码重复"和"编码被历史组织占用"分成两个业务码：
            // 1001 是当前有活着的组织占用（提示换个编码），1005 是撤销过的组织用过、永不复用
            //（提示该编码永久不可用）。两者前端文案与处理方式都不同，所以必须区分。
            Optional<OrgUnit> currentHolder = repository.findCurrentByCode(request.orgCode());
            if (currentHolder.isPresent()) {
                throw BizException.withData(OrgErrorCode.ORG_CODE_DUPLICATED,
                        "orgCode=" + request.orgCode(),
                        new OrgConflictData("org_code", currentHolder.get().getOrgName()));
            }
            throw BizException.withData(OrgErrorCode.ORG_CODE_OCCUPIED,
                    "orgCode=" + request.orgCode(),
                    new OrgCodeOccupiedData(repository.findLatestOrgNameByCode(request.orgCode())));
        }

        Instant effectiveFrom = toInstant(request.effectDate());
        OrgUnitNature nature = parseNature(request.orgNature());

        // ---- 先校验视图与上级部门，再做任何写入：失败时连 org_unit 都不落库 ----
        // 视图不存在/已停用 → 400。不能默认挂 ADMIN：请求指定 VIRTUAL 却挂到 ADMIN，
        // 用户会以为"建成功了"，实际在目标视图里永远看不到。
        String viewCode = request.viewCode();
        String viewId = hierarchyRepository.findViewIdByCode(viewCode);
        if (viewId == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "组织视图不存在或已停用：" + viewCode
                            + "（请先在「组织架构 → 视图管理」中启用该视图）");
        }
        String parentId = request.parentId() == null || request.parentId().isBlank()
                ? null : request.parentId().trim();
        String hierarchyPath = null;
        int hierarchyDepth = 1;
        if (parentId != null) {
            OrgHierarchy parentRow = hierarchyRepository.findCurrentByChild(viewId, parentId);
            if (parentRow == null) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "上级部门在该视图下不存在：" + parentId + "（视图 " + viewCode
                                + "）；请确认上级已挂在该视图树中");
            }
            hierarchyPath = parentRow.getPath() + ".";
            hierarchyDepth = parentRow.getDepth() + 1;
        }

        OrgUnit entity = OrgUnit.create(
                idGenerator.nextId(),
                request.orgCode(),
                request.orgName(),
                nature,
                request.legalEntityId(),
                parentId,
                toJson(request.ext()));

        OrgUnit saved = insertWithParentHint(entity, effectiveFrom);

        // ---- 同一事务内挂到视图树：parent_id 为空 = 该视图的根 ----
        // hierarchy_id 与 org_unit_id 不同：层级关系是独立实体（一个节点可在多视图有不同父级）。
        OrgHierarchy relation = OrgHierarchy.create(
                idGenerator.nextId(),
                viewId,
                parentId,
                saved.getId(),
                hierarchyPath == null ? saved.getId() : hierarchyPath + saved.getId(),
                hierarchyDepth);
        hierarchyRepository.insert(relation, effectiveFrom);
        hierarchySnapshotPublisher.publishCreated(relation);
        auditTrail.record("ORG_HIERARCHY_ATTACH", "ORG_HIERARCHY", relation.getId(), null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "view_code", viewCode, "parent_id", parentId, "child_id", saved.getId(),
                        "path", relation.getPath(), "depth", relation.getDepth()));

        publish(saved, OrgUnitChangedEvent.CHANGE_CREATED, effectiveFrom);
        auditTrail.record("ORG_UNIT_CREATE", "ORG_UNIT", saved.getId(), null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "org_code", saved.getOrgCode(), "org_name", saved.getOrgName(),
                        "org_nature", String.valueOf(saved.getOrgNature())));
        return OrgUnitAssembler.toResponse(saved, objectMapper);
    }

    /**
     * 修改：唯一姿势 = 闭合旧行 + 插入新行（规范 §10）。
     *
     * <p>契约 §3 允许改 org_name / legal_entity_id / ext。但 legal_entity_id 在冻结包 §3.1 里
     * 是"仅系统可写（仅经变更工单）"—— 两份文档冲突，这里选择 fail-closed：
     * 业务 API 传了变更值就返回 409，而不是悄悄写进去。冲突已上报待裁决。
     */
    @Transactional
    public OrgUnitResponse update(String orgUnitId, UpdateOrgUnitRequest request) {
        OrgUnit current = repository.findCurrent(orgUnitId)
                .orElseThrow(() -> BizException.of(KernelErrorCode.RESOURCE_NOT_FOUND, "id=" + orgUnitId));

        // legal_entity_id 已按裁决从 UpdateOrgUnitRequest 删除（不是保留后拒绝）：
        // 法人归属变更涉及发薪主体，属组织调整，必须走变更工单；DTO 里没有该字段，
        // 前端连传都传不进来，也就不存在"填完才被 409 拒"的体验问题。

        OrgUnit next = current.newVersionWith(request.orgName(), toJson(request.ext()));
        Instant effectiveFrom = clock.now();
        OrgUnit saved = repository.closeAndInsert(next, effectiveFrom);

        publish(saved, OrgUnitChangedEvent.CHANGE_RENAMED, effectiveFrom);
        auditTrail.record("ORG_UNIT_UPDATE", "ORG_UNIT", orgUnitId, null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "org_name", saved.getOrgName(), "version_no", saved.getVersionNo()));
        return OrgUnitAssembler.toResponse(saved, objectMapper);
    }

    /**
     * 撤销：终止语义是 valid_to 闭合 + 新版本 DISSOLVED，不是物理删除（G6 门禁禁止 DELETE）。
     *
     * <p><b>2026-11-06 收口</b>：此前这里直接 {@code close()}，与变更执行器的语义不一致——
     * 用 close 的话这一行在事务轴上就结束了，撤销前的历史再也查不回来，
     * 也查不到"DISSOLVED"这个状态本身。现在两条路径统一为
     * {@code closeAndInsert + lifecycle_status=DISSOLVED}。</p>
     *
     * <p>lifecycle_status 是 system-only 列，必须显式提权为 SYSTEM_JOB。</p>
     */
    @Transactional
    public void dissolve(String orgUnitId, Instant effectiveFrom) {
        OrgUnit current = repository.findCurrent(orgUnitId)
                .orElseThrow(() -> BizException.of(KernelErrorCode.RESOURCE_NOT_FOUND, "id=" + orgUnitId));

        // 契约 §0.3：撤销前必须先拦两类"还有牵挂"的部门。
        // 顺序固定为"先人后下级"：人比下级更常见，且 1002 的提示更能直接指导 HR 下一步动作。
        // 两道校验都必须在写库之前，且不在同一事务里"先写再拦"——后者靠回滚兜底，
        // 一旦 @Transactional 失效就会留下一个已 DISSOLVED 但还有人的部门。
        int activeCount = repository.countActiveAssignments(orgUnitId);
        if (activeCount > 0) {
            throw BizException.withData(OrgErrorCode.ORG_HAS_ACTIVE_ASSIGNMENTS,
                    "orgUnitId=" + orgUnitId + ", activeCount=" + activeCount,
                    new com.orgauth.contract.org.OrgActiveAssignmentData(activeCount));
        }
        int childCount = repository.findChildren(orgUnitId).size();
        if (childCount > 0) {
            throw BizException.withData(OrgErrorCode.ORG_HAS_CHILDREN,
                    "orgUnitId=" + orgUnitId + ", childCount=" + childCount,
                    new com.orgauth.contract.org.OrgChildrenData(childCount));
        }

        Instant effective = effectiveFrom != null ? effectiveFrom : clock.now();

        com.orgauth.common.temporal.WriteActorContext.runAs(
                com.orgauth.common.temporal.WriteActor.SYSTEM_JOB,
                () -> repository.closeAndInsert(
                        current.withLifecycle(com.orgauth.org.domain.LifecycleStatus.DISSOLVED),
                        effective));

        publish(current, OrgUnitChangedEvent.CHANGE_DISSOLVED, effective);
        auditTrail.record("ORG_UNIT_DISSOLVE_DIRECT", "ORG_UNIT", orgUnitId, null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "org_code", current.getOrgCode(), "effective_from", String.valueOf(effective)));
    }

    /* ==================== 读 ==================== */

    /**
     * 时态读取：三场景由 asOf / asKnownAt 组合决定，非法组合在内核抛 400。
     */
    @Transactional(readOnly = true)
    public OrgUnitResponse get(String orgUnitId, Instant asOf, Instant asKnownAt) {
        OrgUnit entity = repository.findAsOf(orgUnitId, asOf, asKnownAt)
                .orElseThrow(() -> BizException.of(KernelErrorCode.RESOURCE_NOT_FOUND, "id=" + orgUnitId));
        return OrgUnitAssembler.toResponse(entity, objectMapper);
    }

    /* ==================== 内部 ==================== */

    /**
     * ADR-015 D2 / V26：插入 org_unit 前把父节点写入会话级提示，让 BEFORE INSERT
     * 触发器能继承父节点当前隔离单元（而不是永远落 ROOT）。
     *
     * <p>为什么必须在 same transaction：{@code set_config(..., true)} 是 SET LOCAL 语义，
     * 且触发器与 INSERT 必须看到同一个连接上的 GUC。create() 已由 @Transactional 包住。</p>
     *
     * <p>为什么插入后清空：同一事务内若还有后续插入，残留提示会让“无父节点”的节点
     * 误继承上一个父节点。归属本身仍只由触发器写入，本方法不碰归属表。</p>
     */
    private OrgUnit insertWithParentHint(OrgUnit entity, Instant effectiveFrom) {
        String parentId = entity.getParentId();
        boolean hasParent = parentId != null && !parentId.isBlank();
        if (!hasParent) {
            return repository.insert(entity, effectiveFrom);
        }
        isolationHint.setParent(parentId);
        boolean inserted = false;
        try {
            OrgUnit saved = repository.insert(entity, effectiveFrom);
            inserted = true;
            return saved;
        } finally {
            // 插入失败时事务已中止，clear 也会失败并掩盖触发器的原始错误；
            // 此时不必清：SET LOCAL 随事务回滚自动失效。
            if (inserted) {
                isolationHint.clear();
            }
        }
    }

    private void publish(OrgUnit entity, String changeType, Instant effectiveFrom) {
        OrgUnitChangedEvent event = new OrgUnitChangedEvent(
                idGenerator.nextId(),
                entity.getTenantId(),
                entity.getId(),
                entity.getVersionNo(),
                changeType,
                effectiveFrom,
                clock.now(),
                null); // TODO：接入安全上下文后填 operatorId（同时写入 outbox.created_by）
        eventPublisher.publish(entity.getId(), changeType, entity.getVersionNo(), event);
    }

    /** 业务日期 → 时态轴 Instant；不传即"立即生效"（用系统时钟，而不是新纪元）。 */
    private Instant toInstant(LocalDate effectDate) {
        return effectDate == null ? clock.now() : effectDate.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private String toJson(Map<String, Object> ext) {
        if (ext == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(ext);
        } catch (JsonProcessingException ex) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "ext 不是合法 JSON 对象", ex);
        }
    }

    private static OrgUnitNature parseNature(String raw) {
        try {
            return OrgUnitNature.valueOf(raw);
        } catch (IllegalArgumentException ex) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "非法 org_nature：" + raw, ex);
        }
    }
}
