package com.orgauth.org.app;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.error.OrgViewErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.org.infra.OrgViewMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 架构视图管理（org_view_definition 的在线配置）。
 *
 * <p>视图编码是契约的一部分（前端标签、组织树查询、授权维度都按它定位），因此：
 * <ul>
 *   <li>编码只允许 {@code ^[A-Z][A-Z0-9_]*$}，一旦创建不可修改；</li>
 *   <li>显示名 {@code view_name} 可改，前端一律读这个字段，不再写死“行政架构/管理架构/虚拟架构”；</li>
 *   <li>停用前必须确认该视图没有组织节点——否则组织树会静默变空，用户只会看到“网络异常”。</li>
 * </ul>
 *
 * <p>写操作全部落审计：动作 {@code ORG_VIEW_CREATE} / {@code ORG_VIEW_UPDATE}，
 * 实体 {@code ORG_VIEW}。审计与业务同事务，写不进去就一起回滚。</p>
 */
@Service
public class OrgViewAdminService {

    /** 视图编码唯一合法形态：大写字母开头，后续大写字母/数字/下划线。 */
    static final Pattern VIEW_CODE_PATTERN = Pattern.compile("^[A-Z][A-Z0-9_]*$");
    static final int MAX_VIEW_CODE_LENGTH = 32;
    /** 与前端提示、CreateOrgUnitRequest 的 @Pattern 共用同一句人话。 */
    static final String VIEW_CODE_REQUIREMENT =
            "要求：大写字母开头，仅含 A-Z、0-9、下划线，长度 1–32。";
    static final int MAX_VIEW_NAME_LENGTH = 200;

    private static final Set<String> ALLOWED_NATURES = Set.of("EMPLOYMENT", "VIRTUAL", "HYBRID");
    private static final Set<String> ALLOWED_CARRIERS = Set.of("ASSIGNMENT", "ORG_MEMBERSHIP", "BOTH");

    private final OrgViewMapper mapper;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;
    private final ObjectMapper objectMapper;
    private final AuditTrail auditTrail;

    public OrgViewAdminService(OrgViewMapper mapper, IdGenerator idGenerator, ClockProvider clock,
                               ObjectMapper objectMapper, AuditTrail auditTrail) {
        this.mapper = mapper;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.objectMapper = objectMapper;
        this.auditTrail = auditTrail;
    }

    /** 列表：默认包含已停用视图（管理页要能解释“为什么这个视图不能选了”）。 */
    @Transactional(readOnly = true)
    public List<OrgViewItem> list(boolean activeOnly) {
        String tenantId = TenantContext.require();
        return mapper.selectViews(tenantId, activeOnly).stream().map(this::toItem).toList();
    }

    /** 新建视图。编码重复（含已停用）→ 409；编码/名称不合法 → 400。 */
    @Transactional
    public OrgViewItem create(String viewCode, String viewName, List<String> allowedOrgNatures,
                              String membershipCarrier, Boolean participatesInLegalReporting,
                              Boolean isActive) {
        String tenantId = TenantContext.require();
        String code = requireCode(viewCode);
        String name = requireName(viewName);
        List<String> natures = normalizeNatures(allowedOrgNatures, List.of("EMPLOYMENT"));
        String carrier = normalizeCarrier(membershipCarrier, "ASSIGNMENT");
        boolean legalReporting = Boolean.TRUE.equals(participatesInLegalReporting);
        boolean active = isActive == null || isActive;

        if (mapper.selectViewByCode(tenantId, code) != null) {
            throw BizException.withData(OrgViewErrorCode.VIEW_CODE_DUPLICATE,
                    "视图编码 " + code + " 已存在，请更换后再提交",
                    Map.of("conflict_field", "view_code", "existing_code", code));
        }

        String viewId = idGenerator.nextId();
        Instant now = clock.now();
        String actorId = ActorContext.current();
        mapper.insertView(viewId, tenantId, code, name, toJson(natures), carrier,
                legalReporting, active, actorId, now);

        auditTrail.record("ORG_VIEW_CREATE", "ORG_VIEW", viewId,
                null, Map.of("view_code", code, "view_name", name, "is_active", active),
                AuditTrail.diff("view_code", code, "view_name", name,
                        "allowed_org_natures", natures, "membership_carrier", carrier,
                        "participates_in_legal_reporting", legalReporting, "is_active", active));

        return new OrgViewItem(code, name, active, natures, carrier, legalReporting);
    }

    /**
     * 修改视图：view_code 不可改（路径参数定位），其余字段按“传了才改”合并。
     *
     * <p>停用带节点的视图返回 409 {@code TS-ORG-1007}，data 里带 {@code node_count}，
     * 让前端能提示“先迁移/撤销这些节点”，而不是只说一句失败。</p>
     */
    @Transactional
    public OrgViewItem update(String viewCode, String viewName, List<String> allowedOrgNatures,
                              String membershipCarrier, Boolean participatesInLegalReporting,
                              Boolean isActive) {
        String tenantId = TenantContext.require();
        String code = requireCode(viewCode);
        Map<String, Object> existing = mapper.selectViewByCode(tenantId, code);
        if (existing == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "视图不存在：" + code);
        }

        String viewId = str(existing, "viewId");
        String oldName = str(existing, "viewName");
        boolean oldActive = bool(existing, "isActive");
        List<String> oldNatures = parseNatures(str(existing, "allowedOrgNatures"));
        String oldCarrier = str(existing, "membershipCarrier");
        boolean oldLegal = bool(existing, "participatesInLegalReporting");

