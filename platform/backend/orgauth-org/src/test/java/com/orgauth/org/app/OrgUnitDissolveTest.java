package com.orgauth.org.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.contract.org.OrgActiveAssignmentData;
import com.orgauth.contract.org.OrgChildrenData;
import com.orgauth.org.domain.OrgUnit;
import com.orgauth.org.domain.OrgUnitNature;
import com.orgauth.org.domain.OrgUnitRepository;
import com.orgauth.org.domain.event.DomainEventPublisher;
import com.orgauth.org.infra.OrgIsolationHint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 撤销拦截（契约 §0.3 的 TS-ORG-1002 / TS-ORG-1003）。
 *
 * <p>为什么用 Mockito 单测而不是打库：这两条规则只关心"计数 &gt; 0 时抛什么码、带什么 data"，
 * 计数 SQL 已经由 {@code ChangePreviewMapper} 的 R03/R04 路径覆盖。
 * 真正容易做错的是"有没有拦、data 字段名对不对"，那正好是单测能精确断言的部分。</p>
 *
 * <p>更重要的是断言 {@code closeAndInsert} <b>从未被调用</b>——
 * 只断言"抛了异常"不够：如果先写库再抛，事务回滚失效时异常照样抛得出来。</p>
 */
@ExtendWith(MockitoExtension.class)
class OrgUnitDissolveTest {

    private static final String ORG_ID = "OU-DISSOLVE-1";

    @Mock
    private OrgUnitRepository repository;
    @Mock
    private DomainEventPublisher eventPublisher;
    @Mock
    private IdGenerator idGenerator;
    @Mock
    private AuditTrail auditTrail;
    @Mock
    private OrgIsolationHint isolationHint;
    @Mock
    private com.orgauth.org.infra.OrgHierarchyRepositoryImpl hierarchyRepository;
    @Mock
    private OrgHierarchySnapshotPublisher hierarchySnapshotPublisher;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ClockProvider clock = ClockProvider.fixed(Instant.parse("2026-11-06T08:00:00Z"));

    private OrgUnitAppService service;

    @BeforeEach
    void setUp() {
        service = new OrgUnitAppService(repository, eventPublisher, idGenerator, clock,
                objectMapper, auditTrail, isolationHint, hierarchyRepository,
                hierarchySnapshotPublisher);
    }

    @Test
    @DisplayName("TS-ORG-1002：有在职人员时返回 422 + active_count，且不写库")
    void dissolve_withActiveAssignments_isBlocked() {
        OrgUnit current = orgUnit();
        when(repository.findCurrent(ORG_ID)).thenReturn(Optional.of(current));
        when(repository.countActiveAssignments(ORG_ID)).thenReturn(2);

        BizException ex = catchThrowableOfType(
                () -> service.dissolve(ORG_ID, null), BizException.class);

        assertThat(ex).as("有在职人员时必须抛业务异常").isNotNull();
        assertThat(ex.getCode()).isEqualTo("TS-ORG-1002");
        assertThat(ex.getHttpStatus()).isEqualTo(422);
        assertThat(ex.getData()).isEqualTo(new OrgActiveAssignmentData(2));
        verify(repository, never()).closeAndInsert(any(), any());
    }

    @Test
    @DisplayName("TS-ORG-1003：仍有下级时返回 422 + child_count，且不写库")
    void dissolve_withChildren_isBlocked() {
        OrgUnit current = orgUnit();
        when(repository.findCurrent(ORG_ID)).thenReturn(Optional.of(current));
        when(repository.countActiveAssignments(ORG_ID)).thenReturn(0);
        when(repository.findChildren(ORG_ID)).thenReturn(List.of(orgUnit(), orgUnit()));

        BizException ex = catchThrowableOfType(
                () -> service.dissolve(ORG_ID, null), BizException.class);

        assertThat(ex).as("有下级时必须抛业务异常").isNotNull();
        assertThat(ex.getCode()).isEqualTo("TS-ORG-1003");
        assertThat(ex.getHttpStatus()).isEqualTo(422);
        assertThat(ex.getData()).isEqualTo(new OrgChildrenData(2));
        verify(repository, never()).closeAndInsert(any(), any());
    }

    @Test
    @DisplayName("无人无下级：正常走 closeAndInsert（驳回不是无条件拒绝）")
    void dissolve_whenEmpty_proceeds() {
        OrgUnit current = orgUnit();
        when(repository.findCurrent(ORG_ID)).thenReturn(Optional.of(current));
        when(repository.countActiveAssignments(ORG_ID)).thenReturn(0);
        when(repository.findChildren(ORG_ID)).thenReturn(List.of());
        when(idGenerator.nextId()).thenReturn("EVENT-1");

        service.dissolve(ORG_ID, null);

        verify(repository).closeAndInsert(any(), any());
    }

    private static OrgUnit orgUnit() {
        return OrgUnit.create("OU-CHILD", "C-CHILD", "子部门",
                OrgUnitNature.EMPLOYMENT, null, null, "{}");
    }
}
