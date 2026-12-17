package com.orgauth.authz.api;

import com.orgauth.authz.app.AuthorizationAppService;
import com.orgauth.authz.app.CheckDtos;
import com.orgauth.authz.app.DecisionLogWriter;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.web.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code /check} 的未知字段拒绝（安全边界，2026-11-19 缺陷回归）。
 *
 * <p>背景：调用方把 {@code context.as_of} 写成 {@code context.asOf} 时，旧行为静默忽略，
 * 时点落到 now，<b>授权结论被悄悄改变</b>。这里锁死三件事：
 * ① 拼错 → 400，message 给出未知字段路径 + 该层可用字段；
 * ② 正确 snake_case 仍按请求时点绑定；
 * ③ batch 同样拒绝，且路径带 {@code requests[i]}；其它接口的宽松反序列化不受影响。</p>
 */
class CheckRequestStrictnessTest {

    private MockMvc mvc;
    private final AtomicReference<CheckDtos.Request> captured = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        // 手写子类而不是 Mockito：本机受限环境无法 self-attach ByteBuddy（不改变生产代码）。
        // 第 5 个实参显式转成 DecisionLogWriter：参数约束能力 之后存在两个 14 参构造器
        // （writer 版 / 能力版），全 null 调用会"引用不明确"。
        AuthorizationAppService appService = new AuthorizationAppService(
                null, null, null, null, (DecisionLogWriter) null, null, null,
                null, null, null, null, null, null, null, null, null, null, null) {
            @Override
            public CheckDtos.Response check(CheckDtos.Request request) {
                captured.set(request);
                return new CheckDtos.Response(
                        "ALLOW", List.of(), "Role:R", "7", true, "7", "TEMPORAL");
            }

            @Override
            public CheckDtos.BatchResponse batchCheck(CheckDtos.BatchRequest batch) {
                return new CheckDtos.BatchResponse(List.of());
            }
        };

        mvc = MockMvcBuilders.standaloneSetup(new CheckController(appService), new LenientOtherController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("正确写法 context.as_of → 200，且按请求里的历史时点绑定（不是 now）")
    void acceptsSnakeCaseAndBindsAsOf() throws Exception {
        String body = """
                {"subject":{"party_id":"P-1"},
                 "action":"order:read",
                 "resource":{"type":"order","id":"O-1","context_attributes":{"org_id":"OU-A"}},
                 "context":{"as_of":"2024-06-01T00:00:00Z"}}
                """;

        mvc.perform(post("/api/v1/check").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.decision").value("ALLOW"));

        assertEquals(Instant.parse("2024-06-01T00:00:00Z"),
                captured.get().context().asOf(),
                "as_of 必须来自请求；落到 now 就说明拼写错误又被静默吞掉了");
    }

    @Test
    @DisplayName("拼错 context.asOf → 400，message 指名 context.asOf 并列出可用字段")
    void rejectsCamelCaseContextField() throws Exception {
        String body = """
                {"subject":{"party_id":"P-1"},
                 "action":"order:read",
                 "resource":{"type":"order","id":"O-1","context_attributes":{"org_id":"OU-A"}},
                 "context":{"asOf":"2024-06-01T00:00:00Z"}}
                """;

        mvc.perform(post("/api/v1/check").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message").value(
                        "请求体包含未知字段：context.asOf。可用字段：as_of、as_known_at、dimension"))
                .andExpect(jsonPath("$.data.unknown_fields[0]").value("context.asOf"));
    }

    @Test
    @DisplayName("根层未知字段 → 400，并列出根层可用字段")
    void rejectsUnknownRootFieldWithAvailableFields() throws Exception {
        String body = """
                {"subject":{"party_id":"P-1"},"action":"order:read",
                 "resource":{"type":"order","id":"O-1","context_attributes":{"org_id":"OU-A"}},
                 "as_of":"2024-06-01T00:00:00Z"}
                """;

        mvc.perform(post("/api/v1/check").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message", containsString("as_of")))
                .andExpect(jsonPath("$.message", containsString("tenant_id、subject、principal、action、resource、context")))
                .andExpect(jsonPath("$.data.unknown_fields[0]").value("as_of"));
    }

    @Test
    @DisplayName("subject 内拼错 partyId → 400，可用字段限定在该层级")
    void rejectsUnknownNestedSubjectField() throws Exception {
        String body = """
                {"subject":{"partyId":"P-1"},"action":"order:read",
                 "resource":{"type":"order","id":"O-1","context_attributes":{"org_id":"OU-A"}}}
                """;

        mvc.perform(post("/api/v1/check").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        "请求体包含未知字段：subject.partyId。可用字段：party_id、acting_assignment_id、"
                                + "agent_id、on_behalf_of"))
                .andExpect(jsonPath("$.data.unknown_fields[0]").value("subject.partyId"));
    }

    @Test
    @DisplayName("/check/batch 的未知字段同样 400，路径带 requests[i] 前缀")
    void rejectsUnknownFieldInBatchItem() throws Exception {
        String body = """
                {"requests":[
                  {"subject":{"party_id":"P-1"},"action":"order:read",
                   "resource":{"type":"order","id":"O-1","context_attributes":{"org_id":"OU-A"}},
                   "context":{"asOf":"2024-06-01T00:00:00Z"}}
                ]}
                """;

        mvc.perform(post("/api/v1/check/batch").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message").value(
                        "请求体包含未知字段：requests[0].context.asOf。可用字段：as_of、as_known_at、dimension"))
                .andExpect(jsonPath("$.data.unknown_fields[0]").value("requests[0].context.asOf"));
    }

    @Test
    @DisplayName("context_attributes 是自由 Map：其内部键不参与未知字段校验")
    void allowsArbitraryContextAttributeKeys() throws Exception {
        String body = """
                {"subject":{"party_id":"P-1"},"action":"order:read",
                 "resource":{"type":"order","id":"O-1",
                             "context_attributes":{"org_id":"OU-A","biz_custom_key":"v"}},
                 "context":{"as_of":"2024-06-01T00:00:00Z"}}
                """;

        mvc.perform(post("/api/v1/check").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("其它接口（/roles 同形）带多余字段仍按原宽松行为处理，不被 check 规则误伤")
    void otherEndpointsRemainLenient() throws Exception {
        mvc.perform(post("/api/v1/roles").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleCode\":\"R-1\",\"roleName\":\"角色\",\"unknown_extra\":\"x\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role_code").value("R-1"));
    }

    /** 模拟 /roles 这类非 check 接口：全局 Jackson 保持"未知字段忽略"。 */
    @RestController
    @RequestMapping("/api/v1/roles")
    static class LenientOtherController {

        @PostMapping
        ApiResponse<Map<String, Object>> create(@RequestBody RoleBody body) {
            return ApiResponse.ok(Map.of("role_code", body.roleCode()));
        }

        record RoleBody(String roleCode, String roleName) {
        }
    }
}