        String name = viewName == null ? oldName : requireName(viewName);
        List<String> natures = allowedOrgNatures == null
                ? oldNatures : normalizeNatures(allowedOrgNatures, oldNatures);
        String carrier = membershipCarrier == null
                ? oldCarrier : normalizeCarrier(membershipCarrier, oldCarrier);
        boolean legalReporting = participatesInLegalReporting == null
                ? oldLegal : participatesInLegalReporting;
        boolean active = isActive == null ? oldActive : isActive;

        if (oldActive && !active) {
            long nodes = mapper.countCurrentNodes(tenantId, viewId);
            if (nodes > 0) {
                throw BizException.withData(OrgViewErrorCode.VIEW_HAS_NODES,
                        "视图「" + oldName + "」下仍有 " + nodes + " 个组织节点，请先迁移或撤销后再停用",
                        Map.of("view_code", code, "node_count", nodes));
            }
        }

        Instant now = clock.now();
        String actorId = ActorContext.current();
        mapper.updateView(tenantId, viewId, name, toJson(natures), carrier,
                legalReporting, active, actorId, now);

        auditTrail.record("ORG_VIEW_UPDATE", "ORG_VIEW", viewId,
                Map.of("view_name", oldName, "is_active", oldActive),
                Map.of("view_name", name, "is_active", active),
                AuditTrail.diff("view_code", code, "view_name", name,
                        "allowed_org_natures", natures, "membership_carrier", carrier,
                        "participates_in_legal_reporting", legalReporting, "is_active", active));

        return new OrgViewItem(code, name, active, natures, carrier, legalReporting);
    }

    private static String requireCode(String raw) {
        String code = raw == null ? null : raw.trim();
        if (code == null || code.isEmpty() || code.length() > MAX_VIEW_CODE_LENGTH
                || !VIEW_CODE_PATTERN.matcher(code).matches()) {
            String current = (raw == null || raw.isBlank()) ? "空" : raw.trim();
            throw BizException.withData(KernelErrorCode.INVALID_ARGUMENT,
                    "字段不合法：视图编码 view_code（当前值「" + current + "」）。"
                            + VIEW_CODE_REQUIREMENT,
                    Map.of("invalid_fields", List.of("view_code"), "rejected_value", current));
        }
        return code;
    }

    private static String requireName(String raw) {
        String name = raw == null ? null : raw.trim();
        if (name == null || name.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "view_name 不能为空");
        }
        if (name.length() > MAX_VIEW_NAME_LENGTH) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "view_name 长度不能超过 " + MAX_VIEW_NAME_LENGTH);
        }
        return name;
    }

    private static List<String> normalizeNatures(List<String> raw, List<String> fallback) {
        if (raw == null) return fallback;
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String value : raw) {
            String nature = value == null ? "" : value.trim().toUpperCase();
            if (!ALLOWED_NATURES.contains(nature)) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "allowed_org_natures 只允许 EMPLOYMENT / VIRTUAL / HYBRID：" + value);
            }
            if (seen.add(nature)) out.add(nature);
        }
        if (out.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "allowed_org_natures 不能为空数组");
        }
        return out;
    }

    private static String normalizeCarrier(String raw, String fallback) {
        if (raw == null) return fallback;
        String carrier = raw.trim().toUpperCase();
        if (!ALLOWED_CARRIERS.contains(carrier)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "membership_carrier 只允许 ASSIGNMENT / ORG_MEMBERSHIP / BOTH：" + raw);
        }
        return carrier;
    }

    private String toJson(List<String> values) {
        try {
            return objectMapper.writeValueAsString(values);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("allowed_org_natures 序列化失败：" + values, e);
        }
    }

    private List<String> parseNatures(String json) {
        if (json == null || json.isBlank()) return List.of("EMPLOYMENT");
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {
            });
        } catch (Exception e) {
            return List.of("EMPLOYMENT");
        }
    }

    private OrgViewItem toItem(Map<String, Object> row) {
        String allowed = str(row, "allowedOrgNatures");
        List<String> natures;
        try {
            natures = allowed == null || allowed.isBlank()
                    ? List.of()
                    : objectMapper.readValue(allowed, new TypeReference<List<String>>() {
                    });
        } catch (Exception e) {
            natures = List.of();
        }
        return new OrgViewItem(str(row, "viewCode"), str(row, "viewName"), bool(row, "isActive"),
                natures, str(row, "membershipCarrier"), bool(row, "participatesInLegalReporting"));
    }

    private static String str(Map<String, Object> row, String key) {
        Object value = row == null ? null : row.get(key);
        if (value == null && row != null) value = row.get(key.toLowerCase());
        return value == null ? null : String.valueOf(value);
    }

    private static boolean bool(Map<String, Object> row, String key) {
        Object value = row == null ? null : row.get(key);
        if (value == null && row != null) value = row.get(key.toLowerCase());
        return Boolean.TRUE.equals(value) || "t".equals(String.valueOf(value));
    }

    /** 视图输出：字段名由全局 SNAKE_CASE 策略转换（view_code / allowed_org_natures ...）。 */
    public record OrgViewItem(String viewCode, String viewName, boolean isActive,
                              List<String> allowedOrgNatures, String membershipCarrier,
                              boolean participatesInLegalReporting) {
    }
}
