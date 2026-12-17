package com.orgauth.authz.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.orgauth.authz.app.CollectionAppService;
import com.orgauth.authz.app.CollectionMaterializationService;
import com.orgauth.authz.app.CollectionMemberNameService;
import com.orgauth.authz.app.InternalSnapshotClient;
import com.orgauth.authz.app.SessionResolutionService;
import com.orgauth.authz.infra.CollectionMapper;
import com.orgauth.authz.infra.CollectionRow;
import com.orgauth.authz.infra.IsolationMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.outbox.OutboxEventWriter;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.common.web.GlobalExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 成员变更接口的 HTTP 契约：错误结构 / 空变更必须 400，正常结构仍 200。
 *
 * <p>用 standalone MockMvc 走真实的 CollectionController + CollectionAppService + Jackson，
 * 确保 {@code @JsonAnySetter} 捕获未知字段这条路径在 HTTP 层真的生效，而不是只测 service。</p>
 */
@ExtendWith(MockitoExtension.class)
class CollectionMembersApiTest {

    private static final String TENANT = "T-API";
    private static final String COLLECTION = "COL-API";
    private static final Instant NOW = Instant.parse("2026-11-16T05:00:00Z");

    @Mock
    private CollectionMapper mapper;
    @Mock
    private CollectionMaterializationService materialization;
    @Mock
    private SessionResolutionService sessionResolution;
    @Mock
    private IsolationMapper isolationMapper;
    @Mock
    private OutboxEventWriter outboxWriter;
    @Mock
    private AuditTrail auditTrail;
    @Mock
    private IdGenerator idGenerator;
    @Mock
    private ClockProvider clock;
    /** 展开接口的名称补齐依赖内部 org 接口；本测试只打成员变更，不触发它。 */
    @Mock
    private InternalSnapshotClient internalSnapshotClient;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        lenient().when(clock.now()).thenReturn(NOW);
        lenient().when(idGenerator.nextId()).thenReturn("ID-1");
        CollectionAppService service = new CollectionAppService(mapper, materialization,
                sessionResolution, isolationMapper, outboxWriter, auditTrail, idGenerator, clock,
                new ObjectMapper());
        ObjectMapper json = new ObjectMapper()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mvc = MockMvcBuilders.standaloneSetup(new CollectionController(service,
                        new CollectionMemberNameService(internalSnapshotClient)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
                .build();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("错误结构 action/org_unit_id → 400 TS-COM-9001，message 说清期望结构")
    void wrongShapePayloadIsRejected() throws Exception {
        stubActiveCollection();

        mvc.perform(post("/api/v1/collections/{id}/members", COLLECTION)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"add\",\"org_unit_id\":\"OU-1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("\"add\"")))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("action")));
    }

    @Test
    @DisplayName("空请求 {} → 400 TS-COM-9001，不返回假成功")
    void emptyPayloadIsRejected() throws Exception {
        stubActiveCollection();

        mvc.perform(post("/api/v1/collections/{id}/members", COLLECTION)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("期望结构")));
    }

    @Test
    @DisplayName("正常 add 结构 → 200 OK，added=1")
    void validPayloadStillWorks() throws Exception {
        stubActiveCollection();
        when(materialization.materialize(TENANT, COLLECTION))
                .thenReturn(new CollectionMaterializationService.Result(
                        COLLECTION, 1, 1, "OK", List.of()));

        mvc.perform(post("/api/v1/collections/{id}/members", COLLECTION)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"add\":[\"OU-1\"],\"remove\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.added").value(1));
    }

    private void stubActiveCollection() {
        CollectionRow row = new CollectionRow();
        row.setCollectionId(COLLECTION);
        row.setCollectionCode("COL_API");
        row.setCollectionName("接口测试");
        row.setCurrentVersion(0);
        row.setMemberCount(0);
        row.setActive(true);
        when(mapper.selectCollection(TENANT, COLLECTION)).thenReturn(row);
        lenient().when(mapper.closeCurrentExplicitMember(any(), any(), any(), any(), any())).thenReturn(0);
        lenient().when(mapper.insertExplicitMember(any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyInt(), any(), any())).thenReturn(1);
    }
}
