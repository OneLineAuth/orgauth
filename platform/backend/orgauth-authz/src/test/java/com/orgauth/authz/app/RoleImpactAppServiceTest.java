package com.orgauth.authz.app;

import com.orgauth.authz.infra.RoleAdminMapper;
import com.orgauth.authz.infra.RoleImpactMapper;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 角色影响预览的代码级测试：四个指标各走各的取数方法，快照缺数据时降级为 null + limitations。
 *
 * <p>SQL 的热行条件、租户条件、自有快照与孤儿判断由 {@code RoleImpactMapperXmlTest} 在 XML 层
 * 断言；这里验证服务层没有把指标串位、没有漏调某个计数，也没有在缺数据时硬凑数字。</p>
 */
@ExtendWith(MockitoExtension.class)
class RoleImpactAppServiceTest {

    private static final String TENANT = "T-IMPACT";
    private static final String ROLE_CODE = "DEPT_MANAGER";
    private static final String ROLE_ID = "R-IMPACT";

    @Mock
    private RoleAdminMapper roleAdminMapper;
    @Mock
    private RoleImpactMapper impactMapper;

    private RoleImpactAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        service = new RoleImpactAppService(roleAdminMapper, impactMapper);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("四个指标各取各的计数，不回串：人数/节点数/权限数/孤儿策略数")
    void returnsAllFourMetrics() {
        when(roleAdminMapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);
        when(impactMapper.countAssignedPersons(TENANT, ROLE_ID)).thenReturn(7L);
        when(impactMapper.countScopeOrgNodes(TENANT, ROLE_ID)).thenReturn(12L);
        when(impactMapper.countEffectivePermissions(TENANT, ROLE_ID)).thenReturn(3L);
        when(impactMapper.countOrphanedScopePolicies(TENANT, ROLE_ID)).thenReturn(2L);

        RoleImpactAppService.RoleImpactView view = service.impact(ROLE_CODE);

        assertThat(view.roleCode()).isEqualTo(ROLE_CODE);
        assertThat(view.assignedPersonCount()).isEqualTo(7L);
        assertThat(view.scopeOrgNodeCount()).isEqualTo(12L);
        assertThat(view.permissionCount()).isEqualTo(3L);
        assertThat(view.scopeOrphanedCount()).isEqualTo(2L);
        assertThat(view.limitations()).isEmpty();
    }

    @Test
    @DisplayName("孤儿策略计数单独验证：没有孤儿时为 0，不会把总策略数混进来")
    void orphanedPolicyCountIsIndependent() {
        when(roleAdminMapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);
        when(impactMapper.countScopeOrgNodes(TENANT, ROLE_ID)).thenReturn(9L);
        when(impactMapper.countOrphanedScopePolicies(TENANT, ROLE_ID)).thenReturn(0L);

        RoleImpactAppService.RoleImpactView view = service.impact(ROLE_CODE);

        assertThat(view.scopeOrgNodeCount()).isEqualTo(9L);
        assertThat(view.scopeOrphanedCount()).isZero();
        verify(impactMapper).countOrphanedScopePolicies(TENANT, ROLE_ID);
    }

    @Test
    @DisplayName("存在 ORG_MEMBERSHIP 载体：人数置 null，limitations 说明缺成员快照")
    void membershipCarrierMakesAssignedCountNull() {
        when(roleAdminMapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);
        when(impactMapper.countAssignedPersons(TENANT, ROLE_ID)).thenReturn(7L);
        when(impactMapper.countHotMembershipCarriers(TENANT, ROLE_ID)).thenReturn(2L);

        RoleImpactAppService.RoleImpactView view = service.impact(ROLE_CODE);

        assertThat(view.assignedPersonCount()).isNull();
        assertThat(view.limitations()).hasSize(1);
        assertThat(view.limitations().get(0)).contains("ORG_MEMBERSHIP").contains("party_id");
        assertThat(view.scopeOrgNodeCount()).isNotNull();
        assertThat(view.permissionCount()).isNotNull();
        assertThat(view.scopeOrphanedCount()).isNotNull();
    }

    @Test
    @DisplayName("ASSIGNMENT 载体不在快照中：人数置 null，limitations 说明快照缺口")
    void unresolvedAssignmentMakesAssignedCountNull() {
        when(roleAdminMapper.selectRoleIdByCode(TENANT, ROLE_CODE)).thenReturn(ROLE_ID);
        when(impactMapper.countAssignedPersons(TENANT, ROLE_ID)).thenReturn(7L);
        when(impactMapper.countUnresolvedAssignedCarriers(TENANT, ROLE_ID)).thenReturn(1L);

        RoleImpactAppService.RoleImpactView view = service.impact(ROLE_CODE);

        assertThat(view.assignedPersonCount()).isNull();
        assertThat(view.limitations()).hasSize(1);
        assertThat(view.limitations().get(0)).contains("ASSIGNMENT").contains("快照");
    }

    @Test
    @DisplayName("角色不存在或已停用：404，且不执行任何计数查询")
    void rejectsUnknownOrInactiveRole() {
        when(roleAdminMapper.selectRoleIdByCode(TENANT, "GONE")).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> service.impact("GONE"));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9005");
        assertThat(ex.getHttpStatus()).isEqualTo(404);
        verifyNoInteractions(impactMapper);
    }
}
