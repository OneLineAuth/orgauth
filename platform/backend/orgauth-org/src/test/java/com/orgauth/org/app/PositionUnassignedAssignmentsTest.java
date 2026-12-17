package com.orgauth.org.app;

import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * 「无岗位在岗任职」清单（验收 #14，只读）。
 *
 * <p>证明计数与行映射来自当前在岗口径，并且名称缺失时保留 null（不伪造）。</p>
 */
@ExtendWith(MockitoExtension.class)
class PositionUnassignedAssignmentsTest {

    private static final String TENANT = "T-DEMO";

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
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("返回 total + 清单；姓名/组织名缺失时为 null，不伪造")
    void listsUnassignedAssignments() {
        when(mapper.countUnassignedCurrentAssignments(TENANT)).thenReturn(2L);
        when(mapper.selectUnassignedCurrentAssignments(TENANT)).thenReturn(List.of(
                Map.of("assignmentId", "ASG-1", "partyId", "P-1", "partyName", "张三",
                        "orgUnitId", "OU-A", "orgUnitName", "合同部",
                        "validFrom", Instant.parse("2024-01-01T00:00:00Z")),
                Map.of("assignmentId", "ASG-2", "partyId", "P-2",
                        "orgUnitId", "OU-B")));

        PositionUnassignedAssignmentsView view = service.unassignedAssignments();

        assertThat(view.total()).isEqualTo(2L);
        assertThat(view.items()).hasSize(2);
        assertThat(view.items().get(0).partyName()).isEqualTo("张三");
        assertThat(view.items().get(0).orgUnitName()).isEqualTo("合同部");
        assertThat(view.items().get(1).partyName()).isNull();
        assertThat(view.items().get(1).orgUnitName()).isNull();
        assertThat(view.items().get(1).validFrom()).isNull();
    }
}
