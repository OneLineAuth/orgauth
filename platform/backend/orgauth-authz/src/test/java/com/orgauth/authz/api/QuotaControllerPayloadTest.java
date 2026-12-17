package com.orgauth.authz.api;

import com.orgauth.authz.app.QuotaConsumeService;
import com.orgauth.authz.app.QuotaWindow;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 配额回包字段（契约 §5.4.6）——**断言打在 JSON 上，不打在中层对象上**。
 *
 * <p><b>为什么必须测回包</b>：`window_kind` / `window_end` 是在 Controller 的 {@code payload()}
 * 里拼出来的。服务层 {@code Result} 带对了窗口，回包仍然可能是"本次请求算出来的窗口"——
 * 真库复验就抓到过这一条（服务层绿、回包错）。契约说的是 JSON 字段，断言就必须落在 JSON 上。</p>
 *
 * <p>两条用例把契约的两种分支都钉住：</p>
 * <ol>
 *   <li>重放：Result 带首次流水的窗口（上月 1 日）→ 回包 {@code window_end} 必须是**上月**窗口终点；</li>
 *   <li>正常扣减：Result 的窗口为 null 也不能崩，回退到本次请求窗口。</li>
 * </ol>
 */
class QuotaControllerPayloadTest {

    private static final String TENANT = "T-ASOF-DEMO";
    private static final Instant NOW = Instant.parse("2026-12-08T10:00:00Z");
    private static final String BODY = """
            {"request_id":"req-B","subject":{"party_id":"P-ASOF2"},
             "action_code":"tool:call","tool_name":"mail.send",
             "window_kind":"DAY","amount":1}
            """;

    private QuotaConsumeService consumeService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        consumeService = mock(QuotaConsumeService.class);
        ClockProvider clock = mock(ClockProvider.class);
        when(clock.now()).thenReturn(NOW);
        // 与生产一致：注册 JavaTimeModule，Instant 序列化成 ISO 字符串（否则默认是 epoch 秒）
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper()
                .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mvc = MockMvcBuilders.standaloneSetup(new QuotaController(consumeService, clock))
                .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(om))
                .build();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("#18 重放：回包 window_end 取**首次流水**的窗口（上月），不是本次")
    void replayReturnsFlowWindowInJson() throws Exception {
        // 首次流水属于上月 1 日
        when(consumeService.consume(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyLong()))
                .thenReturn(new QuotaConsumeService.Result(
                        QuotaConsumeService.Outcome.CONSUMED, 1, 4, null,
                        QuotaWindow.DAY, Instant.parse("2026-11-01T00:00:00Z")));

        mvc.perform(post("/api/v1/quotas/consume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Tenant-Id", TENANT)
                        .content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.window_kind").value("DAY"))
                // 上月窗口终点：11-01 00:00Z + 1 天 = 11-02 00:00Z（不是 12-09）
                .andExpect(jsonPath("$.data.window_end").value("2026-11-02T00:00:00Z"))
                .andExpect(jsonPath("$.data.used_after").value(1))
                .andExpect(jsonPath("$.data.remaining_after").value(4));
    }

    @Test
    @DisplayName("#19 正常扣减：Result 无窗口时回退到本次请求窗口（回退分支可辨）")
    void freshConsumeFallsBackToCurrentWindowInJson() throws Exception {
        when(consumeService.consume(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyLong()))
                .thenReturn(new QuotaConsumeService.Result(
                        QuotaConsumeService.Outcome.CONSUMED, 1, 4, null));

        mvc.perform(post("/api/v1/quotas/consume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Tenant-Id", TENANT)
                        .content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.window_kind").value("DAY"))
                .andExpect(jsonPath("$.data.window_end").value("2026-12-09T00:00:00Z"));
    }
}
