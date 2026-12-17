package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.infra.PositionLookupMapper;
import com.orgauth.authz.infra.RoleAdminMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.contract.authz.RoleAssignmentBlockData;
import com.orgauth.contract.common.PageResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 角色只读 API + 停用的代码级测试：列表分页/过滤、停用阻断、停用成功、停用幂等。
 */
@ExtendWith(MockitoExtension.class)
class RoleAdminLifecycleTest {

    private static final String TENANT = "T-ROLE";
    private static final String ACTOR = "P-ROLE";
    private static final String ROLE_CODE = "DEPT_MANAGER";
    private static final String ROLE_ID = "R-1";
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
    @DisplayName("列表分页：page=2&size=20 时 offset=20，空白 keyword 视为不过滤")
    void listPaginatesWithOffset() {
        when(mapper.countRoles(TENANT, null, false)).thenReturn(2);
        when(mapper.selectRolePage(TENANT, null, false, 20, 20)).thenReturn(List.of(
                Map.of("roleCode", "DEPT_MANAGER", "roleName", "部门经理",
                        "scopeType", "ORG", "isActive", true),
                Map.of("roleCode", "AUDITOR", "roleName", "审计员",
                        "scopeType", "GLOBAL", "isActive", false)));

        PageResult<RoleAdminAppService.RoleListItem> page = service.listRoles("   ", false, 2, 20);

        assertThat(page.total()).isEqualTo(2);
        assertThat(page.page()).isEqualTo(2);
        assertThat(page.size()).isEqualTo(20);
        assertThat(page.items()).hasSize(2);
        assertThat(page.items().get(0).roleCode()).isEqualTo("DEPT_MANAGER");
        assertThat(page.items().get(0).isActive()).isTrue();
        assertThat(page.items().get(1).roleCode()).isEqualTo("AUDITOR");
        assertThat(page.items().get(1).isActive()).isFalse();
        verify(mapper).countRoles(TENANT, null, false);
        verify(mapper).selectRolePage(TENANT, null, false, 20, 20);
    }

    @Test
    @DisplayName("列表过滤：keyword 去空格、active_only=true，size 超上限被收口到 100")
    void listFiltersByKeywordAndActiveOnlyAndCapsSize() {
        when(mapper.countRoles(TENANT, "ord", true)).thenReturn(1);
        when(mapper.selectRolePage(TENANT, "ord", true, 0, 100)).thenReturn(List.of(
                Map.of("roleCode", "ORDER_ADMIN", "roleName", "订单管理员",
                        "scopeType", "ORG", "isActive", true)));

        PageResult<RoleAdminAppService.RoleListItem> page = service.listRoles("  ord  ", true, 0, 500);

        assertThat(page.page()).isEqualTo(1);
        assertThat(page.size()).isEqualTo(100);
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).roleCode()).isEqualTo("ORDER_ADMIN");
        verify(mapper).countRoles(TENANT, "ord", true);
        verify(mapper).selectRolePage(TENANT, "ord", true, 0, 100);
    }

    @Test
    @DisplayName("角色详情：返回 assignment_count，供前端页签角标显示已分配人数")
    void roleDetailExposesAssignmentCount() {
        when(mapper.selectRoleDetail(TENANT, ROLE_CODE)).thenReturn(Map.of(
                "roleCode", ROLE_CODE, "roleName", "部门经理", "scopeType", "ORG",
                "isActive", true, "permissionCount", 6, "assignmentCount", 3));

        RoleAdminAppService.RoleDetail detail = service.roleDetail(ROLE_CODE);

        assertThat(detail.roleCode()).isEqualTo(ROLE_CODE);
        assertThat(detail.permissionCount()).isEqualTo(6);
        assertThat(detail.assignmentCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("权限配置：permissions 元素带 permission_name，供按名称搜索")
    void rolePermissionsIncludePermissionName() {
        when(mapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);
        when(mapper.selectPermissionBindings(TENANT, ROLE_ID)).thenReturn(List.of(
                Map.of("permissionCode", "role:update", "permissionName", "修改角色",
                        "granted", true)));

        RoleAdminAppService.RolePermissionView view = service.rolePermissions(ROLE_CODE);

        assertThat(view.permissions()).hasSize(1);
        assertThat(view.permissions().get(0).permissionName()).isEqualTo("修改角色");
    }

    @Test
    @DisplayName("停用被阻断：存在未闭合分配时 409 TS-ROLE-1001，data 带 assignment_count，不写库不写审计")
    void disableBlockedByOpenAssignments() {
        when(mapper.selectRoleState(TENANT, ROLE_CODE))
                .thenReturn(Map.of("roleId", ROLE_ID, "isActive", true));
        when(mapper.countOpenRoleAssignments(TENANT, ROLE_ID)).thenReturn(2);

        BizException ex = assertThrows(BizException.class, () -> service.disableRole(ROLE_CODE));
        assertThat(ex.getCode()).isEqualTo("TS-ROLE-1001");
        assertThat(ex.getHttpStatus()).isEqualTo(409);
        assertThat(ex.getData()).isEqualTo(new RoleAssignmentBlockData(2));

        verify(mapper, never()).disableRole(any(), any(), any(), any());
        verifyNoInteractions(auditTrail);
    }

    @Test
    @DisplayName("停用成功：is_active 置 false、递增 policy_version、写 ROLE_DISABLE 审计")
    void disableSucceedsAndWritesAudit() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.selectRoleState(TENANT, ROLE_CODE))
                .thenReturn(Map.of("roleId", ROLE_ID, "isActive", true));
        when(mapper.countOpenRoleAssignments(TENANT, ROLE_ID)).thenReturn(0);
        when(mapper.disableRole(TENANT, ROLE_ID, ACTOR, NOW)).thenReturn(1);
        when(mapper.bumpPolicyVersion(TENANT, ACTOR, NOW)).thenReturn(1);

        RoleAdminAppService.RoleDisableResult result = service.disableRole(ROLE_CODE);

        assertThat(result.roleCode()).isEqualTo(ROLE_CODE);
        assertThat(result.isActive()).isFalse();
        assertThat(result.alreadyDisabled()).isFalse();
        verify(mapper).disableRole(TENANT, ROLE_ID, ACTOR, NOW);
        verify(mapper).bumpPolicyVersion(TENANT, ACTOR, NOW);
        verify(auditTrail).record(eq("ROLE_DISABLE"), eq("ROLE"), eq(ROLE_ID),
                any(), any(), any());
    }

    @Test
    @DisplayName("停用幂等：已停用角色再次停用直接成功，不再校验分配、不重复写审计")
    void disableIsIdempotentWhenAlreadyInactive() {
        when(mapper.selectRoleState(TENANT, ROLE_CODE))
                .thenReturn(Map.of("roleId", ROLE_ID, "isActive", false));

        RoleAdminAppService.RoleDisableResult result = service.disableRole(ROLE_CODE);

        assertThat(result.isActive()).isFalse();
        assertThat(result.alreadyDisabled()).isTrue();
        verify(mapper, never()).countOpenRoleAssignments(any(), any());
        verify(mapper, never()).disableRole(any(), any(), any(), any());
        verifyNoInteractions(auditTrail);
    }
}
