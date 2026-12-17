package com.orgauth.org.app;

import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.error.OrgErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.temporal.TemporalQuery;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.contract.common.PageResult;
import com.orgauth.contract.org.PositionBlockData;
import com.orgauth.org.infra.PositionAdminMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 岗位管理（ADR-019 v1.6 T4/T5 管理端）。
 *
 * <p><b>为什么归在 org 域</b>：岗位是组织主数据（{@code orgauth_org.position}），
 * 判定路径不读它（D8），但管理端的增改停与影响预览必须由主数据所有者提供。</p>
 *
 * <p><b>停用是阻断式的（P1）</b>：在岗人数 &gt; 0 返回 409 + 人数；岗位仍有
 * {@code carrier_type='POSITION'} 热授权同样 409。强制停用只对"在岗"开放且必须显式
 * {@code force=true}，并写审计；对仍挂着角色授权的岗位不提供强制，避免"停用即静默失效"。</p>
 *
 * <p><b>编辑语义</b>：岗位名称 / job_family 变更走"闭合旧版本 + 插入新版本"；
 * 编码与所属组织写入即锁定（U02 / V3 注释），调整归属必须走组织变更工单，这里显式拒绝。</p>
 */
@Service
public class PositionAppService {

    private static final Pattern CODE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$");
    private static final int MAX_PAGE_SIZE = 200;

    private final PositionAdminMapper mapper;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;
    private final AuditTrail auditTrail;

    public PositionAppService(PositionAdminMapper mapper, IdGenerator idGenerator,
                              ClockProvider clock, AuditTrail auditTrail) {
        this.mapper = mapper;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.auditTrail = auditTrail;
    }

    @Transactional(readOnly = true)
    public PageResult<PositionView> page(String keyword, String orgUnitId, boolean activeOnly,
                                         int page, int size) {
        return page(keyword, orgUnitId, activeOnly, page, size, null, null);
    }

    /**
     * 岗位分页列表（带时点）。
     *
     * <p>传了 {@code as_of} 就按 {@code position.valid_from <= as_of < valid_to} 取
     * "那时存在的岗位"，{@code total} 为过滤后的数量；不传时走原查询，行为不变。</p>
     */
    @Transactional(readOnly = true)
    public PageResult<PositionView> page(String keyword, String orgUnitId, boolean activeOnly,
                                         int page, int size, Instant asOf, Instant asKnownAt) {
        String tenantId = TenantContext.require();
        TemporalQuery query = TemporalQuery.of(asOf, asKnownAt, clock.now());
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        String kw = keyword == null ? "" : keyword.trim();
        String org = orgUnitId == null ? "" : orgUnitId.trim();
        long total;
        List<Map<String, Object>> rows;
        if (query.hasAsOf()) {
            total = mapper.countPageAsOf(tenantId, kw, org, activeOnly,
                    query.asOf(), query.asKnownAt());
            rows = mapper.selectPageAsOf(tenantId, kw, org, activeOnly,
                    query.asOf(), query.asKnownAt(), (safePage - 1) * safeSize, safeSize);
        } else {
            total = mapper.countPage(tenantId, kw, org, activeOnly);
            rows = mapper.selectPage(tenantId, kw, org, activeOnly,
                    (safePage - 1) * safeSize, safeSize);
        }
        List<PositionView> items = rows.stream().map(PositionAppService::toView).toList();
        return new PageResult<>(items, total, safePage, safeSize);
    }

    /** 管理端下拉：只取启用中岗位，按组织过滤（入职/调岗/岗位授权共用）。 */
    @Transactional(readOnly = true)
    public List<PositionView> enabled(String orgUnitId) {
        String tenantId = TenantContext.require();
        String org = orgUnitId == null ? "" : orgUnitId.trim();
        return mapper.selectPage(tenantId, "", org, true, 0, MAX_PAGE_SIZE)
                .stream().map(PositionAppService::toView).toList();
    }

    @Transactional(readOnly = true)
    public PositionView get(String positionId) {
        String tenantId = TenantContext.require();
        return toView(requireCurrent(tenantId, positionId));
    }

    @Transactional
    public PositionView create(String orgUnitId, String positionCode, String positionName,
                               String jobFamily) {
        String tenantId = TenantContext.require();
        String org = requireText(orgUnitId, "所属组织不能为空");
        String code = requireText(positionCode, "岗位编码不能为空");
        String name = requireText(positionName, "岗位名称不能为空");
        if (!CODE.matcher(code).matches()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "岗位编码只能由字母/数字/下划线/连字符组成（1-64 位）：" + code);
        }
        requireAssignableOrg(tenantId, org);
        if (mapper.countByCode(tenantId, code) > 0) {
            throw BizException.withData(OrgErrorCode.POSITION_CODE_DUPLICATED,
                    "positionCode=" + code, Map.of("position_code", code));
        }

