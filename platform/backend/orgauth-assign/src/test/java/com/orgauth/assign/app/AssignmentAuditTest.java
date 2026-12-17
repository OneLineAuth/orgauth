package com.orgauth.assign.app;

import com.orgauth.assign.domain.Assignment;
import com.orgauth.assign.domain.AssignmentType;
import com.orgauth.assign.infra.AssignmentRepositoryImpl;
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
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 任职审计写入点（代码级）：CREATE / UPDATE / END。
 *
 * <p>assign 模块没有独立 IT 数据源，这里验证服务确实用正确的 action/entity 调用
 * {@link AuditTrail}；org 域另有真实写库的 AuditTrailSmokeTest。</p>
 */
@ExtendWith(MockitoExtension.class)
class AssignmentAuditTest {

    private static final String TENANT = "T-AUDIT";
    private static final String ACTOR = "P-AUDIT";
    private static final String ID = "A-1";
    private static final Instant NOW = Instant.parse("2026-11-10T08:00:00Z");

    @Mock
    private AssignmentRepositoryImpl repository;
    @Mock
    private IdGenerator idGenerator;
    @Mock
    private ClockProvider clock;
    @Mock
    private AuditTrail auditTrail;
    @Mock
    private AssignmentSnapshotPublisher snapshotPublisher;

    private AssignmentAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        ActorContext.set(ACTOR);
        service = new AssignmentAppService(repository, idGenerator, clock, auditTrail, snapshotPublisher);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        ActorContext.clear();
    }

    @Test
    @DisplayName("ASSIGNMENT_CREATE 写审计")
    void createWritesAudit() {
        when(idGenerator.nextId()).thenReturn(ID);
        when(repository.insert(any(), any())).thenAnswer(inv -> inv.getArgument(0));

        service.create("P-1", "OU-1", null, "EMPLOYMENT", null, true,
                AssignmentType.PRIMARY.name(), NOW);

        verify(auditTrail).record(eq("ASSIGNMENT_CREATE"), eq("ASSIGNMENT"), eq(ID),
                isNull(), isNull(), any());
    }

    @Test
    @DisplayName("ASSIGNMENT_UPDATE 写审计")
    void updateWritesAudit() {
        Assignment current = assignment();
        Assignment saved = assignment();
        saved.setVersionNo(2);
        when(repository.findCurrent(ID)).thenReturn(Optional.of(current));
        when(repository.closeAndInsert(any(), any())).thenReturn(saved);
        when(repository.findVersion(ID, 1)).thenReturn(Optional.of(current));

        service.update(ID, null, null, true, AssignmentType.PRIMARY.name(), NOW);

        verify(auditTrail).record(eq("ASSIGNMENT_UPDATE"), eq("ASSIGNMENT"), eq(ID),
                isNull(), isNull(), any());
    }

    @Test
    @DisplayName("ASSIGNMENT_END 写审计")
    void endWritesAudit() {
        Assignment current = assignment();
        when(repository.findCurrent(ID)).thenReturn(Optional.of(current));
        when(repository.findVersion(ID, 1)).thenReturn(Optional.of(current));
        when(clock.now()).thenReturn(NOW);
        when(repository.findAsOf(eq(ID), any(), any())).thenReturn(Optional.of(current));

        service.end(ID, NOW);

        verify(auditTrail).record(eq("ASSIGNMENT_END"), eq("ASSIGNMENT"), eq(ID),
                isNull(), isNull(), any());
    }

    private static Assignment assignment() {
        return Assignment.create(ID, "P-1", "OU-1", null, "EMPLOYMENT", null,
                true, AssignmentType.PRIMARY);
    }
}
