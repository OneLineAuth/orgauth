package com.orgauth.authz.app;

import com.orgauth.authz.infra.RoleAdminMapper;
import com.orgauth.authz.infra.ScopeDimensionAdminMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.contract.common.PageResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * T1 维度注册最小闭环的代码级测试。
 *
 * <p>覆盖五条硬要求：编码正则 400、重码 409、view_code 不存在/停用 400、
 * 停用唯一启用维度 409、停用非唯一维度成功（写库 + 审计）。</p>
 *
 * <p>测试夹具只用中性编码（{@code DIM_ALPHA} / {@code DIM_BETA}），不含任何客户专有名词，
 * 也不写入口径示例数据——这是 I2 不变式在测试里的延伸。</p>
 */
@ExtendWith(MockitoExtension.class)
class ScopeDimensionAppServiceTest {

    private static final String TENANT = "T-DIM";
    private static final String ACTOR = "P-DIM";
    private static final String CODE = "DIM_ALPHA";
    private static final String VIEW_CODE = "VIEW_ALPHA";
    private static final String VIEW_ID = "V-ALPHA";
    private static final String DIM_ID = "SD-1";
    private static final Instant NOW = Instant.parse("2026-11-13T08:00:00Z");

    @Mock
    private ScopeDimensionAdminMapper mapper;
    @Mock
    private RoleAdminMapper roleAdminMapper;
    @Mock
    private IdGenerator idGenerator;
    @Mock
    private ClockProvider clock;
    @Mock
    private AuditTrail auditTrail;