        Instant now = clock.now();
        String id = idGenerator.nextId();
        String family = normalize(jobFamily);
        mapper.insertVersion(id, tenantId, org, code, name, family, true, 1, now, now,
                ActorContext.current());
        auditTrail.record("POSITION_CREATE", "POSITION", id, null, null,
                AuditTrail.diff("position_code", code, "position_name", name,
                        "org_unit_id", org, "job_family", family));
        return toView(requireCurrent(tenantId, id));
    }

    @Transactional
    public PositionView update(String positionId, String orgUnitId, String positionCode,
                               String positionName, String jobFamily) {
        String tenantId = TenantContext.require();
        Map<String, Object> current = requireCurrent(tenantId, positionId);
        String currentOrg = str(current, "orgUnitId");
        String currentCode = str(current, "positionCode");
        if (orgUnitId != null && !orgUnitId.isBlank() && !orgUnitId.trim().equals(currentOrg)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "岗位所属组织写入即锁定，调整归属必须走组织变更工单");
        }
        if (positionCode != null && !positionCode.isBlank() && !positionCode.trim().equals(currentCode)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "岗位编码写入即锁定、永不复用，不能修改");
        }
        String name = requireText(positionName, "岗位名称不能为空");
        String family = normalize(jobFamily);
        int version = (int) num(current, "versionNo");
        Instant now = clock.now();
        String actor = ActorContext.current();

        int closed = mapper.casCloseCurrent(tenantId, positionId, version, now, now, actor);
        if (closed == 0) {
            throw new BizException(KernelErrorCode.TEMPORAL_CONFLICT,
                    "岗位已被并发修改，请刷新后重试：" + positionId);
        }
        mapper.insertVersion(positionId, tenantId, currentOrg, currentCode, name, family,
                bool(current, "active"), version + 1, now, now, actor);
        auditTrail.record("POSITION_UPDATE", "POSITION", positionId,
                Map.of("version_no", version),
                Map.of("version_no", version + 1),
                AuditTrail.diff("position_name", str(current, "positionName"),
                        "new_position_name", name, "job_family", family));
        return toView(requireCurrent(tenantId, positionId));
    }

    /**
     * 停用（阻断式）。
     *
     * @param force 仅对"有在岗任职"开放；必须由前端二次确认后显式传 true，并写审计
     */
    @Transactional
    public PositionView disable(String positionId, boolean force) {
        String tenantId = TenantContext.require();
        Map<String, Object> current = requireCurrent(tenantId, positionId);
        if (!bool(current, "active")) {
            return toView(current);
        }
        // 顺序：先看在岗，再看授权。理由是可操作性——前端要能直接说
        // 「该岗位下有 N 人在岗，请先调岗再停用」；先报授权条数会让管理员先去回收，
        // 回收完再被在岗拦一次。两个阻断条件都在，只是提示顺序不同。
        long activeAssignments = mapper.countActiveAssignments(tenantId, positionId);
        if (activeAssignments > 0 && !force) {
            throw BizException.withData(OrgErrorCode.POSITION_HAS_ACTIVE_ASSIGNMENTS,
                    "positionId=" + positionId + ", activeAssignments=" + activeAssignments,
                    new PositionBlockData(positionId, (int) activeAssignments, 0));
        }
        long roleAssignments = mapper.countHotRoleAssignments(tenantId, positionId);
        if (roleAssignments > 0) {
            throw BizException.withData(OrgErrorCode.POSITION_HAS_ROLE_ASSIGNMENTS,
                    "positionId=" + positionId + ", roleAssignments=" + roleAssignments,
                    new PositionBlockData(positionId, 0, (int) roleAssignments));
        }

        int version = (int) num(current, "versionNo");
        Instant now = clock.now();
        String actor = ActorContext.current();
        int closed = mapper.casCloseCurrent(tenantId, positionId, version, now, now, actor);
        if (closed == 0) {
            throw new BizException(KernelErrorCode.TEMPORAL_CONFLICT,
                    "岗位已被并发修改，请刷新后重试：" + positionId);
        }
        mapper.insertVersion(positionId, tenantId, str(current, "orgUnitId"),
                str(current, "positionCode"), str(current, "positionName"),
                str(current, "jobFamily"), false, version + 1, now, now, actor);
        auditTrail.record(force ? "POSITION_DISABLE_FORCE" : "POSITION_DISABLE",
                "POSITION", positionId,
                Map.of("is_active", true),
                Map.of("is_active", false, "forced", force,
                        "active_assignment_count", activeAssignments),
                AuditTrail.diff("position_code", str(current, "positionCode"),
                        "is_active", false, "forced", force));
        return toView(requireCurrent(tenantId, positionId));
    }

    /**
     * 影响预览（只读）：在岗 N / 跨隔离单元 M / 空岗位 K + 岗位授权条数。
     *
     * <p>三个数的含义写进 DTO 注释，也由前端原样展示；不在这里合成一句含糊的"影响较大"。</p>
     */
    @Transactional(readOnly = true)
    public PositionImpactView impact(String positionId) {
        String tenantId = TenantContext.require();
        Map<String, Object> current = requireCurrent(tenantId, positionId);
        Map<String, Object> counts = mapper.selectImpact(tenantId, positionId);
        long inPost = counts == null ? 0 : num(counts, "inPostCount");
        long cross = counts == null ? 0 : num(counts, "crossUnitCount");
        long empty = counts == null ? 0 : num(counts, "emptyPostCount");
        long roleAssignments = mapper.countRoleAssignmentsForImpact(tenantId, positionId);
        return new PositionImpactView(positionId, str(current, "positionCode"),
                str(current, "positionName"), str(current, "orgUnitId"),
                inPost, cross, empty, roleAssignments);
    }

    /**
     * 无岗位在岗任职清单（只读，ADR-019 / 验收 #14）。
     *
     * <p>回答「有多少人处于无岗位来源状态」。这些人不会命中任何岗位授权，
     * 也不继承组织/上级岗位；清单只做核对，不提供批量补岗位入口（补岗位必须走
     * 调岗/任职变更，不能在这里原地改 {@code position_id}）。</p>
     */
    @Transactional(readOnly = true)
    public PositionUnassignedAssignmentsView unassignedAssignments() {
        String tenantId = TenantContext.require();
        long total = mapper.countUnassignedCurrentAssignments(tenantId);
        List<PositionUnassignedAssignmentsView.UnassignedAssignment> items =
                mapper.selectUnassignedCurrentAssignments(tenantId).stream()
                        .map(row -> new PositionUnassignedAssignmentsView.UnassignedAssignment(
                                str(row, "assignmentId"),
                                str(row, "partyId"),
                                str(row, "partyName"),
                                str(row, "orgUnitId"),
                                str(row, "orgUnitName"),
                                instant(row, "validFrom")))
                        .toList();
        return new PositionUnassignedAssignmentsView(total, items);
    }

    /* ------------------------------------------------------------------ */

    private Map<String, Object> requireCurrent(String tenantId, String positionId) {
        String id = requireText(positionId, "岗位 ID 不能为空");
        Map<String, Object> row = mapper.selectCurrentById(tenantId, id);
        if (row == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "岗位不存在：" + id);
        }
        return row;
    }

    private void requireAssignableOrg(String tenantId, String orgUnitId) {
        Map<String, Object> org = mapper.selectOrg(tenantId, orgUnitId);
        if (org == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                    "所属组织不存在：" + orgUnitId);
        }
        if ("DISSOLVED".equals(str(org, "lifecycleStatus"))) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "所属组织已撤销，不能在其下新建岗位：" + orgUnitId);
        }
    }

    private static String requireText(String value, String message) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, message);
        }
        return text;
    }

    private static String normalize(String value) {
        if (value == null) return null;
        String text = value.trim();
        return text.isEmpty() ? null : text;
    }

    private static PositionView toView(Map<String, Object> row) {
        return new PositionView(
                str(row, "positionId"),
                str(row, "positionCode"),
                str(row, "positionName"),
                str(row, "orgUnitId"),
                str(row, "orgUnitName"),
                str(row, "jobFamily"),
                bool(row, "active"),
                num(row, "inPostCount"));
    }

    private static String str(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) value = row.get(key.toLowerCase());
        return value == null ? null : String.valueOf(value);
    }

    private static boolean bool(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) value = row.get(key.toLowerCase());
        return Boolean.TRUE.equals(value) || "t".equals(String.valueOf(value));
    }

    private static long num(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) value = row.get(key.toLowerCase());
        return value instanceof Number number ? number.longValue() : 0L;
    }

    /** JDBC 返回值可能是 Timestamp / Instant；缺失时返回 null（不伪造时间）。 */
    private static Instant instant(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) value = row.get(key.toLowerCase());
        if (value instanceof Instant instant) return instant;
        if (value instanceof java.sql.Timestamp timestamp) return timestamp.toInstant();
        if (value instanceof java.time.OffsetDateTime odt) return odt.toInstant();
        return null;
    }
}
