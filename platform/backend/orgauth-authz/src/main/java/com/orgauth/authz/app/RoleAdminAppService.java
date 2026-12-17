package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.infra.AssignmentCarrierRow;
import com.orgauth.authz.infra.PositionLookupMapper;
import com.orgauth.authz.infra.PositionNameRow;
import com.orgauth.authz.infra.PositionRefLookupRow;
import com.orgauth.authz.infra.RoleAdminMapper;
import com.orgauth.authz.infra.RoleAssignmentRow;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.error.RoleErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.temporal.TemporalConstants;
import com.orgauth.common.temporal.TemporalQuery;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.contract.authz.RoleAssignmentBlockData;
import com.orgauth.contract.common.PageResult;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 角色授权管理：给角色加权限、把角色授予载体。
 *
 * <p><b>每次写入都在同一事务里递增 {@code tenant.policy_version}</b>（冻结包 B8）。
 * 这不是"顺手做的优化"，而是正确性要求：SDK 的降级快照、中心缓存、决策日志复现
 * 全都以这个版本号为键。漏了它，改了权限而业务系统继续按旧快照放行，且无人报错。</p>
 *
 * <p>本切片覆盖"授予—查看—回收"闭环：新增关系（POST）、分页查看（GET）、
 * 闭合关系（DELETE）。回收与授予对称地写审计并递增 {@code policy_version}，
 * 不做物理删除，历史行始终可查。</p>
 */
@Service
public class RoleAdminAppService {

    /**
     * 岗位分配的二次确认阈值（在岗人数）。
     *
     * <p>取 100：低于它的是常规小组织授权，弹窗前不额外打断；达到它就必须
     * 先看影响预览并显式确认。阈值只作用于 POSITION 载体，ASSIGNMENT 行为不变。</p>
     */
    public static final long POSITION_CONFIRM_THRESHOLD = 100;

    private final RoleAdminMapper mapper;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;
    private final ObjectMapper objectMapper;
    private final com.orgauth.common.audit.AuditTrail auditTrail;
    /** ADR-013 R10：仅管理侧读岗位名称/存在/启用，禁入 /check。 */
    private final PositionLookupMapper positionLookup;
    /** 纯展示：组织名走既有内部接口，失败降级为显示 id。 */
    private final CollectionMemberNameService orgNameService;

    @org.springframework.beans.factory.annotation.Autowired
    public RoleAdminAppService(RoleAdminMapper mapper, IdGenerator idGenerator, ClockProvider clock,
                               ObjectMapper objectMapper,
                               com.orgauth.common.audit.AuditTrail auditTrail,
                               PositionLookupMapper positionLookup,
                               CollectionMemberNameService orgNameService) {
        this.mapper = mapper;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.objectMapper = objectMapper;
        this.auditTrail = auditTrail;
        this.positionLookup = positionLookup;
        this.orgNameService = orgNameService;
    }

    /** 兼容存量测试：不装配组织名服务时只回落 org_unit_id。 */
    public RoleAdminAppService(RoleAdminMapper mapper, IdGenerator idGenerator, ClockProvider clock,
                               ObjectMapper objectMapper,
                               com.orgauth.common.audit.AuditTrail auditTrail,
                               PositionLookupMapper positionLookup) {
        this(mapper, idGenerator, clock, objectMapper, auditTrail, positionLookup, null);
    }

    @Transactional
    public String grantPermission(String roleCode, String permissionCode, Instant effectiveFrom) {
        String tenantId = TenantContext.require();
        String roleId = requireRole(tenantId, roleCode);
        String permissionId = requirePermission(tenantId, permissionCode);

        if (mapper.countCurrentRolePermission(tenantId, roleId, permissionId) > 0) {
            // 契约 §0.3 的 TS-AUTHZ 段只冻结了"上下文缺失"与"判定拒绝"两条，
            // 重复授予属于参数冲突，暂用内核的 INVALID_ARGUMENT（400）。
            // 若要 409，需先在契约错误码表里登记 TS-AUTHZ-1003。
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "角色 " + roleCode + " 已经拥有 " + permissionCode + "，无需重复授予");
        }

