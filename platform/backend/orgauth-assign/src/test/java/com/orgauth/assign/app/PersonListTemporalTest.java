package com.orgauth.assign.app;

import com.orgauth.assign.infra.PersonMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 人员列表的时点语义（2026-11-19 虚机实测缺口）。
 *
 * <p>验收要求：as_of=2021-01-01 时 total=0；不带 as_of 的存量调用仍走原 SQL。</p>
 */
@ExtendWith(MockitoExtension.class)
class PersonListTemporalTest {

    private static final String TENANT = "T-PERSON-TEMPORAL";
    private static final Instant NOW = Instant.parse("2026-11-19T08:39:00Z");
    private static final Instant AS_OF = Instant.parse("2021-01-01T00:00:00Z");

    @Mock
    private PersonMapper mapper;
    @Mock
    private AssignmentAppService assignmentService;
    @Mock
    private IdGenerator idGenerator;
    @Mock
    private ClockProvider clock;
    @Mock
    private AuditTrail auditTrail;

    private PersonAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        service = new PersonAppService(mapper, assignmentService, idGenerator, clock, auditTrail);
        when(clock.now()).thenReturn(NOW);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("as_of=2021：走时点查询，total=0，且不碰存量 count/listPage")
    void asOfUsesTemporalQueryAndReturnsZero() {
        when(mapper.countAsOf(TENANT, "", AS_OF, null)).thenReturn(0L);

        PageResult<PersonView> page = service.page("", 1, 20, AS_OF, null);

        assertThat(page.total()).isZero();
        assertThat(page.items()).isEmpty();
        verify(mapper, never()).count(anyString(), anyString());
        verify(mapper, never()).listPage(anyString(), anyString(), anyInt(), anyLong());
        verify(mapper, never()).listPageAsOf(anyString(), anyString(), any(), any(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("as_of 命中人员时 total 是过滤后的数量，分页偏移照旧")
    void asOfTotalIsFilteredCount() {
        when(mapper.countAsOf(TENANT, "张", AS_OF, null)).thenReturn(1L);
        when(mapper.listPageAsOf(TENANT, "张", AS_OF, null, 20, 0)).thenReturn(List.of());

        PageResult<PersonView> page = service.page(" 张 ", 1, 20, AS_OF, null);

        assertThat(page.total()).isEqualTo(1);
        verify(mapper).listPageAsOf(TENANT, "张", AS_OF, null, 20, 0);
    }

    @Test
    @DisplayName("不带 as_of：完全走存量 count/listPage（兼容底线）")
    void noAsOfKeepsLegacyPath() {
        when(mapper.count(TENANT, "")).thenReturn(14L);
        when(mapper.listPage(TENANT, "", 20, 0)).thenReturn(List.of());

        PageResult<PersonView> page = service.page("", 1, 20);

        assertThat(page.total()).isEqualTo(14);
        verify(mapper, never()).countAsOf(anyString(), anyString(), any(), any());
        verify(mapper, never()).listPageAsOf(anyString(), anyString(), any(), any(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("只传 as_known_at 不传 as_of → 400 TS-COM-9002（不是静默退回当前）")
    void knownAtWithoutAsOfIs400() {
        BizException ex = assertThrows(BizException.class,
                () -> service.page("", 1, 20, null, NOW));

        assertThat(ex.getCode()).isEqualTo("TS-COM-9002");
        assertThat(ex.getHttpStatus()).isEqualTo(400);
    }
}
