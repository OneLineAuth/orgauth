package com.orgauth.authz.app;

import com.orgauth.authz.infra.IdentityLinkAdminMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IdentityLinkAdminServiceTest {

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void duplicateIdentityMappingReturns409Not503() {
        TenantContext.set("T-DEMO");
        IdentityLinkAdminMapper mapper = mock(IdentityLinkAdminMapper.class);
        when(mapper.insert(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any(), any()))
                .thenThrow(new DataIntegrityViolationException("duplicate",
                        new SQLException("duplicate key uk_identity_link_user", "23505")));
        IdGenerator ids = mock(IdGenerator.class);
        when(ids.nextId()).thenReturn("LINK-1");
        IdentityLinkAdminService service = new IdentityLinkAdminService(
                mapper, ids, mock(AuditTrail.class));

        BizException ex = assertThrows(BizException.class, () -> service.create(
                new IdentityLinkAdminService.LinkRequest(
                        "corp", null, "zhangsan", "P-1", "operator", true)));

        assertEquals("TS-IDL-1001", ex.getCode());
        assertEquals(409, ex.getHttpStatus());
        assertEquals(false, ex.getData() != null && Boolean.TRUE.equals(
                ((java.util.Map<?, ?>) ex.getData()).get("retriable")));
    }
}
