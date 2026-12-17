package com.orgauth.authz.app;

import com.orgauth.authz.infra.ExplicitDenyMapper;
import com.orgauth.authz.infra.ResourceAdminMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 显式拒绝写入校验：resource_type 必须存在且启用，否则 400；
 * 不填 resource_type（全部对象）时不得查询资源目录。
 */
@ExtendWith(MockitoExtension.class)
class ExplicitDenyServiceTest {

    private static final String TENANT = "T-DENY";
    private static final String ACTOR = "P-DENY";
    private static final String RESOURCE = "contract";

    @Mock
    private ExplicitDenyMapper mapper;
    @Mock
    private ResourceAdminMapper resourceMapper;
    @Mock
    private IdGenerator idGenerator;
    @Mock
    private AuditTrail auditTrail;

    private ExplicitDenyService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        ActorContext.set(ACTOR);
        service = new ExplicitDenyService(mapper, resourceMapper, idGenerator, auditTrail);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        ActorContext.clear();
    }

    @Test
    @DisplayName("写入：resource_type 不存在 → 400，且不落库")
    void createRejectsUnknownResourceType() {
        when(resourceMapper.selectResourceByCode(TENANT, RESOURCE)).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> service.create(
                new ExplicitDenyService.Item("P-1", "contract:delete", RESOURCE, null, "敏感", true)));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9001");
        assertThat(ex.getHttpStatus()).isEqualTo(400);
        assertThat(ex.getDetail()).contains(RESOURCE);
        verify(mapper, never()).insert(any(), any(), any(), any(), any(), any(), any(), anyBoolean(),
                any(), any());
    }

    @Test
    @DisplayName("写入：resource_type 已停用 → 400，且不落库")
    void createRejectsDisabledResourceType() {
        when(resourceMapper.selectResourceByCode(TENANT, RESOURCE)).thenReturn(Map.of(
                "resourceTypeId", "RT-1", "isActive", false));

        BizException ex = assertThrows(BizException.class, () -> service.create(
                new ExplicitDenyService.Item("P-1", "contract:delete", RESOURCE, null, "敏感", true)));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9001");
        assertThat(ex.getHttpStatus()).isEqualTo(400);
        assertThat(ex.getDetail()).contains("已停用");
        verify(mapper, never()).insert(any(), any(), any(), any(), any(), any(), any(), anyBoolean(),
                any(), any());
    }

    @Test
    @DisplayName("写入：resource_type 存在且启用 → 允许写入")
    void createAcceptsEnabledResourceType() {
        when(resourceMapper.selectResourceByCode(TENANT, RESOURCE)).thenReturn(Map.of(
                "resourceTypeId", "RT-1", "isActive", true));
        when(resourceMapper.countActionInResource(TENANT, RESOURCE, "contract:delete")).thenReturn(1);
        when(idGenerator.nextId()).thenReturn("DENY-1");
        when(mapper.find(TENANT, "DENY-1")).thenReturn(Map.of("deny_id", "DENY-1"));

        Map<String, Object> result = service.create(
                new ExplicitDenyService.Item("P-1", "contract:delete", RESOURCE, null, "敏感", true));

        assertThat(result).containsEntry("deny_id", "DENY-1");
        verify(mapper).insert(eq("DENY-1"), eq(TENANT), eq("P-1"), eq("contract:delete"),
                eq(RESOURCE), eq(null), eq("敏感"), eq(true), eq(ACTOR), any());
        verify(auditTrail).record(eq("DENY_RULE_CREATE"), eq("EXPLICIT_DENY"), eq("DENY-1"),
                any(), any(), any());
    }

    @Test
    @DisplayName("写入：不填 resource_type（全部对象）不查询资源目录")
    void createWithoutResourceTypeSkipsCatalogLookup() {
        when(idGenerator.nextId()).thenReturn("DENY-2");
        when(mapper.find(TENANT, "DENY-2")).thenReturn(Map.of("deny_id", "DENY-2"));

        service.create(new ExplicitDenyService.Item("P-1", "order:read", null, null, "敏感", true));

        verify(resourceMapper, never()).selectResourceByCode(any(), any());
        verify(mapper).insert(eq("DENY-2"), eq(TENANT), eq("P-1"), eq("order:read"),
                eq(null), eq(null), eq("敏感"), eq(true), eq(ACTOR), any());
    }

    @Test
    @DisplayName("写入：动作不属于所选资源 → 400，message 说明动作与资源，且不落库")
    void createRejectsActionFromAnotherResource() {
        when(resourceMapper.selectResourceByCode(TENANT, RESOURCE)).thenReturn(Map.of(
                "resourceTypeId", "RT-1", "isActive", true));
        when(resourceMapper.countActionInResource(TENANT, RESOURCE, "order:delete")).thenReturn(0);

        BizException ex = assertThrows(BizException.class, () -> service.create(
                new ExplicitDenyService.Item("P-1", "order:delete", RESOURCE, null, "敏感", true)));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9001");
        assertThat(ex.getHttpStatus()).isEqualTo(400);
        assertThat(ex.getDetail()).contains("动作 order:delete 不属于资源 contract");
        verify(mapper, never()).insert(any(), any(), any(), any(), any(), any(), any(), anyBoolean(),
                any(), any());
    }

    @Test
    @DisplayName("停用：软删除只置 is_active=false，保留规则行并写审计")
    void deactivateSoftDeletesRule() {
        when(mapper.deactivate(eq(TENANT), eq("DENY-9"), eq(ACTOR), any(Instant.class))).thenReturn(1);
        when(mapper.find(TENANT, "DENY-9")).thenReturn(Map.of("deny_id", "DENY-9", "is_active", false));

        Map<String, Object> result = service.deactivate("DENY-9");

        assertThat(result).containsEntry("deny_id", "DENY-9").containsEntry("is_active", false);
        verify(mapper).deactivate(eq(TENANT), eq("DENY-9"), eq(ACTOR), any(Instant.class));
        verify(mapper, never()).update(any(), any(), any(), any(), any(), any(), anyBoolean(), any(), any());
        verify(auditTrail).record(eq("DENY_RULE_DEACTIVATE"), eq("EXPLICIT_DENY"), eq("DENY-9"),
                any(), any(), any());
    }

    @Test
    @DisplayName("停用：规则不存在 → 404")
    void deactivateMissingRule() {
        when(mapper.deactivate(eq(TENANT), eq("DENY-X"), eq(ACTOR), any(Instant.class))).thenReturn(0);

        BizException ex = assertThrows(BizException.class, () -> service.deactivate("DENY-X"));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9005");
        assertThat(ex.getHttpStatus()).isEqualTo(404);
    }

    @Test
    @DisplayName("修改：动作与对象一起更新")
    void updatePersistsActionAndResource() {        String resource = "order";
        when(resourceMapper.selectResourceByCode(TENANT, resource)).thenReturn(Map.of(
                "resourceTypeId", "RT-2", "isActive", true));
        when(resourceMapper.countActionInResource(TENANT, resource, "order:delete")).thenReturn(1);
        when(mapper.update(eq(TENANT), eq("DENY-3"), eq("order:delete"), eq(resource), eq(null),
                eq("敏感"), eq(true), eq(ACTOR), any(Instant.class))).thenReturn(1);
        when(mapper.find(TENANT, "DENY-3")).thenReturn(Map.of("deny_id", "DENY-3"));

        Map<String, Object> result = service.update("DENY-3",
                new ExplicitDenyService.Item("P-1", "order:delete", resource, null, "敏感", true));

        assertThat(result).containsEntry("deny_id", "DENY-3");
        verify(mapper).update(eq(TENANT), eq("DENY-3"), eq("order:delete"), eq(resource), eq(null),
                eq("敏感"), eq(true), eq(ACTOR), any());
    }
}
