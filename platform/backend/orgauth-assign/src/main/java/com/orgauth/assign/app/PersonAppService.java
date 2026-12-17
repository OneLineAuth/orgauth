package com.orgauth.assign.app;

import com.orgauth.assign.domain.AssignmentType;
import com.orgauth.assign.infra.PersonMapper;
import com.orgauth.assign.infra.PersonRow;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.temporal.TemporalQuery;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.contract.common.PageResult;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * 人员档案：新增、改名、离职。
 *
 * <p>组织调动不在这里直接改 org_unit_id，而是走组织变更引擎；
 * 这里只负责“人”的档案与“入职/离职”的任职收口，避免绕过 MOVE/SPLIT 的校验。</p>
 */
@Service
public class PersonAppService {

    private final PersonMapper mapper;
    private final AssignmentAppService assignmentService;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;
    private final AuditTrail auditTrail;

    public PersonAppService(PersonMapper mapper, AssignmentAppService assignmentService,
                            IdGenerator idGenerator, ClockProvider clock, AuditTrail auditTrail) {
        this.mapper = mapper;
        this.assignmentService = assignmentService;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.auditTrail = auditTrail;
    }

    /** 人员列表默认页大小（契约 §0.1 的分页约定：page / size）。 */
    public static final int DEFAULT_PAGE_SIZE = 20;
    /** 单页上限：防止 pageSize=100000 又把全表拉回来（分页就白做了）。 */
    public static final int MAX_PAGE_SIZE = 200;

    /**
     * 人员分页列表（服务端分页）。
     *
     * <p>契约形状固定为 {@code {items,total,page,size}}。{@code page}/{@code size}
     * 缺省或非法时按 1 / 20 归一；{@code size} 上限 200，避免"分页参数绕过分页"。</p>
     */
    @Transactional(readOnly = true)
    public PageResult<PersonView> page(String keyword, Integer page, Integer size) {
        return page(keyword, page, size, null, null);
    }

    /**
     * 人员分页列表（带时点）。
     *
     * <p><b>时点语义</b>：传了 {@code as_of} 就只返回"该时点存在有效任职"的人
     * （{@code valid_from <= as_of < valid_to}），{@code total} 也是过滤后的数量。
     * 不传时走原有查询，行为与改动前完全一致（兼容底线）。</p>
     *
     * <p>2026-11-19 虚机实测的致命一致性问题：组织树按 as_of 返回 0 节点、
     * /check 也拒绝，但人员列表仍显示 14 人——客户问"2021 年这个人在不在"会得到两套答案。
     * 根因不是表结构（assignment 一直是双时态），而是列表接口没有暴露时点参数。</p>
     */
    @Transactional(readOnly = true)
    public PageResult<PersonView> page(String keyword, Integer page, Integer size,
                                       Instant asOf, Instant asKnownAt) {
        String tenantId = TenantContext.require();
        TemporalQuery query = TemporalQuery.of(asOf, asKnownAt, clock.now());
        String kw = keyword == null ? "" : keyword.trim();
        int normalizedPage = page == null || page < 1 ? 1 : page;
        int normalizedSize = size == null || size < 1 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE);
        long offset = (long) (normalizedPage - 1) * normalizedSize;

