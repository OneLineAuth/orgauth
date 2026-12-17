package com.orgauth.authz.app;

import com.orgauth.authz.domain.RolePermission;
import com.orgauth.authz.domain.RolePermissionRepository;
import com.orgauth.authz.domain.RoleScopePolicy;
import com.orgauth.authz.domain.RoleScopePolicyRepository;
import com.orgauth.authz.infra.RoleAdminMapper;
import com.orgauth.authz.infra.RoleLifecycleMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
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
 * E4 角色生命周期（创建 / 复制）的代码级测试。
 *
 * <p>覆盖四条硬要求：编码正则、重码 409、复制后权限数与源一致、复制不带走历史版本。
 * "历史版本"在应用层的表现是可复制集合来自 Mapper 的热行查询，因此这里既断言
 * 只插入 Mapper 返回的热行，也用 {@code RoleLifecycleMapperSqlTest} 锁住 SQL 的双轴热行条件。</p>
 */
@ExtendWith(MockitoExtension.class)
class RoleLifecycleAppServiceTest {

    private static final String TENANT = "T-LIFECYCLE";
    private static final String ACTOR = "P-LIFECYCLE";
    private static final Instant NOW = Instant.parse("2026-11-12T08:00:00Z");

    @Mock
    private RoleAdminMapper roleAdminMapper;
    @Mock
    private RoleLifecycleMapper lifecycleMapper;
    @Mock
    private RolePermissionRepository rolePermissionRepository;
    @Mock
    private RoleScopePolicyRepository roleScopePolicyRepository;
    @Mock
    private IdGenerator idGenerator;
    @Mock
    private ClockProvider clock;
    @Mock
    private AuditTrail auditTrail;

