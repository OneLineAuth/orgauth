package com.orgauth.authz.api;

import com.orgauth.authz.app.VisibleOrgsService;
import com.orgauth.common.web.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * visible-orgs 的错误码契约：缺 party_id/action 必须 400 并指名缺哪个参数，而不是 500。
 *
 * <p>用 standalone MockMvc 走真实 Controller + 共用的 GlobalExceptionHandler，
 * 这样测的是"集成方实际拿到的 HTTP 响应"，不是 handler 的单元行为。
 * Service 用手写子类替代 Mockito，避免测试受运行环境字节码增强能力影响。</p>
 */
class VisibleOrgsApiTest {

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        VisibleOrgsService service = new VisibleOrgsService(null, null, null) {
            @Override
            public Result visible(String partyId, String action, String viewCode) {
                return new Result(viewCode, List.of("OU-1"), 1, "SCOPED");
            }
        };
        mvc = MockMvcBuilders.standaloneSetup(new VisibleOrgsController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("缺 party_id → 400 TS-COM-9001，data.missing_fields=[party_id]")
    void missingPartyIdIs400() throws Exception {
        mvc.perform(get("/api/v1/visible-orgs").param("action", "org:read"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message", containsString("party_id")))
                .andExpect(jsonPath("$.data.missing_fields[0]").value("party_id"));
    }

    @Test
    @DisplayName("缺 action → 400 TS-COM-9001，data.missing_fields=[action]")
    void missingActionIs400() throws Exception {
        mvc.perform(get("/api/v1/visible-orgs").param("party_id", "P-DEMO-001"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message", containsString("action")))
                .andExpect(jsonPath("$.data.missing_fields[0]").value("action"));
    }

    @Test
    @DisplayName("参数齐全 → 200 OK（回归）")
    void validRequestStill200() throws Exception {
        mvc.perform(get("/api/v1/visible-orgs")
                        .param("party_id", "P-DEMO-001")
                        .param("action", "org:read"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"));
    }
}
