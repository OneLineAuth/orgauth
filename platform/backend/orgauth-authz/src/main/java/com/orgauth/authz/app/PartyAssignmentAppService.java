package com.orgauth.authz.app;

import com.orgauth.authz.infra.OrgUnitLookupMapper;
import com.orgauth.authz.infra.OrgUnitNameRow;
import com.orgauth.authz.infra.PartyAssignmentMapper;
import com.orgauth.authz.infra.PartyAssignmentRow;
import com.orgauth.authz.infra.PositionLookupMapper;
import com.orgauth.authz.infra.PositionNameRow;
import com.orgauth.common.audit.AuditTrail;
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
 * 按人员查任职（给"分配角色"选择任职用）。
 *
 * <p><b>数据只读本域快照</b> {@code authz_assignment_snapshot}：TD-007 已把 authz 的
 * 任职读路径全部切到快照，这里不新增 {@code orgauth_assign.assignment} 直读。</p>
 *
 * <p><b>岗位/组织名称</b>：V35 起快照镜像 {@code position_id}，名称经
 * {@link PositionLookupMapper} 按 <b>ADR-013 R10</b> 批量读取；组织名经
 * {@link OrgUnitLookupMapper} 按 <b>ADR-013 R12</b> 批量读取。两者都是<b>管理侧</b>读路径，
 * <b>禁止</b>出现在 {@code /check}。前端不再用“当前视图的组织树”反查名称——
 * 切到其它/空视图时树里没有节点，会回落显示组织编码（线上实测缺陷）。</p>
 */
@Service
public class PartyAssignmentAppService {

    private final PartyAssignmentMapper mapper;
    private final ClockProvider clock;
    private final AuditTrail auditTrail;
    /**
     * ADR-013 R10：管理侧岗位名只读。为 {@code null} 时（存量测试/未装配）退回 null，
     * 绝不编造名称，也绝不把该读带进判定路径。
     */
    private final PositionLookupMapper positionLookup;
    /**
     * ADR-013 R12：管理侧组织名只读。为 {@code null} 时（存量测试/未装配）退回 null，
     * 绝不编造名称，也绝不把该读带进判定路径。
     */
    private final OrgUnitLookupMapper orgUnitLookup;

    @Autowired
    public PartyAssignmentAppService(PartyAssignmentMapper mapper, ClockProvider clock,
                                     AuditTrail auditTrail, PositionLookupMapper positionLookup,
                                     OrgUnitLookupMapper orgUnitLookup) {
        this.mapper = mapper;
        this.clock = clock;
        this.auditTrail = auditTrail;
        this.positionLookup = positionLookup;
        this.orgUnitLookup = orgUnitLookup;
    }

    /** 兼容存量测试/未装配 R10：岗位名退回 null。 */
    public PartyAssignmentAppService(PartyAssignmentMapper mapper, ClockProvider clock,
                                     AuditTrail auditTrail, PositionLookupMapper positionLookup) {
        this(mapper, clock, auditTrail, positionLookup, null);
    }

    /** 兼容存量测试/未装配 R10/R12 的调用：名称统一退回 null。 */
    public PartyAssignmentAppService(PartyAssignmentMapper mapper, ClockProvider clock,
                                     AuditTrail auditTrail) {
        this(mapper, clock, auditTrail, null, null);
    }

