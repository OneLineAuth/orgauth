package com.orgauth.common.web;

import com.orgauth.common.api.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 全局异常处理的 HTTP 契约：(全局只此一份处理器，org/assign/authz 共用)
 *
 * <p>锁定三件事：
 * <ol>
 *   <li>框架级参数错误（缺失 / 类型不匹配）必须是 400 + 可诊断 message，而不是 500；</li>
 *   <li>405 / 404 保持各自的 HTTP 语义；</li>
 *   <li>任何分支都不把异常堆栈/内部细节泄露给调用方。</li>
 * </ol>
 */
class GlobalExceptionHandlerTest {

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new FixtureController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("缺必传参数 → 400 TS-COM-9001，message 指名参数，data.missing_fields=[must]")
    void missingParameterIs400WithFieldList() throws Exception {
        mvc.perform(get("/test/required"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message", containsString("must")))
                .andExpect(jsonPath("$.data.missing_fields[0]").value("must"))
                .andExpect(content().string(not(containsString("MissingServletRequestParameterException"))));
    }

    @Test
    @DisplayName("参数类型错误 as_of=abc → 400，message 含参数名/期望类型/实际值")
    void typeMismatchIs400WithDiagnostics() throws Exception {
        mvc.perform(get("/test/typed").param("as_of", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message", containsString("as_of")))
                .andExpect(jsonPath("$.message", containsString("int")))
                .andExpect(jsonPath("$.message", containsString("abc")))
                .andExpect(jsonPath("$.data.invalid_fields[0]").value("as_of"))
                .andExpect(content().string(not(containsString("MethodArgumentTypeMismatchException"))));
    }

    @Test
    @DisplayName("HTTP 方法不支持 → 405 TS-COM-9013")
    void methodNotSupportedIs405() throws Exception {
        mvc.perform(post("/test/required").param("must", "x"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("TS-COM-9013"))
                .andExpect(jsonPath("$.message", containsString("GET")));
    }

    @Test
    @DisplayName("路径不存在 → 404 TS-COM-9014，message 含路径")
    void noResourceIs404() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        ResponseEntity<ApiResponse<Object>> response = handler.handleNoResource(
                new NoResourceFoundException(HttpMethod.GET, "/api/v1/nope"));

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().code()).isEqualTo("TS-COM-9014");
        assertThat(response.getBody().message()).contains("/api/v1/nope");
    }

    @Test
    @DisplayName("合法请求 → 200 OK（回归：补映射不影响正常链路）")
    void validRequestStill200() throws Exception {
        mvc.perform(get("/test/required").param("must", "x"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"));
    }

    /**
     * 集成方最常见的第一个错：POST 不带 {@code Content-Type: application/json}。
     *
     * <p>Spring MVC 在进入 Controller 前抛 {@code HttpMediaTypeNotSupportedException}
     * （空 body 也会，因为 contentType 缺省成 octet-stream，Jackson 读不了），
     * 早期落进兜底分支 → 500 "未预期异常"，把"改个 header"误导成"服务器崩了"。</p>
     */
    @Test
    @DisplayName("Content-Type 为表单 → 415 TS-COM-9015，message 要求 application/json，data.supported=[application/json]")
    void unsupportedContentTypeIs415() throws Exception {
        mvc.perform(post("/test/json")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .content("force=true"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("TS-COM-9015"))
                .andExpect(jsonPath("$.message", containsString("application/json")))
                .andExpect(jsonPath("$.message", containsString("application/x-www-form-urlencoded")))
                .andExpect(jsonPath("$.data.supported[0]").value("application/json"))
                .andExpect(content().string(not(containsString("HttpMediaTypeNotSupportedException"))))
                .andExpect(content().string(not(containsString("at org.springframework"))));
    }

    @Test
    @DisplayName("有 body 但完全不带 Content-Type → 415（不是 500），message 说明需显式声明")
    void missingContentTypeIs415() throws Exception {
        // 真正缺 header 时 Spring 把 contentType 当 octet-stream，Jackson 读不了 → 415。
        // （body 为空且非必填的场景由业务接口自行决定，不经过媒体类型协商。）
        mvc.perform(post("/test/json").content("force=true"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("TS-COM-9015"))
                .andExpect(jsonPath("$.message", containsString("未提供 Content-Type")))
                .andExpect(jsonPath("$.message", containsString("application/octet-stream")))
                .andExpect(jsonPath("$.message", containsString("application/json")))
                .andExpect(jsonPath("$.data.supported[0]").value("application/json"));
    }

    @Test
    @DisplayName("非法 JSON 语法 {bad → 400 TS-COM-9001，message 说明解析失败且不泄露堆栈")
    void malformedJsonIs400() throws Exception {
        mvc.perform(post("/test/json")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{bad"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message", containsString("JSON")))
                .andExpect(content().string(not(containsString("JsonParseException"))))
                .andExpect(content().string(not(containsString("at com.fasterxml"))));
    }

    @Test
    @DisplayName("JSON 字段类型不符 {\"force\":\"abc\"} → 400 并指出字段名与期望类型")
    void jsonFieldTypeMismatchIs400() throws Exception {
        mvc.perform(post("/test/json")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"force\":\"abc\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message", containsString("force")))
                .andExpect(jsonPath("$.message", containsString("boolean")))
                .andExpect(jsonPath("$.data.invalid_fields[0]").value("force"));
    }

    @Test
    @DisplayName("view_code 格式非法 → 400，message 含当前值与期望格式，供用户直接改")
    void invalidViewCodeShowsCurrentValueAndRequirement() throws Exception {
        mvc.perform(post("/test/view-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"viewCode\":\"测试架构\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TS-COM-9001"))
                .andExpect(jsonPath("$.message", containsString("视图编码 view_code")))
                .andExpect(jsonPath("$.message", containsString("当前值「测试架构」")))
                .andExpect(jsonPath("$.message", containsString("大写字母开头")))
                .andExpect(jsonPath("$.message", containsString("A-Z、0-9、下划线")))
                .andExpect(jsonPath("$.data.invalid_fields[0]").value("viewCode"));
    }

    @Test
    @DisplayName("Accept 无法满足 → 406 TS-COM-9016，message 给出可接受类型")
    void notAcceptableIs406() throws Exception {
        mvc.perform(get("/test/required").param("must", "x").accept(MediaType.APPLICATION_XML))
                .andExpect(status().isNotAcceptable())
                .andExpect(jsonPath("$.code").value("TS-COM-9016"))
                .andExpect(jsonPath("$.message", containsString("application/json")))
                .andExpect(content().string(not(containsString("HttpMediaTypeNotAcceptableException"))));
    }

    @Test
    @DisplayName("合法 JSON → 仍 200 OK（回归：补映射不影响正常链路）")
    void validJsonStill200() throws Exception {
        mvc.perform(post("/test/json")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"force\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"));
    }

    @Test
    @DisplayName("未知异常 → 500 TS-COM-1001，不泄露内部信息/堆栈")
    void unknownExceptionDoesNotLeakInternals() throws Exception {
        mvc.perform(get("/test/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("TS-COM-1001"))
                .andExpect(content().string(not(containsString("db-password"))))
                .andExpect(content().string(not(containsString("RuntimeException"))));
    }

    /** 只在测试里存在的端点，用来触发 Spring MVC 的框架级异常。 */
    @RestController
    @RequestMapping("/test")
    static class FixtureController {

        @GetMapping("/required")
        ApiResponse<String> required(@RequestParam("must") String must) {
            return ApiResponse.ok(must);
        }

        @GetMapping("/typed")
        ApiResponse<Integer> typed(@RequestParam("as_of") int asOf) {
            return ApiResponse.ok(asOf);
        }

        @GetMapping("/boom")
        ApiResponse<String> boom() {
            throw new IllegalStateException("db-password=secret");
        }

        /** 模拟真实业务接口：JSON body + 可反序列化的 record（如 PositionController#disable）。 */
        @PostMapping("/json")
        ApiResponse<String> json(@RequestBody TestBody body) {
            return ApiResponse.ok(String.valueOf(body.force()));
        }

        @PostMapping("/view-code")
        ApiResponse<String> viewCode(@Valid @RequestBody ViewCodeBody body) {
            return ApiResponse.ok(body.viewCode());
        }
    }

    /** 字段用 boolean 而非 String，才能触发 Jackson 的 InvalidFormatException。 */
    record TestBody(boolean force) {
    }

    /** 与 CreateOrgUnitRequest.viewCode 同一条规则，锁定 400 文案必须带当前值与期望格式。 */
    record ViewCodeBody(
            @NotBlank(message = "要求：必填，例如 PROJECT")
            @Pattern(regexp = "^[A-Z][A-Z0-9_]*$",
                    message = "要求：大写字母开头，仅含 A-Z、0-9、下划线，长度 1–32。")
            String viewCode) {
    }
}
