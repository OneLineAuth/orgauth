package com.orgauth.authz.app;

import com.orgauth.authz.infra.ExplicitDenyMapper;
import com.orgauth.authz.infra.ResourceAdminMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 显式拒绝规则维护：party + action + 可选资源范围。 */
@Service
public class ExplicitDenyService {

    private final ExplicitDenyMapper mapper;
    private final ResourceAdminMapper resourceMapper;
    private final IdGenerator idGenerator;
    private final AuditTrail auditTrail;

    public ExplicitDenyService(ExplicitDenyMapper mapper, ResourceAdminMapper resourceMapper,
                               IdGenerator idGenerator, AuditTrail auditTrail) {
        this.mapper = mapper;
        this.resourceMapper = resourceMapper;
        this.idGenerator = idGenerator;
        this.auditTrail = auditTrail;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(int limit) {
        return mapper.list(TenantContext.require(), Math.min(Math.max(limit, 1), 200));
    }

    @Transactional
    public Map<String, Object> create(Item item) {
        String tenant = TenantContext.require();
        validate(tenant, item);
        String id = idGenerator.nextId();
        mapper.insert(id, tenant, item.partyId().trim(), item.action().trim(),
                blankToNull(item.resourceType()), blankToNull(item.orgId()),
                item.reason().trim(), item.isActive() == null || item.isActive(),
                ActorContext.current(), Instant.now());
        auditTrail.record("DENY_RULE_CREATE", "EXPLICIT_DENY", id, null, null,
                AuditTrail.diff("party_id", item.partyId(), "action", item.action(),
                        "resource_type", item.resourceType(), "org_id", item.orgId()));
        return mapper.find(tenant, id);
    }

    @Transactional
    public Map<String, Object> update(String denyId, Item item) {
        String tenant = TenantContext.require();
        validate(tenant, item);
        int updated = mapper.update(tenant, denyId, item.action().trim(), blankToNull(item.resourceType()),
                blankToNull(item.orgId()), item.reason().trim(),
                item.isActive() == null || item.isActive(), ActorContext.current(), Instant.now());
        if (updated == 0) throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "拒绝规则不存在");
        auditTrail.record("DENY_RULE_UPDATE", "EXPLICIT_DENY", denyId, null, null,
                AuditTrail.diff("action", item.action(), "resource_type", item.resourceType(),
                        "org_id", item.orgId(), "reason", item.reason(), "active", item.isActive()));
        return mapper.find(tenant, denyId);
    }

    /**
     * 停用（软删除）：保留规则行与审计痕迹，只把 is_active 置 false。
     * 下一次 /check 就不再命中，无需重启或清缓存。
     */
    @Transactional
    public Map<String, Object> deactivate(String denyId) {
        String tenant = TenantContext.require();
        int updated = mapper.deactivate(tenant, denyId, ActorContext.current(), Instant.now());
        if (updated == 0) throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "拒绝规则不存在");
        auditTrail.record("DENY_RULE_DEACTIVATE", "EXPLICIT_DENY", denyId, null, null,
                AuditTrail.diff("is_active", true, "is_active_after", false));
        return mapper.find(tenant, denyId);
    }

    private void validate(String tenant, Item item) {
        if (item == null || blank(item.partyId()) || blank(item.action()) || blank(item.reason())) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "party_id、action、reason 不能为空");
        }
        if (!item.action().contains(":")) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "action 必须为 resource:action");
        }
        String resourceType = blankToNull(item.resourceType());
        if (resourceType == null) {
            return;
        }
        // 配了不存在的资源类型时规则永远不会命中，且不会报错；必须在写入入口拦下。
        Map<String, Object> resource = resourceMapper.selectResourceByCode(tenant, resourceType);
        if (resource == null) {
            throw BizException.withData(KernelErrorCode.INVALID_ARGUMENT,
                    "resource_type 不存在：" + resourceType
                            + "（请先在资源目录注册）",
                    Map.of("field", "resource_type", "resource_type", resourceType));
        }
        if (!isActive(resource)) {
            throw BizException.withData(KernelErrorCode.INVALID_ARGUMENT,
                    "resource_type 已停用：" + resourceType + "（停用资源不能配置禁止事项）",
                    Map.of("field", "resource_type", "resource_type", resourceType,
                            "reason", "RESOURCE_DISABLED"));
        }
        // 动作必须真实属于所选资源：否则会写出一条永远不会命中的规则。
        String action = item.action().trim();
        if (resourceMapper.countActionInResource(tenant, resourceType, action) == 0) {
            throw BizException.withData(KernelErrorCode.INVALID_ARGUMENT,
                    "动作 " + action + " 不属于资源 " + resourceType,
                    Map.of("field", "action", "action", action, "resource_type", resourceType,
                            "reason", "ACTION_NOT_IN_RESOURCE"));
        }
    }

    /** 资源投影里 is_active 可能是 Boolean 或 PG 驱动的 "t"/"f"。 */
    private static boolean isActive(Map<String, Object> resource) {
        Object value = resource.get("isActive");
        if (value == null) {
            value = resource.get("is_active");
        }
        return Boolean.TRUE.equals(value) || "t".equals(String.valueOf(value));
    }

    private static boolean blank(String v) {
        return v == null || v.isBlank();
    }

    private static String blankToNull(String v) {
        return blank(v) ? null : v.trim();
    }

    public record Item(String partyId, String action, String resourceType, String orgId,
                       String reason, Boolean isActive) {
    }
}
