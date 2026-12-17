package com.orgauth.authz.api;

import com.orgauth.authz.app.ExplicitDenyService;
import com.orgauth.common.api.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 显式拒绝规则管理。 */
@RestController
@RequestMapping(value = "/api/v1/deny-rules", produces = "application/json;charset=UTF-8")
public class ExplicitDenyController {

    private final ExplicitDenyService service;

    public ExplicitDenyController(ExplicitDenyService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<List<Map<String, Object>>> list(
            @RequestParam(defaultValue = "100") int limit) {
        return ApiResponse.ok(service.list(limit));
    }

    @PostMapping(consumes = "application/json")
    public ApiResponse<Map<String, Object>> create(
            @Valid @RequestBody ExplicitDenyService.Item item) {
        return ApiResponse.ok(service.create(item));
    }

    @PutMapping(value = "/{denyId}", consumes = "application/json")
    public ApiResponse<Map<String, Object>> update(
            @PathVariable("denyId") String denyId,
            @Valid @RequestBody ExplicitDenyService.Item item) {
        return ApiResponse.ok(service.update(denyId, item));
    }

    /**
     * 停用规则（软删除，is_active=false）。不做物理删除：
     * 禁止事项属于审计敏感配置，历史必须可追溯，且停用后判定立即不再命中。
     */
    @PatchMapping("/{denyId}/deactivate")
    public ApiResponse<Map<String, Object>> deactivate(@PathVariable("denyId") String denyId) {
        return ApiResponse.ok(service.deactivate(denyId));
    }
}
