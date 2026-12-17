package com.orgauth.org.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.contract.org.CreateOrgUnitRequest;
import com.orgauth.org.domain.OrgHierarchy;
import com.orgauth.org.domain.OrgUnit;
import com.orgauth.org.domain.OrgUnitRepository;
import com.orgauth.org.domain.event.DomainEventPublisher;
import com.orgauth.org.infra.OrgHierarchyRepositoryImpl;
import com.orgauth.org.infra.OrgIsolationHint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 新建部门必须"建了就能在视图树里看到"：org_unit 与 org_hierarchy 同事务写入。
 *
 * <p>2026-11-19 虚机实测：只插 org_unit、不插 org_hierarchy 时，部门创建返回成功，
 * 但 org_hierarchy 挂载行数为 0，任何视图都查不到它。本测试锁死三件事：
 * 视图必须存在（否则 400 且不落库）、根部门 path=depth=1、指定上级时 path/depth 继承父行。</p>
 */
@ExtendWith(MockitoExtension.class)
class OrgUnitCreateHierarchyTest {

    private static final String VIEW_ID = "V-VIRTUAL-DEMO";
    private static final String NEW_ID = "U-NEW-1";
    private static final String HIERARCHY_ID = "H-NEW-1";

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
    private OrgHierarchyRepositoryImpl hierarchyRepository;
    @Mock
    private OrgHierarchySnapshotPublisher hierarchySnapshotPublisher;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ClockProvider clock = ClockProvider.fixed(Instant.parse("2026-11-19T08:00:00Z"));

    private OrgUnitAppService service;

    @BeforeEach
    void setUp() {
        service = new OrgUnitAppService(repository, eventPublisher, idGenerator, clock,
                objectMapper, auditTrail, isolationHint, hierarchyRepository,
                hierarchySnapshotPublisher);
        lenient().when(idGenerator.nextId()).thenReturn(NEW_ID, HIERARCHY_ID);
        lenient().when(repository.insert(any(OrgUnit.class), any(Instant.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
    }

    @Test
    @DisplayName("根部门：同事务写入 org_hierarchy，path=自己、depth=1")
    void createRoot_attachesToViewRoot() {
        when(hierarchyRepository.findViewIdByCode("VIRTUAL")).thenReturn(VIEW_ID);

        service.create(request(null));

        ArgumentCaptor<OrgHierarchy> captor = ArgumentCaptor.forClass(OrgHierarchy.class);
        verify(hierarchyRepository).insert(captor.capture(), eq(Instant.parse("2026-11-19T00:00:00Z")));
        OrgHierarchy relation = captor.getValue();
        assertThat(relation.getViewId()).isEqualTo(VIEW_ID);
        assertThat(relation.getParentId()).isNull();
        assertThat(relation.getChildId()).isEqualTo(NEW_ID);
        assertThat(relation.getPath()).isEqualTo(NEW_ID);
        assertThat(relation.getDepth()).isEqualTo(1);
        verify(hierarchySnapshotPublisher).publishCreated(relation);
    }

    @Test
    @DisplayName("指定上级：path=父.path.自己、depth=父.depth+1")
    void createWithParent_inheritsPathAndDepth() {
        when(hierarchyRepository.findViewIdByCode("ADMIN")).thenReturn("V-ADMIN-DEMO");
        OrgHierarchy parent = OrgHierarchy.create("H-PARENT", "V-ADMIN-DEMO", null,
                "U-PARENT", "U-PARENT", 1);
        when(hierarchyRepository.findCurrentByChild("V-ADMIN-DEMO", "U-PARENT")).thenReturn(parent);

        service.create(request("U-PARENT", "ADMIN"));

        ArgumentCaptor<OrgHierarchy> captor = ArgumentCaptor.forClass(OrgHierarchy.class);
        verify(hierarchyRepository).insert(captor.capture(), any(Instant.class));
        assertThat(captor.getValue().getPath()).isEqualTo("U-PARENT." + NEW_ID);
        assertThat(captor.getValue().getDepth()).isEqualTo(2);
    }

    @Test
    @DisplayName("视图不存在：400 明确提示，且 org_unit 不落库（不会出现半成品）")
    void createWithMissingView_is400AndWritesNothing() {
        when(hierarchyRepository.findViewIdByCode("NOPE")).thenReturn(null);

        BizException ex = catchThrowableOfType(
                () -> service.create(request(null, "NOPE")), BizException.class);

        assertThat(ex).isNotNull();
        assertThat(ex.getDetail()).contains("组织视图不存在或已停用");
        verify(repository, never()).insert(any(OrgUnit.class), any(Instant.class));
        verify(hierarchyRepository, never()).insert(any(OrgHierarchy.class), any(Instant.class));
    }

    @Test
    @DisplayName("上级不在该视图：400，不写 org_unit，也不写层级")
    void createWithUnknownParent_is400AndWritesNothing() {
        when(hierarchyRepository.findViewIdByCode("ADMIN")).thenReturn("V-ADMIN-DEMO");
        when(hierarchyRepository.findCurrentByChild("V-ADMIN-DEMO", "U-MISSING")).thenReturn(null);

        BizException ex = catchThrowableOfType(
                () -> service.create(request("U-MISSING", "ADMIN")), BizException.class);

        assertThat(ex).isNotNull();
        assertThat(ex.getDetail()).contains("上级部门在该视图下不存在");
        verify(repository, never()).insert(any(OrgUnit.class), any(Instant.class));
    }

    private static CreateOrgUnitRequest request(String parentId) {
        return request(parentId, "VIRTUAL");
    }

    private static CreateOrgUnitRequest request(String parentId, String viewCode) {
        return new CreateOrgUnitRequest(
                "DEPT-NEW-1",
                "项目烟测部门",
                "VIRTUAL",
                parentId,
                viewCode,
                null,
                LocalDate.parse("2026-11-19"),
                Map.of());
    }
}
