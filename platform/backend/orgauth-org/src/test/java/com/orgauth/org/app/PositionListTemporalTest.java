package com.orgauth.org.app;

import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.contract.common.PageResult;
import com.orgauth.org.infra.PositionAdminMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 岗位列表的时点语义：as_of=2021 应为 0 个，不带 as_of 行为不变。
 */
@ExtendWith(MockitoExtension.class)
class PositionListTemporalTest {

    private static final String TENANT = "T-POSITION-TEMPORAL";
    private static final Instant NOW = Instant.parse("2026-11-19T08:39:00Z");
    private static final Instant AS_OF = Instant.parse("2021-01-01T00:00:00Z");

    @Mock
    private PositionAdminMapper mapper;
    @Mock
    private IdGenerator idGenerator;
    @Mock
    private ClockProvider clock;
    @Mock
    private AuditTrail auditTrail;

    private PositionAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        service = new PositionAppService(mapper, idGenerator, clock, auditTrail);
        when(clock.now()).thenReturn(NOW);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("as_of=2021：走时点查询，total=0")
    void asOfReturnsZero() {
        when(mapper.countPageAsOf(TENANT, "", "", false, AS_OF, null)).thenReturn(0L);
        when(mapper.selectPageAsOf(TENANT, "", "", false, AS_OF, null, 0, 20)).thenReturn(List.of());

        PageResult<PositionView> page = service.page("", "", false, 1, 20, AS_OF, null);

        assertThat(page.total()).isZero();
        assertThat(page.items()).isEmpty();
        verify(mapper, never()).countPage(anyString(), anyString(), anyString(), anyBoolean());
    }

    @Test
    @DisplayName("不带 as_of：走存量 countPage/selectPage（兼容底线）")
    void noAsOfKeepsLegacyPath() {
        when(mapper.countPage(TENANT, "", "", false)).thenReturn(8L);
        when(mapper.selectPage(TENANT, "", "", false, 0, 20)).thenReturn(List.of());

        PageResult<PositionView> page = service.page("", "", false, 1, 20);

        assertThat(page.total()).isEqualTo(8);
        verify(mapper, never()).countPageAsOf(anyString(), anyString(), anyString(), anyBoolean(),
                any(), any());
        verify(mapper, never()).selectPageAsOf(anyString(), anyString(), anyString(), anyBoolean(),
                any(), any(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("只传 as_known_at → 400 TS-COM-9002")
    void knownAtWithoutAsOfIs400() {
        BizException ex = assertThrows(BizException.class,
                () -> service.page("", "", false, 1, 20, null, NOW));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9002");
    }
}
