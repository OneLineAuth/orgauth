package com.orgauth.authz.app;

import com.orgauth.authz.infra.ResourceOwnershipMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 可选的资源归属索引维护；不接管业务主数据。 */
@Service
public class ResourceOwnershipService {

    private final ResourceOwnershipMapper mapper;
    private final AuditTrail auditTrail;

    public ResourceOwnershipService(ResourceOwnershipMapper mapper, AuditTrail auditTrail) {
        this.mapper = mapper;
        this.auditTrail = auditTrail;
    }

    @Transactional
    public Map<String, Object> upsert(Item item) {
        String tenant = TenantContext.require();
        validate(item);
        mapper.upsert(tenant, item.resourceType().trim(), item.resourceId().trim(),
                item.orgId().trim(), blankToNull(item.ownerPartyId()),
                ActorContext.current(), Instant.now());
        auditTrail.record("RESOURCE_OWNERSHIP_UPSERT", "RESOURCE_OWNERSHIP",
                item.resourceType() + ":" + item.resourceId(), null, null,
                AuditTrail.diff("org_id", item.orgId(), "owner_party_id", item.ownerPartyId()));
        return mapper.find(tenant, item.resourceType().trim(), item.resourceId().trim());
    }

    @Transactional
    public int upsertBatch(List<Item> items) {
        if (items == null || items.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "items 不能为空");
        }
        if (items.size() > 500) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "单批最多 500 条");
        }
        String tenant = TenantContext.require();
        String operator = ActorContext.current();
        Instant now = Instant.now();
        for (Item item : items) {
            validate(item);
            mapper.upsert(tenant, item.resourceType().trim(), item.resourceId().trim(),
                    item.orgId().trim(), blankToNull(item.ownerPartyId()), operator, now);
        }
        auditTrail.record("RESOURCE_OWNERSHIP_BATCH", "RESOURCE_OWNERSHIP",
                "batch:" + now.toEpochMilli(), null, null,
                AuditTrail.diff("rows", items.size()));
        return items.size();
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(int limit) {
        return mapper.list(TenantContext.require(), Math.min(Math.max(limit, 1), 200));
    }

    private void validate(Item item) {
        if (item == null || blank(item.resourceType()) || blank(item.resourceId()) || blank(item.orgId())) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "resource_type、resource_id、org_id 不能为空");
        }
    }

    private static boolean blank(String v) {
        return v == null || v.isBlank();
    }

    private static String blankToNull(String v) {
        return blank(v) ? null : v.trim();
    }

    public record Item(String resourceType, String resourceId, String orgId, String ownerPartyId) {
    }

    public record BatchRequest(List<Item> items) {
    }
}
