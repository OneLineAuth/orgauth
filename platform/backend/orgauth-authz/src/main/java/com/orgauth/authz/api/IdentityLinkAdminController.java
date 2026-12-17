package com.orgauth.authz.api;

import com.orgauth.authz.app.IdentityLinkAdminService;
import com.orgauth.common.api.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** identity_link 绠＄悊鐣岄潰 API锛坱enant_admin/platform_admin 鎵嶈兘鍐欙級銆?*/
@RestController
@RequestMapping(value = "/api/v1/identity-links", produces = "application/json;charset=UTF-8")
public class IdentityLinkAdminController {

    private final IdentityLinkAdminService service;

    public IdentityLinkAdminController(IdentityLinkAdminService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<List<Map<String, Object>>> list(
            @RequestParam(defaultValue = "100") int limit) {
        return ApiResponse.ok(service.list(limit));
    }

    @PostMapping(consumes = "application/json")
    public ApiResponse<Map<String, Object>> create(
            @Valid @RequestBody IdentityLinkAdminService.LinkRequest request) {
        return ApiResponse.ok(service.create(request));
    }

    @PutMapping(value = "/{linkId}", consumes = "application/json")
    public ApiResponse<Map<String, Object>> update(
            @PathVariable("linkId") String linkId,
            @Valid @RequestBody IdentityLinkAdminService.LinkRequest request) {
        return ApiResponse.ok(service.update(linkId, request));
    }
}