    private RoleLifecycleAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        ActorContext.set(ACTOR);
        service = new RoleLifecycleAppService(roleAdminMapper, lifecycleMapper,
                rolePermissionRepository, roleScopePolicyRepository,
                idGenerator, clock, auditTrail);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        ActorContext.clear();
    }

    @ParameterizedTest(name = "非法角色编码 {0} → 400")
    @ValueSource(strings = {"dept_manager", "1DEPT", "DEPT-MANAGER", "DEPT MANAGER", "deptManager"})
    @DisplayName("创建：role_code 不匹配 ^[A-Z][A-Z0-9_]*$ → 400，不写库")
    void createRejectsInvalidRoleCode(String invalidCode) {
        BizException ex = assertThrows(BizException.class,
                () -> service.create(invalidCode, "部门经理", "ORG"));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9001");
        assertThat(ex.getHttpStatus()).isEqualTo(400);
        verifyNoInteractions(lifecycleMapper, rolePermissionRepository, roleScopePolicyRepository,
                auditTrail);
    }

    @Test
    @DisplayName("创建：scope_type 非 GLOBAL/ORG/VIRTUAL_ORG → 400，不写库")
    void createRejectsInvalidScopeType() {
        BizException ex = assertThrows(BizException.class,
                () -> service.create("DEPT_MANAGER", "部门经理", "DEPARTMENT"));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9001");
        assertThat(ex.getHttpStatus()).isEqualTo(400);
        verifyNoInteractions(lifecycleMapper, auditTrail);
    }

    @Test
    @DisplayName("创建：编码重复（含停用角色占用）→ 409 TS-ROLE-1002，data 带 existing_code")
    void createRejectsDuplicateCode() {
        when(lifecycleMapper.countRoleByCode(TENANT, "DEPT_MANAGER")).thenReturn(1);

        BizException ex = assertThrows(BizException.class,
                () -> service.create("DEPT_MANAGER", "部门经理", "ORG"));

        assertThat(ex.getCode()).isEqualTo("TS-ROLE-1002");
        assertThat(ex.getHttpStatus()).isEqualTo(409);
        assertThat(ex.getData())
                .isEqualTo(Map.of("conflict_field", "role_code", "existing_code", "DEPT_MANAGER"));
        verify(lifecycleMapper, never()).insertRole(any(), any(), any(), any(), any(), any(), any());
        verifyNoInteractions(auditTrail);
    }

    @Test
    @DisplayName("创建成功：is_active=true、不自动授予任何权限、写 ROLE_CREATE 审计")
    void createInsertsActiveRoleWithoutGrants() {
        when(lifecycleMapper.countRoleByCode(TENANT, "DEPT_MANAGER")).thenReturn(0);
        when(clock.now()).thenReturn(NOW);
        when(idGenerator.nextId()).thenReturn("ROLE-NEW");
        when(lifecycleMapper.insertRole("ROLE-NEW", TENANT, "DEPT_MANAGER", "部门经理",
                "ORG", ACTOR, NOW)).thenReturn(1);

        RoleLifecycleAppService.RoleCreateResult result =
                service.create("DEPT_MANAGER", " 部门经理 ", "ORG");

        assertThat(result.roleCode()).isEqualTo("DEPT_MANAGER");
        assertThat(result.roleName()).isEqualTo("部门经理");
        assertThat(result.scopeType()).isEqualTo("ORG");
        assertThat(result.isActive()).isTrue();
        assertThat(result.permissionCount()).isZero();
        verifyNoInteractions(rolePermissionRepository, roleScopePolicyRepository);
        verify(auditTrail).record(eq("ROLE_CREATE"), eq("ROLE"), eq("ROLE-NEW"),
                any(), any(), any());
    }

    @Test
    @DisplayName("复制：源角色不存在 → 404，不写库")
    void duplicateMissingSourceReturns404() {
        when(roleAdminMapper.selectRoleDetail(TENANT, "MISSING")).thenReturn(null);

        BizException ex = assertThrows(BizException.class,
                () -> service.duplicate("MISSING", "MISSING_COPY", "缺失副本"));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9005");
        assertThat(ex.getHttpStatus()).isEqualTo(404);
        verifyNoInteractions(lifecycleMapper, rolePermissionRepository, roleScopePolicyRepository,
                auditTrail);
    }

    @Test
    @DisplayName("复制：新编码同样走正则校验 → 400")
    void duplicateRejectsInvalidNewCode() {
        BizException ex = assertThrows(BizException.class,
                () -> service.duplicate("DEPT_MANAGER", "dept_manager_copy", "部门经理副本"));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9001");
        assertThat(ex.getHttpStatus()).isEqualTo(400);
        verifyNoInteractions(lifecycleMapper, auditTrail);
    }

    @Test
    @DisplayName("复制：新编码重复 → 409 TS-ROLE-1002，不写库")
    void duplicateRejectsDuplicateNewCode() {
        when(roleAdminMapper.selectRoleDetail(TENANT, "DEPT_MANAGER"))
                .thenReturn(Map.of("roleId", "ROLE-SRC", "scopeType", "ORG"));
        when(lifecycleMapper.countRoleByCode(TENANT, "DEPT_MANAGER_COPY")).thenReturn(1);

        BizException ex = assertThrows(BizException.class,
                () -> service.duplicate("DEPT_MANAGER", "DEPT_MANAGER_COPY", "部门经理副本"));

        assertThat(ex.getCode()).isEqualTo("TS-ROLE-1002");
        assertThat(ex.getHttpStatus()).isEqualTo(409);
        verify(lifecycleMapper, never()).insertRole(any(), any(), any(), any(), any(), any(), any());
        verifyNoInteractions(rolePermissionRepository, roleScopePolicyRepository, auditTrail);
    }

    @Test
    @DisplayName("复制成功：权限数与源一致（2 条热行），历史版本不参与复制")
    void duplicateCopiesOnlyCurrentPermissions() {
        stubDuplicateSource();
        // 源角色另有已闭合的历史版本，但热行查询只返回当前 2 条；这里显式只给 2 条，
        // 断言应用层"给多少热行就复制多少"，不会自行按版本链补历史。
        when(lifecycleMapper.selectCurrentPermissionIds(TENANT, "ROLE-SRC"))
                .thenReturn(List.of("PERM-1", "PERM-2"));
        when(lifecycleMapper.selectCurrentScopePolicies(TENANT, "ROLE-SRC")).thenReturn(List.of());

        RoleLifecycleAppService.RoleDuplicateResult result = service.duplicate(
                "DEPT_MANAGER", "DEPT_MANAGER_COPY", "部门经理副本");

        assertThat(result.roleCode()).isEqualTo("DEPT_MANAGER_COPY");
        assertThat(result.sourceRoleCode()).isEqualTo("DEPT_MANAGER");
        assertThat(result.permissionCount()).isEqualTo(2);
        assertThat(result.scopePolicyCount()).isZero();

        ArgumentCaptor<RolePermission> grants = ArgumentCaptor.forClass(RolePermission.class);
        verify(rolePermissionRepository, org.mockito.Mockito.times(2)).insert(grants.capture(), eq(NOW));
        assertThat(grants.getAllValues())
                .extracting(RolePermission::getRoleId)
                .containsOnly("ROLE-NEW");
        assertThat(grants.getAllValues())
                .extracting(RolePermission::getPermissionId)
                .containsExactly("PERM-1", "PERM-2");
        verify(roleAdminMapper).bumpPolicyVersion(TENANT, ACTOR, NOW);
        verify(auditTrail).record(eq("ROLE_DUPLICATE"), eq("ROLE"), eq("ROLE-NEW"),
                any(), any(), any());
    }

    @Test
    @DisplayName("复制成功：范围策略按当前热行复制，permission_id 为空（=全部权限）的语义原样保留")
    void duplicateCopiesScopePoliciesKeepingNullPermission() {
        stubDuplicateSource();
        when(lifecycleMapper.selectCurrentPermissionIds(TENANT, "ROLE-SRC")).thenReturn(List.of());
        when(lifecycleMapper.selectCurrentScopePolicies(TENANT, "ROLE-SRC")).thenReturn(List.of(
                Map.of("policyId", "POL-1", "permissionId", "PERM-1"),
                Map.of("policyId", "POL-2")));

        RoleLifecycleAppService.RoleDuplicateResult result = service.duplicate(
                "DEPT_MANAGER", "DEPT_MANAGER_COPY", "部门经理副本");

        assertThat(result.scopePolicyCount()).isEqualTo(2);
        ArgumentCaptor<RoleScopePolicy> policies = ArgumentCaptor.forClass(RoleScopePolicy.class);
        verify(roleScopePolicyRepository, org.mockito.Mockito.times(2))
                .insert(policies.capture(), eq(NOW));
        assertThat(policies.getAllValues())
                .extracting(RoleScopePolicy::getPolicyId)
                .containsExactly("POL-1", "POL-2");
        assertThat(policies.getAllValues())
                .extracting(RoleScopePolicy::getPermissionId)
                .containsExactly("PERM-1", null);
        verify(rolePermissionRepository, never()).insert(any(), any());
    }

    private void stubDuplicateSource() {
        when(roleAdminMapper.selectRoleDetail(TENANT, "DEPT_MANAGER"))
                .thenReturn(Map.of("roleId", "ROLE-SRC", "scopeType", "ORG"));
        when(lifecycleMapper.countRoleByCode(TENANT, "DEPT_MANAGER_COPY")).thenReturn(0);
        when(clock.now()).thenReturn(NOW);
        when(idGenerator.nextId())
                .thenReturn("ROLE-NEW", "REL-1", "REL-2", "RSP-1", "RSP-2");
        when(lifecycleMapper.insertRole("ROLE-NEW", TENANT, "DEPT_MANAGER_COPY", "部门经理副本",
                "ORG", ACTOR, NOW)).thenReturn(1);
    }
}
