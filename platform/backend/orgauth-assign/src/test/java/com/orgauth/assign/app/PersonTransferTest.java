package com.orgauth.assign.app;

import com.orgauth.assign.domain.AssignmentType;
import com.orgauth.assign.infra.PersonMapper;
import com.orgauth.assign.infra.PersonRow;
import com.orgauth.common.audit.AuditTrail;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 调岗编排的代码级门禁：旧主职必须被结束、新任职必须被创建、两条记录都要留。
 *
 * <p>assign 模块没有独立 IT 数据源（见 AssignmentAuditTest 的说明），
 * 这里用 Mockito 锁住"调岗不是 UPDATE、而是 end + create"的行为，避免以后
 * 有人为了省事改成原地改 org_unit_id 而把历史抹掉。</p>
 */
@ExtendWith(MockitoExtension.class)
class PersonTransferTest {

    private static final String TENANT = "T-TRANSFER";
    private static final String PARTY = "P-1";
    private static final String OLD_ASG = "ASG-OLD";
    private static final String NEW_ASG = "ASG-NEW";
    private static final Instant NOW = Instant.parse("2026-11-18T06:00:00Z");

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
        ActorContext.set(PARTY);
        service = new PersonAppService(mapper, assignmentService, idGenerator, clock, auditTrail);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        ActorContext.clear();
    }

    @Test
    @DisplayName("调岗：结束旧主职 + 新建主职，审计 PERSON_TRANSFER，两条记录都保留")
    void transferEndsOldAndCreatesNew() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.find(TENANT, PARTY)).thenReturn(person());
        when(mapper.findActivePrimaryAssignmentId(TENANT, PARTY, NOW)).thenReturn(OLD_ASG);
        when(assignmentService.get(OLD_ASG)).thenReturn(view(OLD_ASG, "OU-OLD", true));
        when(assignmentService.create(eq(PARTY), eq("OU-NEW"), eq("战略分析师"), eq("EMPLOYMENT"),
                isNull(), eq(true), eq(AssignmentType.PRIMARY), eq(NOW)))
                .thenReturn(view(NEW_ASG, "OU-NEW", true));

        PersonTransferView result = service.transfer(
                PARTY, "OU-NEW", "战略分析师", NOW, false);

        verify(assignmentService).end(OLD_ASG, NOW);
        verify(assignmentService).create(PARTY, "OU-NEW", "战略分析师", "EMPLOYMENT",
                null, true, AssignmentType.PRIMARY, NOW);
        verify(auditTrail).record(eq("PERSON_TRANSFER"), eq("PARTY"), eq(PARTY),
                any(), any(), any());
        assertEquals(OLD_ASG, result.fromAssignmentId());
        assertEquals(NEW_ASG, result.toAssignmentId());
        assertEquals("OU-OLD", result.fromOrgUnitId());
        assertEquals("OU-NEW", result.toOrgUnitId());
        assertFalse(result.keepOldAssignment());
        assertFalse(result.authzSnapshotSynced());
    }

    @Test
    @DisplayName("兼职：不结束旧主职，新任职为 CONCURRENT（非主职）")
    void keepOldAssignmentCreatesConcurrent() {
        when(clock.now()).thenReturn(NOW);
        when(mapper.find(TENANT, PARTY)).thenReturn(person());
        when(mapper.findActivePrimaryAssignmentId(TENANT, PARTY, NOW)).thenReturn(OLD_ASG);
        when(assignmentService.get(OLD_ASG)).thenReturn(view(OLD_ASG, "OU-OLD", true));
        when(assignmentService.create(eq(PARTY), eq("OU-NEW"), isNull(), anyString(),
                isNull(), eq(false), eq(AssignmentType.CONCURRENT), eq(NOW)))
                .thenReturn(view(NEW_ASG, "OU-NEW", false));

        PersonTransferView result = service.transfer(PARTY, "OU-NEW", null, NOW, true);

        verify(assignmentService, never()).end(anyString(), any());
        verify(assignmentService).create(PARTY, "OU-NEW", null, "EMPLOYMENT",
                null, false, AssignmentType.CONCURRENT, NOW);
        assertTrue(result.keepOldAssignment());
        assertNull(result.fromAssignmentId());
    }

    private static PersonRow person() {
        PersonRow row = new PersonRow();
        row.setPartyId(PARTY);
        row.setPartyCode("PC-1");
        row.setName("张三");
        row.setActive(true);
        row.setPrimaryOrgUnitId("OU-OLD");
        row.setPrimaryAssignmentId(OLD_ASG);
        row.setPrimaryOrgUnitName("旧部门");
        row.setActiveAssignmentCount(1);
        row.setAssignmentHistoryCount(1);
        return row;
    }

    private static AssignmentView view(String id, String org, boolean primary) {
        return new AssignmentView(id, TENANT, 1, PARTY, org, null, "EMPLOYMENT", null,
                primary,
                primary ? AssignmentType.PRIMARY : AssignmentType.CONCURRENT,
                "ACTIVE", NOW.minusSeconds(3600), null, NOW, true);
    }
}
