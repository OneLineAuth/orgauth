package com.orgauth.authz.api;

import com.orgauth.authz.app.OrgAssignmentAppService;
import com.orgauth.common.web.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RequestMapping;

import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code /api/v1/org-assignments} 的路径契约与参数校验。
 *
 * <p><b>为什么单独锁路径</b>：该接口曾经占用 {@code /api/v1/assignments}，与 assign 服务的写接口
 * 撞前缀，vite 代理会把 assign 的 POST/PUT 整体劫持到 authz。下面的断言把"新前缀可用、
 * 旧前缀不再由本控制器响应"钉成回归测试，避免下次改名时又悄悄回退。</p>
 *
 * <p>Service 用手写子类替代 Mockito：Mockito 在受限沙箱里需要 JVM 自附加能力，
 * API 契约测试不应依赖它（与本模块 {@code VisibleOrgsApiTest} 的做法一致）。</p>
 */
class OrgAssignmentApiTest {

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        OrgAssignmentAppService service = new OrgAssignmentAppService(null, null, null, null) {
            @Override
            public OrgAssignmentCountsView countByOrgUnits(List<String> orgUnitIds, java.time.Instant asOf) {
                return new OrgAssignmentCountsView(Map.of("OU-1", 2L));
            }

            @Override
            public OrgAssignmentsView listByOrgUnit(String orgUnitId, java.time.Instant asOf) {
                return new OrgAssignmentsView(List.of());
            }
        };
        mvc = MockMvcBuilders.standaloneSetup(new OrgAssignmentController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("计数接口：/api/v1/org-assignments/count 可用，返回 counts 映射")
    void countEndpointIsMountedUnderOrgAssignments() throws Exception {
        mvc.perform(get("/api/v1/org-assignments/count").param("org_unit_ids", "OU-1,OU-2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.counts.OU-1").value(2));
    }

    @Test
    @DisplayName("空参数 → 400 TS-COM-9001，消息指名 org_unit_ids（不是 200 空 Map）")
    void emptyOrgUnitIdsIs400() throws Exception {
        mvc.perform(get("/api/v1/org-assignments/count"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message", containsString("org_unit_ids")));
    }

    @Test
    @DisplayName("只有逗号/空白 → 400（不能把空串当成一个组织 id）")
    void blankSeparatedIdsAre400() throws Exception {
        mvc.perform(get("/api/v1/org-assignments/count").param("org_unit_ids", " , ,, "))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"));
    }

    @Test
    @DisplayName("控制器只挂在 /api/v1/org-assignments（旧 /api/v1/assignments 留给 assign 服务）")
    void controllerIsMountedOnlyUnderOrgAssignments() {
        RequestMapping mapping = OrgAssignmentController.class.getAnnotation(RequestMapping.class);
        assertNotNull(mapping, "控制器必须声明 @RequestMapping");
        assertEquals(List.of("/api/v1/org-assignments"), List.of(mapping.value()));
    }
}