        Instant now = clock.now();
        String id = idGenerator.nextId();
        mapper.insertRolePermission(id, tenantId, roleId, permissionId,
                effectiveFrom == null ? now : effectiveFrom, now, ActorContext.current());
        mapper.bumpPolicyVersion(tenantId, ActorContext.current(), now);
        auditTrail.record("ROLE_PERMISSION_GRANT", "ROLE_PERMISSION", id, null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "role_code", roleCode, "permission_code", permissionCode));
        return id;
    }

    @Transactional
    public String assignRole(String roleCode, String carrierType, String carrierId, Instant effectiveFrom) {
        // 存量调用（ASSIGNMENT / 小规模 POSITION）保持原签名；是否二次确认由服务端按在岗人数判断。
        return assignRole(roleCode, carrierType, carrierId, effectiveFrom, false);
    }

    /**
     * 分配角色到载体；{@code confirmed} 只对 POSITION 载体的"大规模在岗"生效。
     *
     * <p><b>为什么要有服务端闸门</b>：影响预览只是"看一眼"，前端弹窗可以被绕过
     * （脚本、旧版页面、直接调 API）。在岗人数达到阈值时，没有 {@code confirmed=true}
     * 就落库，等于把"给 300 人同时授权"降级成一次普通点击。这里用 409 +
     * {@code data.in_post_count} 强制调用方先确认影响面。</p>
     *
     * <p>阈值取 {@value #POSITION_CONFIRM_THRESHOLD}：演示/小组织（个位数在岗）不受影响，
     * 存量 ASSIGNMENT 行为完全不变。</p>
     */
    @Transactional
    public String assignRole(String roleCode, String carrierType, String carrierId,
                             Instant effectiveFrom, boolean confirmed) {
        String tenantId = TenantContext.require();
        String roleId = requireRole(tenantId, roleCode);

        if (!"ASSIGNMENT".equals(carrierType) && !"ORG_MEMBERSHIP".equals(carrierType)
                && !"POSITION".equals(carrierType)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "carrier_type 只允许 ASSIGNMENT / ORG_MEMBERSHIP / POSITION：" + carrierType);
        }
        if (carrierId == null || carrierId.isBlank()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "carrier_id 不能为空");
        }
        // ADR-019 T4 / ADR-013 R10：POSITION 载体保存前校验岗位存在、同租户、启用。
        // 这一步只在管理侧发生；判定路径读的是 authz 快照里的 position_id。
        if ("POSITION".equals(carrierType)) {
            if (!carrierId.matches("[0-9]{1,32}")) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "carrier_id 必须是岗位 ID（雪花数字串），不是岗位编码或名称：" + carrierId);
            }
            PositionRefLookupRow position = positionLookup.selectCurrentById(tenantId, carrierId);
            if (position == null) {
                throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                        "岗位不存在或不属于当前租户：" + carrierId);
            }
            if (!position.isActive()) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "岗位已停用，不能对其分配角色：" + carrierId);
            }
            // 验收 #17：大规模在岗必须二次确认才落库。计数读本域快照，不跨 schema。
            long inPost = mapper.countCurrentAssignmentsByPosition(tenantId, carrierId);
            if (!confirmed && inPost >= POSITION_CONFIRM_THRESHOLD) {
                throw BizException.withData(RoleErrorCode.POSITION_ASSIGNMENT_CONFIRMATION_REQUIRED,
                        "岗位 " + carrierId + " 当前在岗 " + inPost + " 人，需先确认影响预览后再分配",
                        Map.of("in_post_count", inPost,
                                "confirm_threshold", POSITION_CONFIRM_THRESHOLD));
            }
        }

        // 重复分配必须给明确提示，不能让它撞唯一索引后变成 500「未预期异常」。
        // 2026-11-06 实测：同一角色授予同一任职时返回 500，而"授予权限"同样场景返回 400 ——
        // 同一模块两种行为，是实现漏了对称性。
        if (mapper.countCurrentRoleAssignment(tenantId, roleId, carrierType, carrierId) > 0) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "角色 " + roleCode + " 已授予该载体（" + carrierType + ":" + carrierId + "），无需重复分配");
        }

        Instant now = clock.now();
        String id = idGenerator.nextId();
        mapper.insertRoleAssignment(id, tenantId, roleId, carrierType, carrierId,
                effectiveFrom == null ? now : effectiveFrom, now, ActorContext.current());
        mapper.bumpPolicyVersion(tenantId, ActorContext.current(), now);
        auditTrail.record("ROLE_ASSIGNMENT_CREATE", "ROLE_ASSIGNMENT", id, null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "role_code", roleCode, "carrier_type", carrierType, "carrier_id", carrierId));
        return id;
    }

    /**
     * 角色的分配关系分页列表（授予—查看闭环的"查看"）。
     *
     * <p><b>默认只返回当前可用的行</b>：{@code transaction_to='infinity'}（未被回收）
     * 且 {@code valid_to > now}（业务上未到期）。待生效的行也是"未到期"，会被列出并标
     * {@code PENDING}；回收后的行 {@code valid_to <= now}，默认列表不再出现。
     * {@code includeHistory=true} 时返回该角色的全部行（含已闭合的），供审计/追溯。</p>
     *
     * <p>名称来源：{@code party_name} 走 core.party（ADR-013 R1 共享平台读），
     * {@code org_unit_name} 在 authz 没有快照，返回 null；不跨业务 domain 直读、不编造。</p>
     */
    @Transactional
    public PageResult<RoleAssignmentItem> listRoleAssignments(String roleCode, String carrierType,
                                                              boolean includeHistory,
                                                              int page, int size) {
        return listRoleAssignments(roleCode, carrierType, includeHistory, page, size, null, null);
    }

    /**
     * 角色的分配关系分页列表（带时点）。
     *
     * <p><b>传了 as_of</b> 时，不看 {@code includeHistory}：时点本身就是"取哪一版"的答案，
     * 用 {@code role_assignment.valid_from <= as_of < valid_to} 过滤；事务轴在无
     * {@code as_known_at} 时取热行，有则按 {@code transaction_from/to} 切片。
     * 不传时走原有逻辑，行为完全不变。</p>
     */
    @Transactional
    public PageResult<RoleAssignmentItem> listRoleAssignments(
            String roleCode, String carrierType, boolean includeHistory,
            int page, int size, Instant asOf, Instant asKnownAt) {
        String tenantId = TenantContext.require();
        String roleId = requireRole(tenantId, roleCode);
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        TemporalQuery query = TemporalQuery.of(asOf, asKnownAt, clock.now());
        Instant now = clock.now();
        String carrierFilter = (carrierType == null || carrierType.isBlank())
                ? null : carrierType.trim().toUpperCase();
        if (carrierFilter != null && !List.of("ASSIGNMENT", "ORG_MEMBERSHIP", "POSITION")
                .contains(carrierFilter)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "carrier_type 只能是 ASSIGNMENT / ORG_MEMBERSHIP / POSITION");
        }

        long total;
        List<RoleAssignmentRow> rows;
        if (query.hasAsOf()) {
            total = mapper.countRoleAssignmentsAsOf(
                    tenantId, roleId, carrierFilter, query.asOf(), query.asKnownAt());
            rows = mapper.selectRoleAssignmentPageAsOf(
                    tenantId, roleId, carrierFilter, query.asOf(), query.asKnownAt(),
                    (safePage - 1) * safeSize, safeSize);
        } else {
            total = mapper.countRoleAssignments(tenantId, roleId, carrierFilter, includeHistory, now);
            rows = mapper.selectRoleAssignmentPage(
                    tenantId, roleId, carrierFilter, includeHistory, now,
                    (safePage - 1) * safeSize, safeSize);
        }

        // 状态以"查询时点"为基准：历史时点下 2023 年那条应显示生效中，
        // 而不是按今天的 now 显示已失效；as_known_at 还决定事务轴是否已闭合。
        Instant statusAt = query.resolvedAsOf();
        Instant transactionRef = query.hasAsKnownAt() ? query.asKnownAt() : null;

        // ADR-013 R10：POSITION 载体没有 party/org 快照，编码/名称/所属组织批量向 org 只读取。
        // 空集合不发起查询；名称缺失时保留 null，前端显示为"岗位 <id>"，不伪造。
        Map<String, PositionNameRow> positions = Map.of();
        List<String> positionIds = rows.stream()
                .filter(row -> "POSITION".equals(row.getCarrierType()))
                .map(RoleAssignmentRow::getCarrierId)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        if (!positionIds.isEmpty()) {
            positions = positionLookup.selectCurrentNames(tenantId, positionIds).stream()
                    .collect(java.util.stream.Collectors.toMap(
                            PositionNameRow::getPositionId,
                            row -> row,
                            (a, b) -> a));
        }

        Map<String, PositionNameRow> refs = positions;

        // ASSIGNMENT 的人员/组织必须有值：role_assignment 只存 carrier_id，必须回查
        // authz_assignment_snapshot。列表 SQL 的 LEFT JOIN 保留，这里再做一次显式兜底，
        // 避免快照版本条件（正在闭合/历史）导致人员列落成“—”。
        Map<String, AssignmentCarrierRow> carriers = assignmentCarriers(tenantId, rows);
        Map<String, String> orgNames = orgUnitNames(rows, carriers, refs);

        List<RoleAssignmentItem> items = rows.stream()
                .map(row -> {
                    PositionNameRow position = "POSITION".equals(row.getCarrierType())
                            ? refs.get(row.getCarrierId()) : null;
                    AssignmentCarrierRow carrier = "ASSIGNMENT".equals(row.getCarrierType())
                            ? carriers.get(row.getCarrierId()) : null;
                    String partyId = firstNonBlank(
                            carrier == null ? null : carrier.getPartyId(), row.getPartyId());
                    String partyName = firstNonBlank(
                            carrier == null ? null : carrier.getPartyName(), row.getPartyName());
                    // POSITION 的所属组织来自岗位主数据；ASSIGNMENT 来自本域任职快照
                    String orgUnitId = position != null
                            ? position.getOrgUnitId()
                            : (carrier != null ? carrier.getOrgUnitId() : row.getOrgUnitId());
                    String orgUnitName = orgUnitId == null ? null : orgNames.get(orgUnitId);
                    return new RoleAssignmentItem(
                            row.getAssignmentId(),
                            roleCode,
                            row.getCarrierType(),
                            row.getCarrierId(),
                            partyId,
                            partyName,
                            orgUnitId,
                            orgUnitName,
                            position == null ? null : position.getPositionCode(),
                            position == null ? null : position.getPositionName(),
                            row.getEffectiveFrom(),
                            viewInstant(row.getEffectiveTo()),
                            assignmentStatus(row.getEffectiveFrom(), row.getEffectiveTo(),
                                    row.getTransactionTo(), statusAt, transactionRef),
                            row.getCreatedAt());
                })
                .toList();

        auditTrail.record("ROLE_ASSIGNMENT_LIST", "ROLE", roleId, null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "role_code", roleCode, "carrier_type", carrierFilter,
                        "include_history", includeHistory,
                        "page", safePage, "size", safeSize));
        return new PageResult<>(items, total, safePage, safeSize);
    }

    /**
     * ASSIGNMENT 载体批量回查本域任职快照。
     *
     * <p>只查 {@code carrier_id} 命中的 assignment_id，最多一页（≤200），不随角色规模放大；
     * 空集合不发起 SQL。</p>
     */
    private Map<String, AssignmentCarrierRow> assignmentCarriers(String tenantId,
                                                                 List<RoleAssignmentRow> rows) {
        List<String> ids = rows.stream()
                .filter(row -> "ASSIGNMENT".equals(row.getCarrierType()))
                .map(RoleAssignmentRow::getCarrierId)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<AssignmentCarrierRow> found = mapper.selectAssignmentCarriers(tenantId, ids);
        if (found == null) {
            return Map.of();
        }
        Map<String, AssignmentCarrierRow> byId = new LinkedHashMap<>();
        for (AssignmentCarrierRow row : found) {
            byId.putIfAbsent(row.getAssignmentId(), row);
        }
        return byId;
    }

    /** 组织名称是展示信息：内部接口失败时返回空 Map，前端回落显示 org_unit_id。 */
    private Map<String, String> orgUnitNames(List<RoleAssignmentRow> rows,
                                             Map<String, AssignmentCarrierRow> carriers,
                                             Map<String, PositionNameRow> positions) {
        if (orgNameService == null) {
            return Map.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (RoleAssignmentRow row : rows) {
            if ("POSITION".equals(row.getCarrierType())) {
                PositionNameRow position = positions.get(row.getCarrierId());
                if (position != null && position.getOrgUnitId() != null) {
                    ids.add(position.getOrgUnitId());
                }
            } else if ("ASSIGNMENT".equals(row.getCarrierType())) {
                AssignmentCarrierRow carrier = carriers.get(row.getCarrierId());
                if (carrier != null && carrier.getOrgUnitId() != null) {
                    ids.add(carrier.getOrgUnitId());
                }
            }
            if (row.getOrgUnitId() != null) {
                ids.add(row.getOrgUnitId());
            }
        }
        return ids.isEmpty() ? Map.of() : orgNameService.namesById(List.copyOf(ids));
    }

    private static String firstNonBlank(String first, String second) {
        return (first != null && !first.isBlank()) ? first : second;
    }

    /**
     * 回收角色分配（授予—回收闭环的"回收"）。
     *
     * <p><b>闭合而不是删除</b>：业务轴写 {@code valid_to}、认知轴写 {@code transaction_to}、
     * {@code record_status=SUPERSEDED}，历史行保留。真正改变状态时同事务递增
     * {@code policy_version} 并把<b>新值</b>回给前端。</p>
     *
     * <p><b>幂等</b>：已闭合的行再次回收返回 200 + {@code already_closed=true}，
     * 不重复递增版本、不重复写审计，避免前端重试把 409 弹给用户。</p>
     *
     * <p><b>不泄露</b>：不存在与不属于该 roleCode 都返回 404，错误信息不区分两者。</p>
     */
    @Transactional
    public RoleAssignmentRevokeResult revokeRoleAssignment(String roleCode, String assignmentId) {
        String tenantId = TenantContext.require();
        String roleId = requireRole(tenantId, roleCode);
        String actorId = ActorContext.current();

        RoleAssignmentRow row = mapper.selectRoleAssignmentForRevoke(tenantId, roleId, assignmentId);
        if (row == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                    "角色 " + roleCode + " 下不存在该分配关系：" + assignmentId);
        }

        Instant now = clock.now();
        if (row.getTransactionTo() != null && !TemporalConstants.isInfinity(row.getTransactionTo())) {
            // 已闭合：幂等成功。closed_at 用原 valid_to，不用 now —— 否则前端看到的
            // "回收时间"会随着每次重试往后漂。
            return new RoleAssignmentRevokeResult(assignmentId,
                    finiteOr(row.getEffectiveTo(), now), currentPolicyVersion(tenantId), true);
        }

        // 待生效行（valid_from 在未来）不能把 valid_to 写成 now，否则撞 ck_ra_valid_range。
        Instant closedAt = (row.getEffectiveFrom() != null && !now.isAfter(row.getEffectiveFrom()))
                ? row.getEffectiveFrom().plusMillis(1)
                : now;
        int affected = mapper.revokeRoleAssignment(tenantId, roleId, assignmentId,
                closedAt, now, actorId);
        if (affected == 0) {
            // 并发回收：目标状态已达成，按幂等返回；仍拿不到闭合态才报冲突
            RoleAssignmentRow current = mapper.selectRoleAssignmentForRevoke(tenantId, roleId, assignmentId);
            if (current != null && current.getTransactionTo() != null
                    && !TemporalConstants.isInfinity(current.getTransactionTo())) {
                return new RoleAssignmentRevokeResult(assignmentId,
                        finiteOr(current.getEffectiveTo(), now), currentPolicyVersion(tenantId), true);
            }
            throw new BizException(KernelErrorCode.TEMPORAL_CONFLICT,
                    "分配关系已被并发修改，请重试：" + assignmentId);
        }

        mapper.bumpPolicyVersion(tenantId, actorId, now);
        long policyVersion = currentPolicyVersion(tenantId);

        // before 状态取闭合前的真实状态：待生效的回收不应被记成 EFFECTIVE
        String beforeStatus = assignmentStatus(row.getEffectiveFrom(), row.getEffectiveTo(),
                row.getTransactionTo(), now);
        auditTrail.record("ROLE_ASSIGNMENT_REVOKE", "ROLE_ASSIGNMENT", assignmentId,
                Map.of("status", beforeStatus),
                Map.of("status", "EXPIRED", "closed_at", closedAt.toString()),
                com.orgauth.common.audit.AuditTrail.diff(
                        "role_code", roleCode, "assignment_id", assignmentId,
                        "carrier_type", row.getCarrierType(), "carrier_id", row.getCarrierId(),
                        "closed_at", closedAt.toString()));
        return new RoleAssignmentRevokeResult(assignmentId, closedAt, policyVersion, false);
    }

    /** 列表状态：认知轴闭合即 EXPIRED；未生效 PENDING；否则看业务轴是否到期。 */
    private static String assignmentStatus(Instant validFrom, Instant validTo,
                                           Instant transactionTo, Instant now) {
        return assignmentStatus(validFrom, validTo, transactionTo, now, null);
    }

    /**
     * 带认识时点的状态判定。
     *
     * @param at            业务时点（不传 as_of 时等于 now）
     * @param transactionRef 认识时点；非空时"事务轴闭合"只算到该时点为止，
     *                       避免审计举证时把后来发生的回收误判成当时已失效
     */
    private static String assignmentStatus(Instant validFrom, Instant validTo,
                                           Instant transactionTo, Instant at,
                                           Instant transactionRef) {
        if (transactionTo != null && !TemporalConstants.isInfinity(transactionTo)) {
            if (transactionRef == null || !transactionTo.isAfter(transactionRef)) {
                return "EXPIRED";
            }
        }
        if (validFrom != null && validFrom.isAfter(at)) {
            return "PENDING";
        }
        if (validTo != null && !TemporalConstants.isInfinity(validTo) && !validTo.isAfter(at)) {
            return "EXPIRED";
        }
        return "EFFECTIVE";
    }

    /** 对外 JSON 用 null 表示"至今"，不把 Instant.MAX 泄露给前端。 */
    private static Instant viewInstant(Instant instant) {
        return (instant == null || TemporalConstants.isInfinity(instant)) ? null : instant;
    }

    private static Instant finiteOr(Instant instant, Instant fallback) {
        return (instant == null || TemporalConstants.isInfinity(instant)) ? fallback : instant;
    }

    private long currentPolicyVersion(String tenantId) {
        Long version = mapper.selectPolicyVersion(tenantId);
        return version == null ? 0L : version;
    }

    private String requireRole(String tenantId, String roleCode) {        String roleId = mapper.selectRoleIdByCode(tenantId, roleCode);
        if (roleId == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "角色不存在或已停用：" + roleCode);
        }
        return roleId;
    }

    private String requirePermission(String tenantId, String permissionCode) {
        String permissionId = mapper.selectPermissionIdByCode(tenantId, permissionCode);
        if (permissionId == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                    "权限项不存在或已停用：" + permissionCode + "（需先在资源目录里注册）");
        }
        return permissionId;
    }

    /**
     * 回收角色的某个权限（闭合关系，不删行）。
     *
     * <p>回收同样递增 policy_version —— 少一次递增，SDK 就会继续按"还拥有该权限"的旧快照放行。</p>
     */
    @Transactional
    public void revokePermission(String roleCode, String permissionCode, Instant effectiveFrom) {
        String tenantId = TenantContext.require();
        String roleId = requireRole(tenantId, roleCode);
        String permissionId = requirePermission(tenantId, permissionCode);

        Instant now = clock.now();
        int affected = mapper.revokeRolePermission(tenantId, roleId, permissionId,
                effectiveFrom == null ? now : effectiveFrom, now, ActorContext.current());
        if (affected == 0) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                    "角色 " + roleCode + " 当前并未拥有 " + permissionCode + "，无可回收");
        }
        mapper.bumpPolicyVersion(tenantId, ActorContext.current(), now);
        auditTrail.record("ROLE_PERMISSION_REVOKE", "ROLE_PERMISSION", roleId, null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "role_code", roleCode, "permission_code", permissionCode));
    }

    /**
     * 角色的权限配置视图（契约 §6）。
     *
     * <p>返回<b>全量权限项 + granted 标记</b>，而不是只返回已授予的：
     * 前端要渲染可勾选的权限树，未授予的项也必须出现，否则用户无处可勾。</p>
     */
    @Transactional(readOnly = true)
    public RolePermissionView rolePermissions(String roleCode) {
        String tenantId = TenantContext.require();
        String roleId = requireRole(tenantId, roleCode);

        List<PermissionBinding> permissions = mapper.selectPermissionBindings(tenantId, roleId).stream()
                .map(row -> new PermissionBinding(str(row, "permissionCode"),
                        str(row, "permissionName"), bool(row, "granted")))
                .toList();

        List<ScopePolicyView> policies = mapper.selectScopePolicies(tenantId, roleId).stream()
                .map(row -> new ScopePolicyView(
                        str(row, "policyId"),
                        str(row, "scopeRuleType"),
                        str(row, "viewCode"),
                        str(row, "permissionCode"),
                        parseJsonObject(str(row, "ruleValue")),
                        str(row, "status"),
                        bool(row, "orphaned")))
                .toList();

        return new RolePermissionView(roleCode, permissions, policies);
    }

    /** 列表分页上限：与 org 变更列表一致，防止前端传 size=100000 拖垮数据库。 */
    private static final int MAX_PAGE_SIZE = 100;

    /**
     * 租户内角色列表（只读）。
     *
     * <p>keyword 同时匹配 role_code 与 role_name；activeOnly 只看启用角色。
     * 分页参数在此收口（page≥1、1≤size≤100），Controller 不再重复校验。</p>
     */
    @Transactional(readOnly = true)
    public PageResult<RoleListItem> listRoles(String keyword, boolean activeOnly, int page, int size) {
        String tenantId = TenantContext.require();
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        String normalizedKeyword = (keyword == null || keyword.isBlank()) ? null : keyword.trim();

        long total = mapper.countRoles(tenantId, normalizedKeyword, activeOnly);
        List<RoleListItem> items = mapper.selectRolePage(
                        tenantId, normalizedKeyword, activeOnly, (safePage - 1) * safeSize, safeSize)
                .stream()
                .map(row -> new RoleListItem(
                        str(row, "roleCode"),
                        str(row, "roleName"),
                        str(row, "scopeType"),
                        bool(row, "isActive")))
                .toList();
        return new PageResult<>(items, total, safePage, safeSize);
    }

    /** 角色详情：基础字段 + 当前权限数量 + 当前分配数（停用角色同样可查）。 */
    @Transactional(readOnly = true)
    public RoleDetail roleDetail(String roleCode) {
        String tenantId = TenantContext.require();
        Map<String, Object> row = mapper.selectRoleDetail(tenantId, roleCode);
        if (row == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "角色不存在：" + roleCode);
        }
        return new RoleDetail(
                str(row, "roleCode"),
                str(row, "roleName"),
                str(row, "scopeType"),
                bool(row, "isActive"),
                num(row, "permissionCount"),
                num(row, "assignmentCount"));
    }

    /**
     * 停用角色（不物理删除，{@code is_active = FALSE}）。
     *
     * <p><b>阻断条件</b>：存在未闭合的 {@code role_assignment} 热行
     * （{@code transaction_to} 与 {@code valid_to} 都还是 infinity）。
     * 先回收分配再停用，避免"角色停了但人还挂着"的幽灵授权。</p>
     *
     * <p><b>幂等</b>：已停用的角色再次调用直接成功（{@code already_disabled=true}），
     * 不重复写审计，也不重复递增 policy_version。</p>
     *
     * <p>真正改变状态时同事务递增 {@code tenant.policy_version}：判定侧按 is_active 过滤，
     * 不递增会让 SDK 继续按旧快照放行。</p>
     */
    @Transactional
    public RoleDisableResult disableRole(String roleCode) {
        String tenantId = TenantContext.require();
        Map<String, Object> state = mapper.selectRoleState(tenantId, roleCode);
        if (state == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "角色不存在：" + roleCode);
        }
        String roleId = str(state, "roleId");
        if (!bool(state, "isActive")) {
            // 已经是停用状态：按幂等成功返回，不再做分配校验（历史残留不应让重试失败）
            return new RoleDisableResult(roleCode, false, true);
        }

        int assignmentCount = mapper.countOpenRoleAssignments(tenantId, roleId);
        if (assignmentCount > 0) {
            throw BizException.withData(RoleErrorCode.ROLE_HAS_ASSIGNMENTS,
                    "角色 " + roleCode + " 仍有 " + assignmentCount
                            + " 条未闭合的分配关系，请先回收后再停用",
                    new RoleAssignmentBlockData(assignmentCount));
        }

        Instant now = clock.now();
        String actorId = ActorContext.current();
        int affected = mapper.disableRole(tenantId, roleId, actorId, now);
        if (affected == 0) {
            // 并发下已被他人停用：状态目标已达成，按幂等成功返回，不重复写审计
            return new RoleDisableResult(roleCode, false, true);
        }

        mapper.bumpPolicyVersion(tenantId, actorId, now);
        auditTrail.record("ROLE_DISABLE", "ROLE", roleId,
                Map.of("is_active", true),
                Map.of("is_active", false),
                com.orgauth.common.audit.AuditTrail.diff(
                        "role_code", roleCode, "is_active", false));
        return new RoleDisableResult(roleCode, false, false);
    }

    private static String str(java.util.Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) {
            value = row.get(key.toLowerCase());
        }
        return value == null ? null : String.valueOf(value);
    }

    private static boolean bool(java.util.Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) {
            value = row.get(key.toLowerCase());
        }
        return Boolean.TRUE.equals(value) || "t".equals(String.valueOf(value));
    }

    /** count 子查询在 PG 驱动下可能是 Long/BigInteger，统一按 Number 取 long。 */
    private static long num(java.util.Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) {
            value = row.get(key.toLowerCase());
        }
        return value instanceof Number number ? number.longValue() : 0L;
    }

    /** scope_rule_value 是 JSON 文本，前端要的是对象；解析失败返回空对象而不是 null。 */
    private java.util.Map<String, Object> parseJsonObject(String json) {
        if (json == null || json.isBlank()) {
            return java.util.Map.of();
        }
        try {
            return objectMapper.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<>() {
            });
        } catch (Exception e) {
            return java.util.Map.of();
        }
    }

    public record PermissionBinding(String permissionCode, String permissionName, boolean granted) {
    }

    public record ScopePolicyView(String policyId, String scopeRuleType, String viewCode,
                                  String permissionCode, java.util.Map<String, Object> ruleValue,
                                  String status, boolean orphaned) {
    }

    public record RolePermissionView(String roleCode, List<PermissionBinding> permissions,
                                     List<ScopePolicyView> scopePolicies) {
    }

    /** 列表元素：只给列表需要的四列，避免把整行（审计列/时间列）暴露给控制台。 */
    public record RoleListItem(String roleCode, String roleName, String scopeType, boolean isActive) {
    }

    /** 详情：基础字段 + 当前权限数量 + 当前分配数。 */
    public record RoleDetail(String roleCode, String roleName, String scopeType, boolean isActive,
                             long permissionCount, long assignmentCount) {
    }

    /**
     * 停用结果。
     *
     * @param alreadyDisabled true 表示本次调用前角色已是停用态（幂等命中），未产生新的审计记录
     */
    public record RoleDisableResult(String roleCode, boolean isActive, boolean alreadyDisabled) {
    }

    /**
     * 分配关系列表项（契约：GET /roles/{roleCode}/assignments）。
     *
     * @param status EFFECTIVE / PENDING / EXPIRED
     */
    public record RoleAssignmentItem(
            String assignmentId,
            String roleCode,
            String carrierType,
            String carrierId,
            String partyId,
            String partyName,
            String orgUnitId,
            String orgUnitName,
            /** POSITION 载体的岗位编码（ADR-013 R10 管理侧只读）；其他载体为 null。 */
            String positionCode,
            /** POSITION 载体的岗位名称（ADR-013 R10 管理侧只读）；其他载体为 null。 */
            String positionName,
            Instant effectiveFrom,
            Instant effectiveTo,
            String status,
            Instant createdAt) {
    }

    /**
     * 回收结果。
     *
     * @param closedAt       业务轴闭合时间（已闭合的幂等请求返回原闭合时间）
     * @param policyVersion  本次写入后的策略版本；幂等命中时不递增，返回当前值
     * @param alreadyClosed  true 表示本次调用前关系已闭合（未产生新的写入与审计）
     */
    public record RoleAssignmentRevokeResult(String assignmentId, Instant closedAt,
                                            long policyVersion, boolean alreadyClosed) {
    }
}
