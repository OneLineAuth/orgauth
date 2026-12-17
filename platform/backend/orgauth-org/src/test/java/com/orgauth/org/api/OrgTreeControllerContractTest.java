package com.orgauth.org.api;

import com.orgauth.common.web.GlobalExceptionHandler;
import com.orgauth.org.app.OrgHierarchyAppService;
import com.orgauth.org.app.OrgTreeNodeView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * org-tree 的错误码契约：缺 view_code 必须 400 并指名 view_code；时间参数格式错误也必须 400。
 *
 * <p>不用 Mockito：这里只需要一个空树，手写子类即可，避免测试依赖字节码增强
 * （某些受限运行环境装不上 mock maker，会把"环境问题"伪装成"业务测试失败"）。</p>
 */
class OrgTreeControllerContractTest {

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        OrgHierarchyAppService appService = new OrgHierarchyAppService(null, null, null, null, null) {
            @Override
            public List<OrgTreeNodeView> listTree(String viewCode, String parentId,
                                                  Instant asOf, Instant asKnownAt) {
                return List.of();
            }
        };
        mvc = MockMvcBuilders.standaloneSetup(new OrgTreeController(appService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("缺 view_code → 400 TS-COM-9001，data.missing_fields=[view_code]")
    void missingViewCodeIs400() throws Exception {
        mvc.perform(get("/api/v1/org-tree"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message", containsString("view_code")))
                .andExpect(jsonPath("$.data.missing_fields[0]").value("view_code"));
    }

    @Test
    @DisplayName("as_of=abc 格式错误 → 400（不是 500），message 说清期望格式")
    void malformedAsOfIs400() throws Exception {
        mvc.perform(get("/api/v1/org-tree")
                        .param("view_code", "ADMIN")
                        .param("as_of", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message", containsString("时间参数")));
    }

    @Test
    @DisplayName("合法请求 → 200 OK（回归）")
    void validRequestStill200() throws Exception {
        mvc.perform(get("/api/v1/org-tree").param("view_code", "ADMIN"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.view_code").value("ADMIN"));
    }
}
