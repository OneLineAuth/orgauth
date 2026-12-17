package com.orgauth.org.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.orgauth.common.audit.AuditLogMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.common.web.GlobalExceptionHandler;
import com.orgauth.org.app.OrgViewAdminService;
import com.orgauth.org.infra.OrgViewMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 架构视图管理接口的行为测试：创建、重码 409、非法 code 400、停用有节点视图 409。
 *
 * <p>用 MockMvc + 真 app service + 手写假 mapper。不用 Mockito：本机 JVM 无法
 * self-attach（Mockito inline mock maker 需要再起进程），受限环境下会把
 * “环境装不上”伪装成“业务测试失败”——现有 controller 测试也是这个口径。</p>
 */
class OrgViewAdminServiceTest {

    private static final String TENANT = "T-DEMO";

    private FakeOrgViewMapper mapper;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mapper = new FakeOrgViewMapper();
        ClockProvider clock = ClockProvider.fixed(Instant.parse("2026-11-18T02:00:00Z"));
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        AuditTrail auditTrail = new AuditTrail(new FakeAuditLogMapper(),
                new IdGenerator(clock, 1, 1), clock, objectMapper);
        OrgViewAdminService service = new OrgViewAdminService(mapper,
                new IdGenerator(clock, 1, 1), clock, objectMapper, auditTrail);

        mvc = MockMvcBuilders.standaloneSetup(new OrgViewController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .build();

        TenantContext.set(TENANT);
        ActorContext.set("P-LIULI");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        ActorContext.clear();
    }

