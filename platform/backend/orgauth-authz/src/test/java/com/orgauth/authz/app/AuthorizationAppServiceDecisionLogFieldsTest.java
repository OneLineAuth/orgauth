package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.AssignmentSnapshotRow;
import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.authz.infra.AuthzSessionMapper;
import com.orgauth.authz.infra.ExplicitDenyMapper;
import com.orgauth.authz.infra.IsolationMapper;
import com.orgauth.authz.infra.ResourceOwnershipMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.id.IdGenerator;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * V22 应用侧：一次判定必须把 5 个新列落库，且写的是<b>填充后的实际值</b>。
 *
 * <p>这里断言到 {@code logMapper.insert(...)} 的实参层，而不是只看响应：
 * 少写一列不会让任何接口报错，只会在北极星里静默少一个维度。</p>
 */
@ExtendWith(MockitoExtension.class)
class AuthorizationAppServiceDecisionLogFieldsTest {

    private static final String TENANT = "T-LOG";
    private static final String PARTY = "P-LOG";
    private static final String ACTION = "order:read";
    private static final String LOG_ID = "LOG-1";
    private static final Instant NOW = Instant.parse("2026-11-12T03:00:00Z");
    private static final Instant AS_OF = Instant.parse("2026-10-01T00:00:00Z");

    @Mock
    private AuthzQueryMapper mapper;
    @Mock
    private ClockProvider clock;
    @Mock
    private AuthzDecisionLogMapper logMapper;
    @Mock
    private IdGenerator idGenerator;
    @Mock
    private ResourceOwnershipMapper ownershipMapper;
    @Mock
    private ExplicitDenyMapper explicitDenyMapper;
    @Mock
    private AuthzSessionMapper sessionMapper;
    @Mock
    private IsolationMapper isolationMapper;
    @Mock
    private AuditTrail auditTrail;

    private AuthorizationAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        when(clock.now()).thenReturn(NOW);
        when(idGenerator.nextId()).thenReturn(LOG_ID);
        org.mockito.Mockito.lenient()
                .when(sessionMapper.selectValidAssignments(anyString(), anyString(), any(), any()))
                .thenReturn(java.util.List.of(assignment()));
        IsolationTestSupport.stubSameUnit(isolationMapper, "IU-1");
        service = AuthorizationAppServiceTestFactory.create(mapper, clock,
                new ObjectMapper().registerModule(new JavaTimeModule()),
                logMapper, idGenerator, ownershipMapper, explicitDenyMapper,
                new SessionResolutionService(sessionMapper), isolationMapper, auditTrail,
                org.mockito.Mockito.mock(com.orgauth.authz.infra.CollectionMapper.class));
    }

    private static AssignmentSnapshotRow assignment() {
        AssignmentSnapshotRow row = new AssignmentSnapshotRow();
        row.setAssignmentId("ASG-LOG");
        row.setPartyId(PARTY);
        row.setOrgUnitId("ORG-1");
        row.setVersionNo(1);
        return row;
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        CallerContext.clear();
    }

    @Test
    @DisplayName("TEMPORAL：client/decision_path/action 落库，as_known_at 缺省填 now 而非 NULL")
    void writesFiveColumnsWithFilledTemporalAxes() {
        CallerContext.set("crm-prod");
        when(mapper.selectPolicyVersion(TENANT)).thenReturn(7);
        when(explicitDenyMapper.match(TENANT, PARTY, ACTION, "order", "ORG-1"))
                .thenReturn("该人员已被禁止读取订单");

        service.check(request(AS_OF, null));

        verify(logMapper).insert(
                eq(LOG_ID), eq(TENANT), eq(PARTY), anyString(), eq("DENY"),
                anyInt(), eq(7L), nullable(String.class), eq(PARTY), eq(NOW),
                eq("crm-prod"), eq("TEMPORAL"), eq(AS_OF), eq(NOW), eq(ACTION),
                eq("IU-1"), eq("IU-1"), nullable(String.class),
                nullable(String.class), nullable(Integer.class), nullable(Integer.class),
                nullable(String.class), nullable(String.class), nullable(String.class),
                // Agent 与委托 / V38：agent_id / on_behalf_of / delegation_id（普通请求为 null）
                nullable(String.class), nullable(String.class), nullable(String.class),
                    nullable(String.class));
    }

    @Test
    @DisplayName("FAST 且取不到调用方：client_id 写 NULL，两轴都填 now，path=FAST")
    void writesNullClientWhenCallerUnknown() {
        when(mapper.selectPolicyVersion(TENANT)).thenReturn(2);
        when(explicitDenyMapper.match(TENANT, PARTY, ACTION, "order", "ORG-1"))
                .thenReturn("deny");

        service.check(request(null, null));

        verify(logMapper).insert(
                eq(LOG_ID), eq(TENANT), eq(PARTY), anyString(), eq("DENY"),
                anyInt(), eq(2L), nullable(String.class), eq(PARTY), eq(NOW),
                nullable(String.class), eq("FAST"), eq(NOW), eq(NOW), eq(ACTION),
                eq("IU-1"), eq("IU-1"), nullable(String.class),
                nullable(String.class), nullable(Integer.class), nullable(Integer.class),
                nullable(String.class), nullable(String.class), nullable(String.class),
                // Agent 与委托 / V38：agent_id / on_behalf_of / delegation_id（普通请求为 null）
                nullable(String.class), nullable(String.class), nullable(String.class),
                    nullable(String.class));
    }

    @Test
    @DisplayName("日志写失败不影响判定结果（既有行为保持）")
    void logFailureDoesNotAffectDecision() {
        when(mapper.selectPolicyVersion(TENANT)).thenReturn(1);
        when(explicitDenyMapper.match(TENANT, PARTY, ACTION, "order", "ORG-1"))
                .thenReturn("deny");
        doThrow(new RuntimeException("db down")).when(logMapper).insert(
                anyString(), anyString(), nullable(String.class), anyString(), anyString(),
                anyInt(), eq(1L), nullable(String.class), anyString(), eq(NOW),
                nullable(String.class), anyString(), eq(NOW), eq(NOW), anyString(),
                nullable(String.class), nullable(String.class), nullable(String.class),
                nullable(String.class), nullable(Integer.class), nullable(Integer.class),
                nullable(String.class), nullable(String.class), nullable(String.class),
                // Agent 与委托 / V38：agent_id / on_behalf_of / delegation_id（普通请求为 null）
                nullable(String.class), nullable(String.class), nullable(String.class),
                    nullable(String.class));

        CheckDtos.Response response = service.check(request(null, null));

        assertEquals("DENY", response.decision(), "审计写失败绝不能把 DENY 变成异常或 ALLOW");
    }

    private static CheckDtos.Request request(Instant asOf, Instant asKnownAt) {
        return new CheckDtos.Request(
                TENANT,
                new CheckDtos.Principal(PARTY),
                ACTION,
                new CheckDtos.Resource("order", "O-1", Map.of("org_id", "ORG-1")),
                new CheckDtos.Context(asOf, asKnownAt));
    }
}
