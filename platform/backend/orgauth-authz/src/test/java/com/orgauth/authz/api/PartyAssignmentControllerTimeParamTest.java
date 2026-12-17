package com.orgauth.authz.api;

import com.orgauth.authz.app.PartyAssignmentAppService;
import com.orgauth.common.web.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /parties/{id}/assignments?asOf=} 的时点参数契约（2026-11-19 修复回归）。
 *
 * <p><b>缺陷背景</b>：控制器早期直接把 {@code asOf} 声明成 {@code Instant}，
 * 而前端时间轴只传纯日期 {@code 2024-06-01}。Spring 的 Instant 转换只认带时区的
 * ISO-8601，于是"选了历史时点"会得到 400 {@code TS-COM-9001}；
 * 前端把它显示成"网络异常"，用户完全看不出是格式问题。
 * 现在统一走 {@code TimeParams}（与 org-tree / org-assignments 同一口径）。</p>
 *
 * <p>不用 Mockito：手写子类捕获入参即可，避免受限环境装不上 mock maker。</p>
 */
class PartyAssignmentControllerTimeParamTest {

    private final AtomicReference<Instant> capturedAsOf = new AtomicReference<>();
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        PartyAssignmentAppService appService = new PartyAssignmentAppService(null, null, null) {
            @Override
            public PartyAssignmentsView listAssignments(String partyId, Instant asOf) {
                capturedAsOf.set(asOf);
                return new PartyAssignmentsView(List.of());
            }
        };
        mvc = MockMvcBuilders.standaloneSetup(new PartyAssignmentController(appService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("asOf=2024-06-01（纯日期）→ 按 UTC 当日零点解析，不再是 400")
    void dateOnlyAsOfIsAccepted() throws Exception {
        mvc.perform(get("/api/v1/parties/P-1/assignments").param("asOf", "2024-06-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"));

        assertThat(capturedAsOf.get()).isEqualTo(Instant.parse("2024-06-01T00:00:00Z"));
    }

    @Test
    @DisplayName("asOf 带时区 ISO-8601 → 原样透传")
    void fullIsoAsOfIsPassedThrough() throws Exception {
        mvc.perform(get("/api/v1/parties/P-1/assignments").param("asOf", "2024-06-01T08:00:00+08:00"))
                .andExpect(status().isOk());

        assertThat(capturedAsOf.get()).isEqualTo(Instant.parse("2024-06-01T00:00:00Z"));
    }

    @Test
    @DisplayName("不传 asOf → null（由服务层按 now 处理，不是 400）")
    void missingAsOfIsNull() throws Exception {
        mvc.perform(get("/api/v1/parties/P-1/assignments"))
                .andExpect(status().isOk());

        assertThat(capturedAsOf.get()).isNull();
    }

    @Test
    @DisplayName("asOf=abc → 400 TS-COM-9001，message 说清期望格式（不是 500）")
    void malformedAsOfIs400() throws Exception {
        mvc.perform(get("/api/v1/parties/P-1/assignments").param("asOf", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message", containsString("时间参数")));
    }
}
