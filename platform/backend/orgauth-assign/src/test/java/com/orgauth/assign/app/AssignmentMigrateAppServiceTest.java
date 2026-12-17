package com.orgauth.assign.app;

import com.orgauth.assign.domain.Assignment;
import com.orgauth.assign.domain.AssignmentRepository;
import com.orgauth.assign.domain.AssignmentType;
import com.orgauth.assign.infra.AssignmentMigrateMapper;
import com.orgauth.assign.infra.AssignmentMigrationMarkMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 人员迁移的幂等与补跑语义（迁移契约 §4 / SPLIT 物化设计 D3/D4）。
 *
 * <p>这三条是 SPLIT 未来生效能否重试的基础：重复调用不重复迁人、
 * 并发重试只有一个拿到标记、停机补跑按原生效日落库。</p>
 */
@ExtendWith(MockitoExtension.class)
class AssignmentMigrateAppServiceTest {

    private static final String TENANT = "T-ASSIGN-IT";
    private static final String CHANGE = "C-1";
    private static final String ASSIGNMENT = "A-1";
    private static final String FROM = "ORG-FROM";
    private static final String TO = "ORG-TO";

    @Mock
    private AssignmentRepository repository;
    @Mock
    private AssignmentMigrateMapper mapper;
    @Mock
    private AssignmentMigrationMarkMapper markMapper;
    @Mock
    private AuditTrail auditTrail;
    @Mock
    private AssignmentSnapshotPublisher snapshotPublisher;

    private AssignmentMigrateAppService service;

    @BeforeEach
    void setUp() {
        service = new AssignmentMigrateAppService(repository, mapper, markMapper, auditTrail,
                snapshotPublisher);
    }

    @Test
    @DisplayName("已有标记：直接 skipped，不再迁移")
    void alreadyMarked_isSkipped() {
        when(markMapper.exists(TENANT, CHANGE, ASSIGNMENT)).thenReturn(1);

        var result = service.migrate(command(LocalDate.now(ZoneOffset.UTC).toString(), false));

        assertThat(result.skipped()).extracting(AssignmentMigrateAppService.SkipItem::reason)
                .containsExactly("ALREADY_MIGRATED");
        assertThat(result.migrated()).isEmpty();
        verify(repository, never()).closeAndInsert(any(), any());
    }

    @Test
    @DisplayName("迁移成功后写标记；并发标记冲突不影响本条已迁移的事实")
    void markConflictAfterMigration_isTolerated() {
        when(markMapper.exists(TENANT, CHANGE, ASSIGNMENT)).thenReturn(0);
        when(repository.findCurrent(ASSIGNMENT)).thenReturn(Optional.of(assignment()));
        when(repository.closeAndInsert(any(), any())).thenAnswer(inv -> {
            Assignment saved = inv.getArgument(0);
            saved.setVersionNo(2);
            return saved;
        });
        when(repository.findVersion(ASSIGNMENT, 1)).thenReturn(Optional.of(assignment()));
        when(markMapper.tryMark(TENANT, CHANGE, ASSIGNMENT)).thenReturn(0);

        var result = service.migrate(command(LocalDate.now(ZoneOffset.UTC).toString(), false));

        assertThat(result.failed()).isEmpty();
        assertThat(result.migrated()).hasSize(1);
        verify(repository).closeAndInsert(any(), any());
        verify(snapshotPublisher).publishChanged(any(), any());
    }

    @Test
    @DisplayName("正常迁移：先 closeAndInsert、成功后补标记")
    void normalMigration_marksAfterMigrating() {
        when(markMapper.exists(TENANT, CHANGE, ASSIGNMENT)).thenReturn(0);
        when(repository.findCurrent(ASSIGNMENT)).thenReturn(Optional.of(assignment()));
        when(repository.closeAndInsert(any(), any())).thenAnswer(inv -> {
            Assignment saved = inv.getArgument(0);
            saved.setVersionNo(2);
            return saved;
        });
        when(repository.findVersion(ASSIGNMENT, 1)).thenReturn(Optional.of(assignment()));
        when(markMapper.tryMark(TENANT, CHANGE, ASSIGNMENT)).thenReturn(1);

        var result = service.migrate(command(LocalDate.now(ZoneOffset.UTC).toString(), false));

        assertThat(result.failed()).isEmpty();
        assertThat(result.migrated()).extracting(AssignmentMigrateAppService.MigrateItem::assignmentId)
                .containsExactly(ASSIGNMENT);
        InOrder order = inOrder(markMapper, repository);
        order.verify(repository).closeAndInsert(any(), any());
        order.verify(markMapper).tryMark(TENANT, CHANGE, ASSIGNMENT);
        verify(auditTrail).record(eq("ASSIGNMENT_MIGRATE"), eq("ASSIGNMENT"), eq(CHANGE),
                isNull(), isNull(), any());
    }

    @Test
    @DisplayName("补跑：默认拒绝过去日期，allowBackdated=true 才放行")
    void backdated_requiresExplicitFlag() {
        String yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1).toString();

        BizException denied = catchThrowableOfType(
                () -> service.migrate(command(yesterday, false)), BizException.class);
        assertThat(denied).isNotNull();
        assertThat(denied.getDetail()).contains("不能早于今天");

        when(markMapper.exists(TENANT, CHANGE, ASSIGNMENT)).thenReturn(0);
        when(repository.findCurrent(ASSIGNMENT)).thenReturn(Optional.of(assignment()));
        when(repository.closeAndInsert(any(), any())).thenAnswer(inv -> {
            Assignment saved = inv.getArgument(0);
            saved.setVersionNo(2);
            return saved;
        });
        when(repository.findVersion(ASSIGNMENT, 1)).thenReturn(Optional.of(assignment()));
        when(markMapper.tryMark(TENANT, CHANGE, ASSIGNMENT)).thenReturn(1);

        var result = service.migrate(command(yesterday, true));
        assertThat(result.failed()).isEmpty();
        assertThat(result.migrated()).hasSize(1);
    }

    private static AssignmentMigrateAppService.MigrateCommand command(String effectDate,
                                                                      boolean allowBackdated) {
        return new AssignmentMigrateAppService.MigrateCommand(
                TENANT, CHANGE, FROM, TO, effectDate, List.of(ASSIGNMENT), allowBackdated);
    }

    private static Assignment assignment() {
        Assignment assignment = Assignment.create(
                ASSIGNMENT, "P-1", FROM, null, "EMPLOYMENT", null,
                true, AssignmentType.PRIMARY);
        assignment.setTenantId(TENANT);
        return assignment;
    }
}
