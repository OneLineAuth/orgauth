package com.orgauth.authz.app;

import com.orgauth.authz.infra.IdentityLinkAdminMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.IdentityLinkErrorCode;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** identity_link 绠＄悊锛氬垪琛ㄣ€佸垱寤恒€佹洿鏂帮紙鍋滅敤锛夈€?*/
@Service
public class IdentityLinkAdminService {

    private static final List<String> ROLES =
            List.of("auditor", "operator", "tenant_admin", "platform_admin");

    private final IdentityLinkAdminMapper mapper;
    private final IdGenerator idGenerator;
    private final AuditTrail auditTrail;

    public IdentityLinkAdminService(IdentityLinkAdminMapper mapper, IdGenerator idGenerator,
                                    AuditTrail auditTrail) {
        this.mapper = mapper;
        this.idGenerator = idGenerator;
        this.auditTrail = auditTrail;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(int limit) {
        return mapper.list(TenantContext.require(), Math.min(Math.max(limit, 1), 200));
    }

    @Transactional
    public Map<String, Object> create(LinkRequest request) {
        String tenant = TenantContext.require();
        validate(request);
        String id = idGenerator.nextId();
        String issuer = request.issuer().trim();
        String username = request.externalUsername().trim();
        try {
            mapper.insert(id, tenant, issuer, blankToNull(request.externalSubject()), username,
                    request.partyId().trim(), request.adminRole().trim(),
                    request.isActive() == null || request.isActive(),
                    ActorContext.current(), Instant.now());
        } catch (DataIntegrityViolationException e) {
            if (isUniqueViolation(e)) {
                throw new BizException(IdentityLinkErrorCode.DUPLICATE_MAPPING,
                        "该外部账号已绑定到另一个主体：" + issuer + " / " + username,
                        Map.of("retriable", false, "issuer", issuer,
                                "external_username", username));
            }
            throw e;
        }
        auditTrail.record("IDENTITY_LINK_CREATE", "IDENTITY_LINK", id, null, null,
                AuditTrail.diff("issuer", issuer, "username", username,
                        "party_id", request.partyId(), "role", request.adminRole()));
        return mapper.find(tenant, id);
    }

    @Transactional
    public Map<String, Object> update(String linkId, LinkRequest request) {
        String tenant = TenantContext.require();
        validate(request);
        int updated = mapper.update(tenant, linkId, request.partyId().trim(), request.adminRole().trim(),
                request.isActive() == null || request.isActive(), blankToNull(request.externalSubject()),
                ActorContext.current(), Instant.now());
        if (updated == 0) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "identity link not found");
        }
        auditTrail.record("IDENTITY_LINK_UPDATE", "IDENTITY_LINK", linkId, null, null,
                AuditTrail.diff("party_id", request.partyId(), "role", request.adminRole(),
                        "active", request.isActive()));
        return mapper.find(tenant, linkId);
    }

    private void validate(LinkRequest request) {
        if (blank(request.issuer()) || blank(request.externalUsername()) || blank(request.partyId())
                || blank(request.adminRole())) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "issuer/username/party_id/admin_role 涓嶈兘涓虹┖");
        }
        if (!ROLES.contains(request.adminRole().trim())) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "admin_role 闈炴硶");
        }
    }

    private static boolean isUniqueViolation(Throwable error) {
        Throwable cur = error;
        while (cur != null) {
            if (cur instanceof java.sql.SQLException sql && "23505".equals(sql.getSQLState())) {
                String message = sql.getMessage() == null ? "" : sql.getMessage();
                return message.contains("uk_identity_link_user") || message.contains("identity_link");
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static boolean blank(String v) {
        return v == null || v.isBlank();
    }

    private static String blankToNull(String v) {
        return blank(v) ? null : v.trim();
    }

    public record LinkRequest(String issuer, String externalSubject, String externalUsername,
                               String partyId, String adminRole, Boolean isActive) {
    }
}