    @Test
    @DisplayName("新建视图 → 201，编码/名称按请求返回")
    void createView() throws Exception {
        mvc.perform(post("/api/v1/org-views")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "view_code": "PROJECT",
                                  "view_name": "项目矩阵架构",
                                  "allowed_org_natures": ["EMPLOYMENT","VIRTUAL"],
                                  "membership_carrier": "BOTH",
                                  "participates_in_legal_reporting": false,
                                  "is_active": true
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.view_code").value("PROJECT"))
                .andExpect(jsonPath("$.data.view_name").value("项目矩阵架构"))
                .andExpect(jsonPath("$.data.is_active").value(true))
                .andExpect(jsonPath("$.data.allowed_org_natures[0]").value("EMPLOYMENT"))
                .andExpect(jsonPath("$.data.membership_carrier").value("BOTH"));
    }

    @Test
    @DisplayName("编码重复 → 409 TS-ORG-1006，data 带 conflict_field")
    void duplicateCodeIs409() throws Exception {
        mapper.views.put("PROJECT", view("V-1", "PROJECT", "项目矩阵架构", true));

        mvc.perform(post("/api/v1/org-views")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"view_code":"PROJECT","view_name":"项目矩阵架构"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TS-ORG-1006"))
                .andExpect(jsonPath("$.data.conflict_field").value("view_code"))
                .andExpect(jsonPath("$.data.existing_code").value("PROJECT"));
    }

    @Test
    @DisplayName("非法编码 project（小写）→ 400，message 带当前值与期望格式")
    void invalidCodeIs400() throws Exception {
        mvc.perform(post("/api/v1/org-views")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"view_code":"project","view_name":"项目矩阵架构"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message", containsString("视图编码 view_code")))
                .andExpect(jsonPath("$.message", containsString("当前值「project」")))
                .andExpect(jsonPath("$.message", containsString("大写字母开头")))
                .andExpect(jsonPath("$.data.invalid_fields[0]").value("view_code"));
    }

    @Test
    @DisplayName("名称为空 → 400（不允许创建无显示名的视图）")
    void blankNameIs400() throws Exception {
        mvc.perform(post("/api/v1/org-views")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"view_code":"PROJECT","view_name":"  "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"));
    }

    @Test
    @DisplayName("停用仍有组织节点的视图 → 409 TS-ORG-1007，data.node_count 给出节点数")
    void disableViewWithNodesIs409() throws Exception {
        mapper.views.put("ADMIN", view("V-ADMIN", "ADMIN", "行政架构", true));
        mapper.nodeCount = 3L;

        mvc.perform(put("/api/v1/org-views/ADMIN")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"is_active": false}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TS-ORG-1007"))
                .andExpect(jsonPath("$.data.view_code").value("ADMIN"))
                .andExpect(jsonPath("$.data.node_count").value(3))
                .andExpect(jsonPath("$.message", containsString("3 个组织节点")));
    }

    @Test
    @DisplayName("停用空视图 → 200，其它字段保持不变")
    void disableEmptyView() throws Exception {
        mapper.views.put("PROJECT", view("V-P", "PROJECT", "项目矩阵架构", true));
        mapper.nodeCount = 0L;

        mvc.perform(put("/api/v1/org-views/PROJECT")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"is_active": false}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.view_code").value("PROJECT"))
                .andExpect(jsonPath("$.data.view_name").value("项目矩阵架构"))
                .andExpect(jsonPath("$.data.allowed_org_natures[1]").value("VIRTUAL"))
                .andExpect(jsonPath("$.data.is_active").value(false));
    }

    @Test
    @DisplayName("允许的组织性质不在白名单 → 400")
    void illegalNatureIs400() throws Exception {
        mvc.perform(post("/api/v1/org-views")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"view_code":"PROJECT","view_name":"项目矩阵架构",
                                 "allowed_org_natures":["CONTRACTOR"]}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message", containsString("allowed_org_natures")));
    }

    @Test
    @DisplayName("修改不存在的视图 → 404")
    void updateMissingIs404() throws Exception {
        mvc.perform(put("/api/v1/org-views/NOPE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"is_active\":false}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TS-COM-9005"));
    }

    @Test
    @DisplayName("列表 → 返回全部视图字段")
    void listViews() throws Exception {
        mapper.views.put("ADMIN", view("V-A", "ADMIN", "行政架构", true));
        mvc.perform(get("/api/v1/org-views"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].view_code").value("ADMIN"))
                .andExpect(jsonPath("$.data[0].view_name").value("行政架构"))
                .andExpect(jsonPath("$.data[0].membership_carrier").value("ASSIGNMENT"));
    }

    private static Map<String, Object> view(String id, String code, String name, boolean active) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("viewId", id);
        row.put("viewCode", code);
        row.put("viewName", name);
        row.put("isActive", active);
        row.put("allowedOrgNatures", "[\"EMPLOYMENT\",\"VIRTUAL\"]");
        row.put("membershipCarrier", "ASSIGNMENT");
        row.put("participatesInLegalReporting", false);
        return row;
    }

    /** 手写假 mapper：只实现本测试用到的行为，避免 Mockito 的进程自附加。 */
    private static final class FakeOrgViewMapper implements OrgViewMapper {
        final Map<String, Map<String, Object>> views = new LinkedHashMap<>();
        long nodeCount = 0L;

        @Override
        public List<Map<String, Object>> selectViews(String tenantId, boolean activeOnly) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> row : views.values()) {
                if (!activeOnly || Boolean.TRUE.equals(row.get("isActive"))) out.add(row);
            }
            return out;
        }

        @Override
        public Map<String, Object> selectViewByCode(String tenantId, String viewCode) {
            return views.get(viewCode);
        }

        @Override
        public int insertView(String viewId, String tenantId, String viewCode, String viewName,
                              String allowedOrgNatures, String membershipCarrier,
                              boolean participatesInLegalReporting, boolean isActive,
                              String actorId, Instant now) {
            views.put(viewCode, view(viewId, viewCode, viewName, isActive));
            return 1;
        }

        @Override
        public int updateView(String tenantId, String viewId, String viewName,
                              String allowedOrgNatures, String membershipCarrier,
                              boolean participatesInLegalReporting, boolean isActive,
                              String actorId, Instant now) {
            for (Map.Entry<String, Map<String, Object>> entry : views.entrySet()) {
                if (viewId.equals(entry.getValue().get("viewId"))) {
                    Map<String, Object> row = entry.getValue();
                    row.put("viewName", viewName);
                    row.put("isActive", isActive);
                    return 1;
                }
            }
            return 0;
        }

        @Override
        public long countCurrentNodes(String tenantId, String viewId) {
            return nodeCount;
        }
    }

    /** 审计写入失败会拖垮业务，这里只保证“写成功”。 */
    private static final class FakeAuditLogMapper implements AuditLogMapper {
        @Override
        public int insert(String logId, String tenantId, String operatorId, String actionType,
                          String entityType, String entityId, String rowDiffJson,
                          String afterSnapshotJson, Instant now) {
            return 1;
        }
    }
}