    /**
     * 人员在该时点的任职列表。
     *
     * <p>{@code asOf} 缺省为当前；返回该时点之前已开始的全部任职（按 assignment 去重取最后一版），
     * 并用 {@code status=ACTIVE|ENDED} 区分是否仍在该时点有效。前端选"当前任职"时过滤 ACTIVE。</p>
     *
     * <p>审计同样落 {@code orgauth_core.audit_log}：这是"为某人授权时看了他哪些任职"的追溯依据。</p>
     */
    @Transactional
    public PartyAssignmentsView listAssignments(String partyId, Instant asOf) {
        String tenantId = TenantContext.require();
        Instant at = asOf == null ? clock.now() : asOf;

        List<PartyAssignmentRow> rows = mapper.selectAssignmentsByParty(tenantId, partyId, at);
        Map<String, String> positionNames = positionNames(tenantId, rows);
        Map<String, String> orgUnitNames = orgUnitNames(tenantId, rows);
        List<PartyAssignmentItem> items = rows.stream()
                .map(row -> new PartyAssignmentItem(
                        row.getAssignmentId(),
                        row.getOrgUnitId(),
                        // ADR-013 R12：管理侧只读取组织名；取不到才 null，前端再回退显示 id
                        row.getOrgUnitId() == null ? null : orgUnitNames.get(row.getOrgUnitId()),
                        // ADR-019 / V35：真实岗位名（空岗位为 null，不继承、不猜）
                        row.getPositionId() == null ? null : positionNames.get(row.getPositionId()),
                        row.getValidFrom(),
                        viewInstant(row.getValidTo()),
                        isActive(row.getValidTo(), at) ? "ACTIVE" : "ENDED"))
                .toList();

        auditTrail.record("PARTY_ASSIGNMENT_LIST", "PARTY", partyId, null, null,
                AuditTrail.diff("party_id", partyId, "as_of", at.toString(), "count", items.size()));
        return new PartyAssignmentsView(items);
    }

    /**
     * ADR-013 R10：只对非空 position_id 批量取一次名称；空集合不发起查询。
     * 这是管理侧读，不是判定路径。
     */
    private Map<String, String> positionNames(String tenantId, List<PartyAssignmentRow> rows) {
        if (positionLookup == null) {
            return Map.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (PartyAssignmentRow row : rows) {
            if (row.getPositionId() != null && !row.getPositionId().isBlank()) {
                ids.add(row.getPositionId());
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<String, String> names = new LinkedHashMap<>();
        for (PositionNameRow row : positionLookup.selectCurrentNames(tenantId, List.copyOf(ids))) {
            names.put(row.getPositionId(), row.getPositionName());
        }
        return names;
    }

    /**
     * ADR-013 R12：只对非空 org_unit_id 批量取一次名称；空集合不发起查询。
     * 这是管理侧读，不是判定路径。
     */
    private Map<String, String> orgUnitNames(String tenantId, List<PartyAssignmentRow> rows) {
        if (orgUnitLookup == null) {
            return Map.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (PartyAssignmentRow row : rows) {
            if (row.getOrgUnitId() != null && !row.getOrgUnitId().isBlank()) {
                ids.add(row.getOrgUnitId());
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<String, String> names = new LinkedHashMap<>();
        for (OrgUnitNameRow row : orgUnitLookup.selectCurrentNames(tenantId, List.copyOf(ids))) {
            names.put(row.getOrgUnitId(), row.getOrgName());
        }
        return names;
    }

    private static boolean isActive(Instant validTo, Instant asOf) {
        return validTo == null || TemporalConstants.isInfinity(validTo) || validTo.isAfter(asOf);
    }

    private static Instant viewInstant(Instant instant) {
        return (instant == null || TemporalConstants.isInfinity(instant)) ? null : instant;
    }

    /** 契约：{@code {"items":[...]}}，无分页字段。 */
    public record PartyAssignmentsView(List<PartyAssignmentItem> items) {
    }

    /**
     * 任职项。
     *
     * @param orgUnitName  组织名称（ADR-013 R12 管理侧只读；取不到为 null，前端回退 id）
     * @param positionName 岗位名称（ADR-013 R10 管理侧只读；空岗位为 null）
     * @param status       ACTIVE / ENDED（相对 asOf）
     */
    public record PartyAssignmentItem(
            String assignmentId,
            String orgUnitId,
            String orgUnitName,
            String positionName,
            Instant validFrom,
            Instant validTo,
            String status) {
    }
}
