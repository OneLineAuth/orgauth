package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.infra.PositionLookupMapper;
import com.orgauth.authz.infra.RoleAdminMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 角色授权审计写入点（代码级）：授功能权限 / 授权角色载体 / 回收权限。
 */
@ExtendWith(MockitoExtension.class)
class RoleAdminAuditTest {

    private static final String TENANT = "T-AUDIT";
    private static final String ACTOR = "P-AUDIT";
    private static final String ROLE = "R-1";
    private static final String PERMISSION = "P-1";
    private static final Instant NOW = Instant.parse("2026-11-10T08:00:00Z");

    @Mock
    private RoleAdminMapper mapper;
    @Mock
    private IdGenerator idGenerator;
    @Mock
    private ClockProvider clock;
    @Mock
    private AuditTrail auditTrail;
    @Mock
    private PositionLookupMapper positionLookup;

    private RoleAdminAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        ActorContext.set(ACTOR);
        service = new RoleAdminAppService(mapper, idGenerator, clock, new ObjectMapper(),
                auditTrail, positionLookup);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        ActorContext.clear();
    }

    @Test
    @DisplayName("ROLE_PERMISSION_GRANT 写审计")
    void grantWritesAudit() {
        when(clock.now()).thenReturn(NOW);
        when(idGenerator.nextId()).thenReturn("NEW-ID");
        when(mapper.selectRoleIdByCode(TENANT, "DEPT_MANAGER")).thenReturn(ROLE);
        when(mapper.selectPermissionIdByCode(TENANT, "order:delete")).thenReturn(PERMISSION);
        when(mapper.countCurrentRolePermission(TENANT, ROLE, PERMISSION)).thenReturn(0);
        when(mapper.insertRolePermission(any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(mapper.bumpPolicyVersion(any(), any(), any())).thenReturn(1);

        service.grantPermission("DEPT_MANAGER", "order:delete", null);

        verify(auditTrail).record(eq("ROLE_PERMISSION_GRANT"), eq("ROLE_PERMISSION"),
                eq("NEW-ID"), isNull(), isNull(), any());
    }

    @Test
    @DisplayName("ROLE_ASSIGNMENT_CREATE 写审计")
    void assignWritesAudit() {
        when(clock.now()).thenReturn(NOW);
        when(idGenerator.nextId()).thenReturn("NEW-ID");
        when(mapper.selectRoleIdByCode(TENANT, "DEPT_MANAGER")).thenReturn(ROLE);
        when(mapper.countCurrentRoleAssignment(TENANT, ROLE, "ASSIGNMENT", "A-1")).thenReturn(0);
        when(mapper.insertRoleAssignment(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);
        when(mapper.bumpPolicyVersion(any(), any(), any())).thenReturn(1);

        service.assignRole("DEPT_MANAGER", "ASSIGNMENT", "A-1", null);

        verify(auditTrail).record(eq("ROLE_ASSIGNMENT_CREATE"), eq("ROLE_ASSIGNMENT"),
                eq("NEW-ID"), isNull(), isNull(), any());
    }

    @Test
    @DisplayName("ROLE_PERMISSION_REVOKE 写审计")
    void revokeWritesAudit() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectRoleIdByCode(TENANT, "DEPT_MANAGER")).thenReturn(ROLE);
        when(mapper.selectPermissionIdByCode(TENANT, "order:delete")).thenReturn(PERMISSION);
        when(mapper.revokeRolePermission(any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(mapper.bumpPolicyVersion(any(), any(), any())).thenReturn(1);

        service.revokePermission("DEPT_MANAGER", "order:delete", null);

        verify(auditTrail).record(eq("ROLE_PERMISSION_REVOKE"), eq("ROLE_PERMISSION"),
                eq(ROLE), isNull(), isNull(), any());
    }
}
