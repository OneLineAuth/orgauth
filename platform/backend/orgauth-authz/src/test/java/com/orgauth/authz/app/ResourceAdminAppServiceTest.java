package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.infra.ResourceAdminMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.contract.authz.ResourceReferenceBlockData;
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
 * 资源目录在线注册的代码级测试：命名校验、重复 409、追加动作生成权限、软删阻断与成功。
 */
@ExtendWith(MockitoExtension.class)
class ResourceAdminAppServiceTest {

    private static final String TENANT = "T-RES";
    private static final String ACTOR = "P-RES";
    private static final String RESOURCE_CODE = "contract";
    private static final String RESOURCE_ID = "RT-1";
    private static final Instant NOW = Instant.parse("2026-11-12T08:00:00Z");

    @Mock
    private ResourceAdminMapper mapper;
    @Mock
    private IdGenerator idGenerator;
    @Mock
    private ClockProvider clock;
    @Mock
    private AuditTrail auditTrail;

    private ResourceAdminAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        ActorContext.set(ACTOR);
        service = new ResourceAdminAppService(mapper, idGenerator, clock, new ObjectMapper(), auditTrail);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        ActorContext.clear();
    }

    @Test
    @DisplayName("注册合法资源：动作写入 action_list，同时按动作中文名生成 resource:action 权限")
    void registerGeneratesPermissions() {
        when(mapper.countResourceByCode(TENANT, RESOURCE_CODE)).thenReturn(0);
        when(idGenerator.nextId()).thenReturn(RESOURCE_ID, "P-1", "P-2");
        when(clock.now()).thenReturn(NOW);

        ResourceAdminAppService.ResourceRegisterResult result = service.register(
                " contract ", " 合同 ", List.of(
                        new ResourceAdminAppService.ActionSpec("create", "新建"),
                        new ResourceAdminAppService.ActionSpec("read", "查询")));

        assertThat(result.resourceCode()).isEqualTo(RESOURCE_CODE);
        assertThat(result.resourceName()).isEqualTo("合同");
        assertThat(result.actions()).containsExactly("create", "read");
        assertThat(result.permissionCount()).isEqualTo(2);

        verify(mapper).insertResourceType(RESOURCE_ID, TENANT, RESOURCE_CODE, "合同",
                "[\"create\",\"read\"]", ACTOR, NOW);
        verify(mapper).insertPermission("P-1", TENANT, RESOURCE_ID, "contract:create", "新建", ACTOR, NOW);
        verify(mapper).insertPermission("P-2", TENANT, RESOURCE_ID, "contract:read", "查询", ACTOR, NOW);
        verify(auditTrail).record(eq("RESOURCE_REGISTER"), eq("RESOURCE_TYPE"), eq(RESOURCE_ID),
                any(), any(), any());
    }

    @Test
    @DisplayName("命名校验：资源编码大写/点号不合法 → 400，且不查库不写审计")
    void registerRejectsInvalidResourceCode() {
        BizException ex = assertThrows(BizException.class, () -> service.register(
                "Contract.V2", "合同", List.of(new ResourceAdminAppService.ActionSpec("read", "查询"))));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9001");
        assertThat(ex.getHttpStatus()).isEqualTo(400);
        verifyNoInteractions(mapper, auditTrail);
    }

    @Test
    @DisplayName("命名校验：动作编码含连字符不合法 → 400，且不查库")
    void registerRejectsInvalidActionCode() {
        BizException ex = assertThrows(BizException.class, () -> service.register(
                RESOURCE_CODE, "合同", List.of(new ResourceAdminAppService.ActionSpec("create-order", "新建"))));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9001");
        assertThat(ex.getHttpStatus()).isEqualTo(400);
        verifyNoInteractions(mapper, auditTrail);
    }

    @Test
    @DisplayName("资源编码重复（含已停用占用）→ 409 TS-RES-1001，不写库")
    void registerRejectsDuplicateCode() {
        when(mapper.countResourceByCode(TENANT, RESOURCE_CODE)).thenReturn(1);

        BizException ex = assertThrows(BizException.class, () -> service.register(
                RESOURCE_CODE, "合同", List.of(new ResourceAdminAppService.ActionSpec("read", "查询"))));

        assertThat(ex.getCode()).isEqualTo("TS-RES-1001");
        assertThat(ex.getHttpStatus()).isEqualTo(409);
        verify(mapper, never()).insertResourceType(any(), any(), any(), any(), any(), any(), any());
        verifyNoInteractions(auditTrail);
    }

    @Test
    @DisplayName("重复动作追加 → 409 TS-RES-1001，不覆盖动作清单")
    void appendRejectsExistingAction() {
        when(mapper.selectResourceByCode(TENANT, RESOURCE_CODE)).thenReturn(Map.of(
                "resourceTypeId", RESOURCE_ID, "isActive", true, "actionList", "[\"read\"]"));

        BizException ex = assertThrows(BizException.class, () -> service.appendActions(
                RESOURCE_CODE, List.of(new ResourceAdminAppService.ActionSpec("read", "查询"))));

        assertThat(ex.getCode()).isEqualTo("TS-RES-1001");
        verify(mapper, never()).updateActionList(any(), any(), any(), any(), any());
        verifyNoInteractions(auditTrail);
    }

    @Test
    @DisplayName("追加动作：action_list 取并集，并生成对应权限 + RESOURCE_ACTION_APPEND 审计")
    void appendGeneratesPermission() {
        when(mapper.selectResourceByCode(TENANT, RESOURCE_CODE)).thenReturn(Map.of(
                "resourceTypeId", RESOURCE_ID, "isActive", true, "actionList", "[\"read\"]"));
        when(mapper.countPermissionByCode(TENANT, "contract:create")).thenReturn(0);
        when(mapper.updateActionList(TENANT, RESOURCE_ID, "[\"read\",\"create\"]", ACTOR, NOW)).thenReturn(1);
        when(idGenerator.nextId()).thenReturn("P-3");
        when(clock.now()).thenReturn(NOW);

        ResourceAdminAppService.AppendActionsResult result = service.appendActions(
                RESOURCE_CODE, List.of(new ResourceAdminAppService.ActionSpec("create", "新建")));

        assertThat(result.appendedActions()).containsExactly("create");
        assertThat(result.actionCount()).isEqualTo(2);
        verify(mapper).insertPermission("P-3", TENANT, RESOURCE_ID, "contract:create", "新建", ACTOR, NOW);
        verify(auditTrail).record(eq("RESOURCE_ACTION_APPEND"), eq("RESOURCE_TYPE"), eq(RESOURCE_ID),
                any(), any(), any());
    }

    @Test
    @DisplayName("软删被引用：仍有生效中的 role_permission → 409 TS-RES-1002，data 带引用数，不写库")
    void disableBlockedByActiveRolePermissions() {
        when(mapper.selectResourceByCode(TENANT, RESOURCE_CODE)).thenReturn(Map.of(
                "resourceTypeId", RESOURCE_ID, "isActive", true));
        when(mapper.countActiveRolePermissions(TENANT, RESOURCE_ID)).thenReturn(3);

        BizException ex = assertThrows(BizException.class, () -> service.disable(RESOURCE_CODE));

        assertThat(ex.getCode()).isEqualTo("TS-RES-1002");
        assertThat(ex.getHttpStatus()).isEqualTo(409);
        assertThat(ex.getData()).isEqualTo(new ResourceReferenceBlockData(3));
        verify(mapper, never()).disableResource(any(), any(), any(), any());
        verifyNoInteractions(auditTrail);
    }

    @Test
    @DisplayName("软删成功：is_active 置 false 并写 RESOURCE_DISABLE 审计")
    void disableSucceedsAndWritesAudit() {
        when(mapper.selectResourceByCode(TENANT, RESOURCE_CODE)).thenReturn(Map.of(
                "resourceTypeId", RESOURCE_ID, "isActive", true));
        when(mapper.countActiveRolePermissions(TENANT, RESOURCE_ID)).thenReturn(0);
        when(mapper.disableResource(TENANT, RESOURCE_ID, ACTOR, NOW)).thenReturn(1);
        when(clock.now()).thenReturn(NOW);

        ResourceAdminAppService.ResourceDeleteResult result = service.disable(RESOURCE_CODE);

        assertThat(result.resourceCode()).isEqualTo(RESOURCE_CODE);
        assertThat(result.isActive()).isFalse();
        assertThat(result.alreadyDisabled()).isFalse();
        verify(auditTrail).record(eq("RESOURCE_DISABLE"), eq("RESOURCE_TYPE"), eq(RESOURCE_ID),
                any(), any(), any());
    }

    @Test
    @DisplayName("软删幂等：已停用资源再次删除直接成功，不再校验引用、不重复写审计")
    void disableIsIdempotentWhenAlreadyInactive() {
        when(mapper.selectResourceByCode(TENANT, RESOURCE_CODE)).thenReturn(Map.of(
                "resourceTypeId", RESOURCE_ID, "isActive", false));

        ResourceAdminAppService.ResourceDeleteResult result = service.disable(RESOURCE_CODE);

        assertThat(result.isActive()).isFalse();
        assertThat(result.alreadyDisabled()).isTrue();
        verify(mapper, never()).countActiveRolePermissions(any(), any());
        verify(mapper, never()).disableResource(any(), any(), any(), any());
        verifyNoInteractions(auditTrail);
    }

    @Test
    @DisplayName("详情：返回动作编码/名称/权限编码/启用状态，停用资源同样可查看")
    void detailReturnsActionsForDisabledResource() {
        when(mapper.selectResourceByCode(TENANT, RESOURCE_CODE)).thenReturn(Map.of(
                "resourceTypeId", RESOURCE_ID, "resourceCode", RESOURCE_CODE,
                "resourceName", "合同", "isActive", false));
        when(mapper.selectResourceActions(TENANT, RESOURCE_CODE)).thenReturn(List.of(
                Map.of("actionCode", "read", "actionName", "查看合同",
                        "permissionCode", "contract:read", "enabled", true),
                Map.of("actionCode", "delete", "actionName", "删除合同",
                        "permissionCode", "contract:delete", "enabled", false)));

        ResourceAdminAppService.ResourceDetail detail = service.detail(RESOURCE_CODE);

        assertThat(detail.resourceCode()).isEqualTo(RESOURCE_CODE);
        assertThat(detail.resourceName()).isEqualTo("合同");
        assertThat(detail.isActive()).isFalse();
        assertThat(detail.actions()).hasSize(2);
        assertThat(detail.actions().get(0).actionCode()).isEqualTo("read");
        assertThat(detail.actions().get(0).permissionCode()).isEqualTo("contract:read");
        assertThat(detail.actions().get(0).enabled()).isTrue();
        assertThat(detail.actions().get(1).enabled()).isFalse();
    }

    @Test
    @DisplayName("详情：资源不存在 → 404，不查动作")
    void detailMissingResourceReturns404() {
        when(mapper.selectResourceByCode(TENANT, "missing")).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> service.detail("missing"));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9005");
        assertThat(ex.getHttpStatus()).isEqualTo(404);
        verifyNoInteractions(auditTrail);
    }

    @Test
    @DisplayName("列表分页：page=2&size=20 时 offset=20，动作数/权限数/状态原样透出")
    void listPaginates() {
        when(mapper.countResources(TENANT)).thenReturn(1);
        when(mapper.selectResourcePage(TENANT, 20, 20)).thenReturn(List.of(Map.of(
                "resourceCode", RESOURCE_CODE, "resourceName", "合同",
                "actionCount", 4, "permissionCount", 4, "isActive", true)));

        PageResult<ResourceAdminAppService.ResourceListItem> page = service.list(2, 20);

        assertThat(page.total()).isEqualTo(1);
        assertThat(page.page()).isEqualTo(2);
        assertThat(page.size()).isEqualTo(20);
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).actionCount()).isEqualTo(4);
        assertThat(page.items().get(0).permissionCount()).isEqualTo(4);
        assertThat(page.items().get(0).isActive()).isTrue();
    }
}
