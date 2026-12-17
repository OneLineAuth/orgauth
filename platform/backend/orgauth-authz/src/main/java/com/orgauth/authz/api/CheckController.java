package com.orgauth.authz.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.orgauth.authz.app.AuthorizationAppService;
import com.orgauth.authz.app.CheckDtos;
import com.orgauth.common.api.ApiResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 鉴权引擎出口：{@code POST /api/v1/check}。
 *
 * <p>这是整个平台唯一允许外部系统调用的判定入口（PM 红线：外部系统不得直连OrgAuth库）。
 * 返回值里同时给"能不能做"（decision）和"能对哪些数据做"（row_filters），
 * 业务方据此拼查询条件，而不是自己猜权限。</p>
 */
@RestController
@RequestMapping(value = "/api/v1", produces = "application/json;charset=UTF-8")
public class CheckController {

    private final AuthorizationAppService appService;

    public CheckController(AuthorizationAppService appService) {
        this.appService = appService;
    }

    /**
     * 单条判定。
     *
     * <p><b>请求体先过 {@link CheckRequestGuard}：</b>未知字段一律 400，并列出该层级的可用字段。
     * 这里刻意接 {@link JsonNode} 而不是直接接 DTO —— 全局 Jackson 会静默忽略未知字段，
     * 而 {@code context.asOf} 这类拼写错误会改变 {@code as_of} 的取值，进而改变授权结论。
     * 校验与严格反序列化都封装在 guard 内，只作用于本接口（以及 batch），不影响全局。</p>
     */
    @PostMapping(value = "/check", consumes = "application/json")
    public ApiResponse<CheckDtos.Response> check(@RequestBody JsonNode body) {
        return ApiResponse.ok(appService.check(CheckRequestGuard.readRequest(body)));
    }

    /**
     * 一次判定多条资源，单条失败返回 DENY + error，不影响其它条。
     *
     * <p>与单条相同：任一条带未知字段 → 整批 400（错误路径带 {@code requests[i].} 前缀），
     * 绝不"忽略拼错的字段、继续按默认值判定"。</p>
     */
    @PostMapping(value = "/check/batch", consumes = "application/json")
    public ApiResponse<CheckDtos.BatchResponse> batch(@RequestBody JsonNode body) {
        return ApiResponse.ok(appService.batchCheck(CheckRequestGuard.readBatch(body)));
    }
}