        long total;
        List<PersonRow> rows;
        if (query.hasAsOf()) {
            total = mapper.countAsOf(tenantId, kw, query.asOf(), query.asKnownAt());
            rows = total <= offset ? List.of()
                    : mapper.listPageAsOf(tenantId, kw, query.asOf(), query.asKnownAt(),
                            normalizedSize, offset);
        } else {
            total = mapper.count(tenantId, kw);
            rows = total <= offset ? List.of()
                    : mapper.listPage(tenantId, kw, normalizedSize, offset);
        }
        List<PersonView> items = rows.stream().map(PersonAppService::toView).toList();
        return new PageResult<>(items, total, normalizedPage, normalizedSize);
    }

    /** 全量列表（内部调用方用；对外接口一律走 {@link #page}）。 */
    @Transactional(readOnly = true)
    public List<PersonView> list(String keyword) {
        String tenantId = TenantContext.require();
        String kw = keyword == null ? "" : keyword.trim();
        return mapper.listPage(tenantId, kw, MAX_PAGE_SIZE, 0).stream()
                .map(PersonAppService::toView).toList();
    }

    @Transactional
    public PersonView create(String partyCode, String name, String orgUnitId,
                             String positionId, String assignmentType, Instant effectiveFrom) {
        String tenantId = TenantContext.require();
        String code = partyCode == null ? "" : partyCode.trim();
        String displayName = name == null ? "" : name.trim();
        if (code.isEmpty()) throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "人员编号不能为空");
        if (displayName.isEmpty()) throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "姓名不能为空");
        if (mapper.countByCode(tenantId, code) > 0) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "人员编号已存在：" + code);
        }

        Instant now = clock.now();
        String actor = ActorContext.current();
        String partyId = idGenerator.nextId();
        mapper.insertParty(partyId, tenantId, code, displayName, actor, now);

        if (orgUnitId != null && !orgUnitId.isBlank()) {
            AssignmentType type = parseType(assignmentType);
            boolean primary = type == AssignmentType.PRIMARY;
            Instant from = effectiveFrom == null ? now : effectiveFrom;
            assignmentService.create(partyId, orgUnitId, positionId, "EMPLOYMENT", null,
                    primary, type.name(), from);
        }

        auditTrail.record("PERSON_CREATE", "PARTY", partyId, null, null,
                AuditTrail.diff("party_code", code, "name", displayName, "org_unit_id", orgUnitId));
        return toView(require(tenantId, partyId));
    }

    @Transactional
    public PersonView updateName(String partyId, String name) {
        String tenantId = TenantContext.require();
        PersonRow current = require(tenantId, partyId);
        String displayName = name == null ? "" : name.trim();
        if (displayName.isEmpty()) throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "姓名不能为空");
        String actor = ActorContext.current();
        Instant now = clock.now();
        mapper.updateName(tenantId, partyId, displayName, actor, now);
        auditTrail.record("PERSON_UPDATE", "PARTY", partyId, null, null,
                AuditTrail.diff("name", current.getName(), "new_name", displayName));
        return toView(require(tenantId, partyId));
    }

    /**
     * 调岗：结束旧主职 + 新建目标组织任职，同一事务；两条记录都保留。
     *
     * <p><b>为什么不能只 UPDATE org_unit_id</b>：assignment 的 org_unit_id 是
     * system-only 列，直改会让排他约束依赖的 org_nature 冗余列与真实组织脱节，
     * 也会把历史任职从时间轴上抹掉。这里按双时态写法先闭合旧行、再插入新行。</p>
     *
     * <p><b>keep_old_assignment=true</b> 表示兼职：旧主职不结束，新任职以
     * {@code CONCURRENT} 身份存在，因此不涉及"旧权限回收"。</p>
     *
     * <p>本方法只负责 assign 域内的事务。authz 快照回填由
     * {@link PersonTransferAppService} 在事务提交后同步触发——回填必须读到已提交的新任职，
     * 在事务内调用只会读到旧快照。</p>
     */
    @Transactional
    public PersonTransferView transfer(String partyId, String targetOrgUnitId, String positionId,
                                       Instant effectiveDate, boolean keepOldAssignment) {
        String tenantId = TenantContext.require();
        PersonRow person = require(tenantId, partyId);
        if (!person.isActive()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "该人员已离职，不能办理调岗");
        }

        String targetOrg = targetOrgUnitId == null ? "" : targetOrgUnitId.trim();
        if (targetOrg.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "新部门不能为空");
        }
        Instant effective = effectiveDate == null ? clock.now() : effectiveDate;
        // ADR-019 T3：这里收到的是 position_id，不是岗位名称；存在/同租户/启用/组织一致
        // 由 AssignmentAppService 的写入侧守卫统一校验（所有写 position_id 的路径共用）。
        String position = positionId == null ? null : positionId.trim();
        if (position != null && position.isEmpty()) {
            position = null;
        }
        // assignment.position_id 是 VARCHAR(32)；超出列宽直接拒绝，避免 PG 抛 22001 变成 500。
        if (position != null && position.length() > 32) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "岗位 ID 不能超过 32 个字符");
        }

        // 只闭合"当下仍然有效的主职"：未来生效的任职不会被误闭合。
        String oldPrimaryId = mapper.findActivePrimaryAssignmentId(tenantId, partyId, clock.now());
        AssignmentView oldAssignment = null;
        if (!keepOldAssignment) {
            if (oldPrimaryId == null) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "该人员没有生效中的主职，无法办理调岗；可改用新增任职。");
            }
            oldAssignment = assignmentService.get(oldPrimaryId);
            // 必须严格晚于旧任职开始：等于开始日时 closeCurrent 只会闭合 tx 轴、
            // 不切 valid 轴，新旧两段主职会重叠并被 X01 排他约束拒绝（报错不可读）。
            if (!effective.isAfter(oldAssignment.validFrom())) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "生效日期必须晚于当前主职的开始日期（" + oldAssignment.validFrom() + "）");
            }
            // 失败会连同下面的新任职一起回滚（同一事务）。
            assignmentService.end(oldPrimaryId, effective);
        } else if (oldPrimaryId != null) {
            oldAssignment = assignmentService.get(oldPrimaryId);
        }

        AssignmentView created = assignmentService.create(
                partyId, targetOrg, position, "EMPLOYMENT", null,
                !keepOldAssignment,
                keepOldAssignment ? AssignmentType.CONCURRENT : AssignmentType.PRIMARY,
                effective);

        String fromOrg = oldAssignment == null ? null : oldAssignment.orgUnitId();
        auditTrail.record("PERSON_TRANSFER", "PARTY", partyId,
                AuditTrail.diff("org_unit_id", fromOrg, "assignment_id",
                        oldAssignment == null ? null : oldAssignment.assignmentId()),
                AuditTrail.diff("org_unit_id", targetOrg, "assignment_id", created.assignmentId()),
                AuditTrail.diff(
                        "from_org_unit_id", fromOrg,
                        "to_org_unit_id", targetOrg,
                        "effective_date", effective,
                        "keep_old_assignment", keepOldAssignment,
                        "from_assignment_id", oldPrimaryId,
                        "to_assignment_id", created.assignmentId(),
                        "position_id", position));

        PersonRow latest = require(tenantId, partyId);
        return new PersonTransferView(
                toView(latest),
                keepOldAssignment ? null : oldPrimaryId,
                fromOrg,
                created.assignmentId(),
                targetOrg,
                effective.toString(),
                keepOldAssignment,
                false);
    }

    /**
     * 离职：结束全部当前任职，再停用人员档案。
     * 历史任职行不删除，仍可按时间轴回放。
     */
    @Transactional
    public PersonView offboard(String partyId) {
        String tenantId = TenantContext.require();
        require(tenantId, partyId);
        Instant now = clock.now();
        for (String assignmentId : mapper.activeAssignmentIds(tenantId, partyId)) {
            assignmentService.end(assignmentId, now);
        }
        mapper.deactivate(tenantId, partyId, ActorContext.current(), now);
        auditTrail.record("PERSON_OFFBOARD", "PARTY", partyId, null, null,
                AuditTrail.diff("is_active", true, "new_active", false));
        return toView(require(tenantId, partyId));
    }

    private PersonRow require(String tenantId, String partyId) {
        PersonRow row = mapper.find(tenantId, partyId);
        if (row == null) throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "人员不存在：" + partyId);
        return row;
    }

    private static AssignmentType parseType(String value) {
        try {
            return AssignmentType.valueOf(value == null || value.isBlank() ? "PRIMARY" : value.trim());
        } catch (IllegalArgumentException e) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "assignment_type 只能是 PRIMARY / CONCURRENT / SECONDMENT");
        }
    }

    private static PersonView toView(PersonRow r) {
        return new PersonView(r.getPartyId(), r.getPartyCode(), r.getName(), r.isActive(),
                r.getPrimaryAssignmentId(), r.getPrimaryOrgUnitId(), r.getPrimaryOrgUnitName(),
                r.getPrimaryAssignmentType(), r.getPrimaryPositionId(),
                r.getPrimaryPositionName(), r.getActiveAssignmentCount(),
                r.getAssignmentHistoryCount());
    }
}
