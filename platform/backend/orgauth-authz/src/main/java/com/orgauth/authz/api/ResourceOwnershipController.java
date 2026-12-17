package com.orgauth.authz.api;

import com.orgauth.authz.app.ResourceOwnershipService;
import com.orgauth.common.api.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 可选资源归属索引：单条/批量 upsert，不做业务主数据 CRUD。 */
@RestController
@RequestMapping(value = "/api/v1/resource-ownership", produces = "application/json;charset=UTF-8")
public class ResourceOwnershipController {

    private final ResourceOwnershipService service;

    public ResourceOwnershipController(ResourceOwnershipService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<List<Map<String, Object>>> list(
            @RequestParam(defaultValue = "100") int limit) {
        return ApiResponse.ok(service.list(limit));
    }

    @PostMapping(consumes = "application/json")
    public ApiResponse<Map<String, Object>> upsert(
            @Valid @RequestBody ResourceOwnershipService.Item item) {
        return ApiResponse.ok(service.upsert(item));
    }

    @PostMapping(value = "/batch", consumes = "application/json")
    public ApiResponse<Map<String, Object>> batch(
            @Valid @RequestBody BatchRequest request) {
        int count = service.upsertBatch(request.items());
        return ApiResponse.ok(Map.of("upserted", count));
    }

    public record BatchRequest(@NotEmpty List<ResourceOwnershipService.Item> items) {
    }
}
