package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.infra.PositionLookupMapper;
import com.orgauth.authz.infra.PositionRefLookupRow;
import com.orgauth.authz.infra.RoleAdminMapper;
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
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 岗位分配的二次确认闸门（验收 #17，服务端）。
 *
 * <p>证明：在岗人数达到阈值时，未确认 → 409 且不写库；确认后 → 正常落库；
 * 阈值以下 → 行为与存量一致（不需要确认）；ASSIGNMENT 载体永不读该计数。</p>
 */
@ExtendWith(MockitoExtension.class)
class RoleAdminPositionConfirmTest {

    private static final String TENANT = "T-CONFIRM";
    private static final String ACTOR = "P-ADMIN";
    private static final String ROLE_ID = "ROLE-1";
    private static final String POSITION = "190000000000000001";
    private static final Instant NOW = Instant.parse("2026-11-19T08:00:00Z");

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
        PositionRefLookupRow position = new PositionRefLookupRow();
        position.setPositionId(POSITION);
        position.setActive(true);
        org.mockito.Mockito.lenient()
                .when(positionLookup.selectCurrentById(TENANT, POSITION)).thenReturn(position);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        ActorContext.clear();
    }

    @Test
    @DisplayName("300 人在岗 + 未确认 → 409 TS-ROLE-1003，data 带人数，不写库")
    void largeInPostWithoutConfirmRejected() {
        when(mapper.selectRoleIdByCode(TENANT, "PLANT_MANAGER")).thenReturn(ROLE_ID);
        when(mapper.countCurrentAssignmentsByPosition(TENANT, POSITION)).thenReturn(300L);

        assertThatThrownBy(() -> service.assignRole("PLANT_MANAGER", "POSITION", POSITION, null))
                .isInstanceOfSatisfying(BizException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo("TS-ROLE-1003");
                    assertThat((java.util.Map<String, Object>) ex.getData())
                            .containsEntry("in_post_count", 300L);
                });

        verify(mapper, never()).insertRoleAssignment(any(), any(), any(), any(), any(),
                any(), any(), any());
    }

    @Test
    @DisplayName("300 人在岗 + 已确认 → 正常落库")
    void largeInPostWithConfirmPersists() {
        when(mapper.selectRoleIdByCode(TENANT, "PLANT_MANAGER")).thenReturn(ROLE_ID);
        when(mapper.countCurrentAssignmentsByPosition(TENANT, POSITION)).thenReturn(300L);
        when(mapper.countCurrentRoleAssignment(TENANT, ROLE_ID, "POSITION", POSITION)).thenReturn(0);
        when(clock.now()).thenReturn(NOW);
        when(idGenerator.nextId()).thenReturn("NEW-RA");
        when(mapper.insertRoleAssignment(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);

        String id = service.assignRole("PLANT_MANAGER", "POSITION", POSITION, null, true);

        assertThat(id).isEqualTo("NEW-RA");
        verify(mapper).insertRoleAssignment(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("阈值以下（如 0/1 人）不需要确认，行为与存量一致")
    void belowThresholdNeedsNoConfirm() {
        when(mapper.selectRoleIdByCode(TENANT, "PLANT_MANAGER")).thenReturn(ROLE_ID);
        when(mapper.countCurrentAssignmentsByPosition(TENANT, POSITION)).thenReturn(1L);
        when(mapper.countCurrentRoleAssignment(TENANT, ROLE_ID, "POSITION", POSITION)).thenReturn(0);
        when(clock.now()).thenReturn(NOW);
        when(idGenerator.nextId()).thenReturn("NEW-RA");

        String id = service.assignRole("PLANT_MANAGER", "POSITION", POSITION, null);

        assertThat(id).isEqualTo("NEW-RA");
        verify(mapper).insertRoleAssignment(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("ASSIGNMENT 载体不读岗位在岗计数（存量行为不变）")
    void assignmentCarrierNeverChecksPosition() {
        when(mapper.selectRoleIdByCode(TENANT, "DEPT_MANAGER")).thenReturn(ROLE_ID);
        when(mapper.countCurrentRoleAssignment(TENANT, ROLE_ID, "ASSIGNMENT", "A-1")).thenReturn(0);
        when(clock.now()).thenReturn(NOW);
        when(idGenerator.nextId()).thenReturn("NEW-RA");

        service.assignRole("DEPT_MANAGER", "ASSIGNMENT", "A-1", null);

        verify(mapper, never()).countCurrentAssignmentsByPosition(any(), any());
    }
}
