package com.orgauth.authz.app;

import com.orgauth.authz.infra.OrgAssignmentCountRow;
import com.orgauth.authz.infra.OrgAssignmentMapper;
import com.orgauth.authz.infra.OrgAssignmentRow;
import com.orgauth.authz.infra.PositionLookupMapper;
import com.orgauth.authz.infra.PositionNameRow;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.TemporalConstants;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 组织维度的当前任职查询（部门详情「多段任职」的数据源）与在职人数。
 *
 * <p><b>跨域边界</b>：任职数据在 {@code orgauth_authz.authz_assignment_snapshot}，
 * 属于 authz 域；org 服务不得直读该 schema，因此由本服务暴露
 * {@code GET /api/v1/org-assignments?org_unit_id=&as_of=}（明细）与
 * {@code GET /api/v1/org-assignments/count?org_unit_ids=}（批量人数）供 org 页面调用。</p>
 *
 * <p><b>名称字段</b>：人员姓名读 core 共享的 {@code orgauth_core.party}；快照只镜像
 * {@code position_id}，岗位名按 <b>ADR-013 R10</b> 由 {@link PositionLookupMapper}
 * 批量只读补齐。这是<b>管理侧展示路径</b>，不得进入 {@code /check} 判定路径；
 * 岗位为空或查不到名称时保持 null（前端显示「未设岗位」），绝不伪造。</p>
 */
@Service
public class OrgAssignmentAppService {

    private final OrgAssignmentMapper mapper;
    private final ClockProvider clock;
    private final AuditTrail auditTrail;
    /**
     * ADR-013 R10：管理侧岗位名只读。为 {@code null} 时（存量测试/未装配）退回 null，
     * 绝不编造名称，也绝不把该读带进判定路径。
     */
    private final PositionLookupMapper positionLookup;

    @Autowired
    public OrgAssignmentAppService(OrgAssignmentMapper mapper, ClockProvider clock,
                                   AuditTrail auditTrail, PositionLookupMapper positionLookup) {
        this.mapper = mapper;
        this.clock = clock;
        this.auditTrail = auditTrail;
        this.positionLookup = positionLookup;
    }

    /** 兼容存量测试/未装配 R10 的调用：岗位名退回 null。 */
    public OrgAssignmentAppService(OrgAssignmentMapper mapper, ClockProvider clock,
                                   AuditTrail auditTrail) {
        this(mapper, clock, auditTrail, null);
    }

    /**
     * 某组织在 {@code asOf} 时点上的当前任职。
     *
     * <p>{@code asOf} 缺省为当前；无任职返回空列表（不是 404，也不是 null）。
     * 该查询与"给某人分配角色"一样属于读操作，但仍落审计：谁能看到某部门的人员构成，
     * 需要可追溯。</p>
     */
    @Transactional
    public OrgAssignmentsView listByOrgUnit(String orgUnitId, Instant asOf) {
        String tenantId = TenantContext.require();
        Instant at = asOf == null ? clock.now() : asOf;

        List<OrgAssignmentRow> rows = mapper.selectActiveByOrgUnit(tenantId, orgUnitId, at);
        Map<String, String> positionNames = positionNames(tenantId, rows);

        List<OrgAssignmentItem> items = rows.stream()
                .map(row -> new OrgAssignmentItem(
                        row.getAssignmentId(),
                        row.getPartyId(),
                        row.getPartyName(),
                        row.getOrgUnitId(),
                        row.getPositionId(),
                        // ADR-013 R10：岗位名由管理侧只读投影补齐；空岗位保持 null
                        row.getPositionId() == null ? null : positionNames.get(row.getPositionId()),
                        row.isPrimary(),
                        row.getValidFrom(),
                        viewInstant(row.getValidTo())))
                .toList();

        auditTrail.record("ORG_ASSIGNMENT_LIST", "ORG_UNIT", orgUnitId, null, null,
                AuditTrail.diff("org_unit_id", orgUnitId, "as_of", at.toString(),
                        "count", items.size()));
        return new OrgAssignmentsView(items);
    }

    /**
     * ADR-013 R10：只对非空 position_id 批量取一次名称；空集合不发起查询。
     * 这是管理侧读，不是判定路径（{@code /check} 仍只读本域快照）。
     */
    private Map<String, String> positionNames(String tenantId, List<OrgAssignmentRow> rows) {
        if (positionLookup == null) {
            return Map.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (OrgAssignmentRow row : rows) {
            if (row.getPositionId() != null && !row.getPositionId().isBlank()) {
                ids.add(row.getPositionId());
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<String, String> names = new LinkedHashMap<>();
        for (PositionNameRow row : positionLookup.selectCurrentNames(tenantId, List.copyOf(ids))) {
            if (row.getPositionName() != null) {
                names.put(row.getPositionId(), row.getPositionName());
            }
        }
        return names;
    }

    private static Instant viewInstant(Instant instant) {
        return (instant == null || TemporalConstants.isInfinity(instant)) ? null : instant;
    }

    /**
     * 一批组织在 {@code asOf} 时点上的在职人数（列表页「在职人数」列的数据源）。
     *
     * <p><b>为什么补 0</b>：契约返回 {@code {"counts":{"<orgId>":n}}}，调用方按 id 取值。
     * 无任职的组织必须出现在结果里且为 0 —— 缺 key 会让前端退回空字符串（本次要修的缺陷本身就是
     * "空 vs 0"的混淆）。</p>
     *
     * <p><b>为什么去重</b>：同一 id 重复传入只查一次，结果 Map 天然唯一；
     * 入参为空属于请求缺陷，直接 400，不返回空 Map（空 Map 与"全部 0 人"无法区分）。</p>
     */
    @Transactional
    public OrgAssignmentCountsView countByOrgUnits(List<String> orgUnitIds, Instant asOf) {
        if (orgUnitIds == null || orgUnitIds.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "org_unit_ids 不能为空");
        }
        String tenantId = TenantContext.require();
        Instant at = asOf == null ? clock.now() : asOf;

        Map<String, Long> counts = new LinkedHashMap<>();
        for (String id : orgUnitIds) {
            counts.put(id, 0L);
        }
        for (OrgAssignmentCountRow row : mapper.countActiveByOrgUnits(tenantId, List.copyOf(counts.keySet()), at)) {
            counts.put(row.getOrgUnitId(), row.getHeadcount() == null ? 0L : row.getHeadcount());
        }

        auditTrail.record("ORG_ASSIGNMENT_COUNT", "ORG_UNIT", null, null, null,
                AuditTrail.diff("org_unit_ids", String.join(",", counts.keySet()),
                        "as_of", at.toString(), "org_units", counts.size()));
        return new OrgAssignmentCountsView(counts);
    }

    /** 契约：{@code {"counts":{"<orgId>":n}}}。 */
    public record OrgAssignmentCountsView(Map<String, Long> counts) {
    }

    /** 契约：{@code {"items":[...]}}，无分页字段。 */
    public record OrgAssignmentsView(List<OrgAssignmentItem> items) {
    }

    /**
     * 任职项。
     *
     * @param partyName    人员姓名（来自 core.party，可能为 null）
     * @param positionId   快照镜像的岗位 ID；空岗位为 null
     * @param positionName 岗位名（管理侧 R10 只读补齐）；空岗位 / 名称缺失为 null
     */
    public record OrgAssignmentItem(
            String assignmentId,
            String partyId,
            String partyName,
            String orgUnitId,
            String positionId,
            String positionName,
            boolean isPrimary,
            Instant validFrom,
            Instant validTo) {
    }
}