    private ScopeDimensionAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        ActorContext.set(ACTOR);
        service = new ScopeDimensionAppService(mapper, roleAdminMapper, idGenerator, clock, auditTrail);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        ActorContext.clear();
    }

    // ------------------------------------------------------------------
    // 创建
    // ------------------------------------------------------------------

    @ParameterizedTest(name = "非法维度编码 {0} → 400")
    @ValueSource(strings = {"dim_alpha", "1DIM", "DIM-ALPHA", "DIM ALPHA", "_DIM", "dimAlpha"})
    @DisplayName("创建：dimension_code 不匹配 ^[A-Z][A-Z0-9_]*$ → 400 TS-COM-9001，不写库")
    void createRejectsInvalidDimensionCode(String invalidCode) {
        BizException ex = assertThrows(BizException.class,
                () -> service.create(invalidCode, "维度甲", null));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9001");
        assertThat(ex.getHttpStatus()).isEqualTo(400);
        verifyNoInteractions(mapper, auditTrail);
    }

    @ParameterizedTest(name = "保留字 {0} → 400")
    @ValueSource(strings = {"default", "DEFAULT", "Default"})
    @DisplayName("创建：dimension_code 为保留字 default（大小写均拒）→ 400 TS-COM-9001，data 标明保留字")
    void createRejectsReservedDefaultWord(String reserved) {
        BizException ex = assertThrows(BizException.class,
                () -> service.create(reserved, "维度甲", VIEW_CODE));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9001");
        assertThat(ex.getHttpStatus()).isEqualTo(400);
        assertThat(ex.getData())
                .isEqualTo(Map.of("field", "dimension_code", "reserved_word", "default"));
        verifyNoInteractions(mapper, auditTrail);
    }

    @Test
    @DisplayName("创建：编码重复（含已停用行占用）→ 409 TS-DIM-1001，data 带 existing_code")
    void createRejectsDuplicateCode() {
        when(mapper.countByCode(TENANT, CODE)).thenReturn(1);

        BizException ex = assertThrows(BizException.class,
                () -> service.create(CODE, "维度甲", VIEW_CODE));

        assertThat(ex.getCode()).isEqualTo("TS-DIM-1001");
        assertThat(ex.getHttpStatus()).isEqualTo(409);
        assertThat(ex.getData())
                .isEqualTo(Map.of("conflict_field", "dimension_code", "existing_code", CODE));
        verify(mapper, never()).insertDimension(any(), any(), any(), any(), any(), any(), any());
        verifyNoInteractions(auditTrail);
    }

    @Test
    @DisplayName("创建：view_code 不存在或已停用 → 400 TS-COM-9001，不写库")
    void createRejectsUnknownOrInactiveView() {
        when(mapper.countByCode(TENANT, CODE)).thenReturn(0);
        when(mapper.selectActiveViewId(TENANT, VIEW_CODE)).thenReturn(null);

        BizException ex = assertThrows(BizException.class,
                () -> service.create(CODE, "维度甲", VIEW_CODE));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9001");
        assertThat(ex.getHttpStatus()).isEqualTo(400);
        verify(mapper, never()).insertDimension(any(), any(), any(), any(), any(), any(), any());
        verifyNoInteractions(auditTrail);
    }

    @Test
    @DisplayName("创建：view_code 缺失/空白 → 400 TS-COM-9001（missing_fields=[view_code]），不写库")
    void createRejectsMissingViewCode() {
        // 评审 v1.1 #1 / T1 收敛：维度必须绑定组织视图，否则判定侧无可见集合可算（只能 DENY）。
        // 表结构不动（V23 view_id 仍可 NULL），约束只在 API 层。
        for (String missing : new String[]{null, "   "}) {
            BizException ex = assertThrows(BizException.class,
                    () -> service.create(CODE, "维度甲", missing));

            assertThat(ex.getCode()).isEqualTo("TS-COM-9001");
            assertThat(ex.getHttpStatus()).isEqualTo(400);
            assertThat(ex.getData()).isEqualTo(Map.of("missing_fields", List.of("view_code")));
        }
        verifyNoInteractions(mapper, auditTrail);
    }

    @Test
    @DisplayName("创建成功（绑定视图）：view_code 解析为 view_id 落库、递增 policy_version、写 DIMENSION_CREATE 审计")
    void createWithViewResolvesViewIdAndWritesAudit() {
        when(mapper.countByCode(TENANT, CODE)).thenReturn(0);
        when(mapper.selectActiveViewId(TENANT, VIEW_CODE)).thenReturn(VIEW_ID);
        when(clock.now()).thenReturn(NOW);
        when(idGenerator.nextId()).thenReturn(DIM_ID);

        ScopeDimensionAppService.DimensionCreateResult result =
                service.create(CODE, "维度甲", VIEW_CODE);

        assertThat(result.dimensionCode()).isEqualTo(CODE);
        assertThat(result.dimensionName()).isEqualTo("维度甲");
        assertThat(result.viewCode()).isEqualTo(VIEW_CODE);
        assertThat(result.isActive()).isTrue();

        verify(mapper).insertDimension(DIM_ID, TENANT, CODE, "维度甲", VIEW_ID, ACTOR, NOW);
        verify(roleAdminMapper).bumpPolicyVersion(TENANT, ACTOR, NOW);
        verify(auditTrail).record(eq("DIMENSION_CREATE"), eq("SCOPE_DIMENSION"),
                eq(DIM_ID), isNull(), any(), any());
    }

    // ------------------------------------------------------------------
    // 停用
    // ------------------------------------------------------------------

    @Test
    @DisplayName("停用唯一启用维度 → 409 TS-DIM-1002，data 带 active_dimension_count，不改库不写审计")
    void disableRejectsLastActiveDimension() {
        when(mapper.selectByCode(TENANT, CODE))
                .thenReturn(Map.of("dimensionId", DIM_ID, "dimensionCode", CODE, "isActive", true));
        when(mapper.selectActiveForUpdate(TENANT))
                .thenReturn(List.of(Map.of("dimensionId", DIM_ID, "dimensionCode", CODE)));

        BizException ex = assertThrows(BizException.class, () -> service.disable(CODE));

        assertThat(ex.getCode()).isEqualTo("TS-DIM-1002");
        assertThat(ex.getHttpStatus()).isEqualTo(409);
        assertThat(ex.getData())
                .isEqualTo(Map.of("dimension_code", CODE, "active_dimension_count", 1));
        verify(mapper, never()).disableDimension(any(), any(), any(), any());
        verifyNoInteractions(auditTrail);
        verify(roleAdminMapper, never()).bumpPolicyVersion(any(), any(), any());
    }

    @Test
    @DisplayName("停用非唯一启用维度成功：is_active=false、递增 policy_version、写 DIMENSION_DISABLE 审计")
    void disableSucceedsWhenOtherActiveDimensionExists() {
        when(mapper.selectByCode(TENANT, CODE))
                .thenReturn(Map.of("dimensionId", DIM_ID, "dimensionCode", CODE, "isActive", true));
        when(mapper.selectActiveForUpdate(TENANT)).thenReturn(List.of(
                Map.of("dimensionId", DIM_ID, "dimensionCode", CODE),
                Map.of("dimensionId", "SD-2", "dimensionCode", "DIM_BETA")));
        when(clock.now()).thenReturn(NOW);
        when(mapper.disableDimension(TENANT, DIM_ID, ACTOR, NOW)).thenReturn(1);

        ScopeDimensionAppService.DimensionDisableResult result = service.disable(CODE);

        assertThat(result.dimensionCode()).isEqualTo(CODE);
        assertThat(result.isActive()).isFalse();
        assertThat(result.alreadyDisabled()).isFalse();
        verify(mapper).disableDimension(TENANT, DIM_ID, ACTOR, NOW);
        verify(roleAdminMapper).bumpPolicyVersion(TENANT, ACTOR, NOW);
        verify(auditTrail).record(eq("DIMENSION_DISABLE"), eq("SCOPE_DIMENSION"),
                eq(DIM_ID), any(), any(), any());
    }

    @Test
    @DisplayName("停用不存在维度 → 404 TS-COM-9005，不写库不写审计")
    void disableUnknownDimensionReturns404() {
        when(mapper.selectByCode(TENANT, CODE)).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> service.disable(CODE));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9005");
        assertThat(ex.getHttpStatus()).isEqualTo(404);
        verifyNoInteractions(auditTrail);
    }

    @Test
    @DisplayName("停用幂等：已停用维度再次停用直接成功，不查启用集合、不重复写审计")
    void disableIsIdempotentWhenAlreadyInactive() {
        when(mapper.selectByCode(TENANT, CODE))
                .thenReturn(Map.of("dimensionId", DIM_ID, "dimensionCode", CODE, "isActive", false));

        ScopeDimensionAppService.DimensionDisableResult result = service.disable(CODE);

        assertThat(result.isActive()).isFalse();
        assertThat(result.alreadyDisabled()).isTrue();
        verify(mapper, never()).selectActiveForUpdate(any());
        verify(mapper, never()).disableDimension(any(), any(), any(), any());
        verifyNoInteractions(auditTrail);
    }

    @Test
    @DisplayName("并发已被他人停用：加锁集合中已无该维度 → 幂等成功，不重复写审计")
    void disableIsIdempotentWhenRowDisappearedAfterLock() {
        when(mapper.selectByCode(TENANT, CODE))
                .thenReturn(Map.of("dimensionId", DIM_ID, "dimensionCode", CODE, "isActive", true));
        when(mapper.selectActiveForUpdate(TENANT))
                .thenReturn(List.of(Map.of("dimensionId", "SD-2", "dimensionCode", "DIM_BETA")));

        ScopeDimensionAppService.DimensionDisableResult result = service.disable(CODE);

        assertThat(result.alreadyDisabled()).isTrue();
        verify(mapper, never()).disableDimension(any(), any(), any(), any());
        verifyNoInteractions(auditTrail);
    }

    // ------------------------------------------------------------------
    // 列表
    // ------------------------------------------------------------------

    @Test
    @DisplayName("列表：page=2&size=20 → offset=20，映射四列并回带 view_code 与 is_active")
    void listMapsPageFields() {
        when(mapper.countDimensions(TENANT)).thenReturn(2);
        when(mapper.selectDimensionPage(TENANT, 20, 20)).thenReturn(List.of(
                Map.of("dimensionCode", CODE, "dimensionName", "维度甲",
                        "viewCode", VIEW_CODE, "isActive", true),
                Map.of("dimensionCode", "DIM_BETA", "dimensionName", "维度乙",
                        "viewCode", "VIEW_BETA", "isActive", false)));

        PageResult<ScopeDimensionAppService.DimensionListItem> page = service.list(2, 20);

        assertThat(page.total()).isEqualTo(2);
        assertThat(page.page()).isEqualTo(2);
        assertThat(page.size()).isEqualTo(20);
        assertThat(page.items()).hasSize(2);
        assertThat(page.items().get(0).dimensionCode()).isEqualTo(CODE);
        assertThat(page.items().get(0).viewCode()).isEqualTo(VIEW_CODE);
        assertThat(page.items().get(0).isActive()).isTrue();
        assertThat(page.items().get(1).isActive()).isFalse();
        verify(mapper).selectDimensionPage(TENANT, 20, 20);
    }

    @Test
    @DisplayName("列表：page=0&size=500 被收口为 page=1、size=100")
    void listCapsPageAndSize() {
        when(mapper.countDimensions(TENANT)).thenReturn(0);
        when(mapper.selectDimensionPage(TENANT, 0, 100)).thenReturn(List.of());

        PageResult<ScopeDimensionAppService.DimensionListItem> page = service.list(0, 500);

        assertThat(page.page()).isEqualTo(1);
        assertThat(page.size()).isEqualTo(100);
        assertThat(page.items()).isEmpty();
    }
}
