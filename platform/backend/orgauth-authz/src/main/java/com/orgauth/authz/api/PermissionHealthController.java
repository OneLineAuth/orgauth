package com.orgauth.authz.api;

import com.orgauth.authz.app.PermissionHealthService;
import com.orgauth.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 权限体检报告 API（auditor 可读）。 */
@RestController
@RequestMapping(value = "/api/v1/insights", produces = "application/json;charset=UTF-8")
public class PermissionHealthController {

    private final PermissionHealthService service;

    public PermissionHealthController(PermissionHealthService service) {
        this.service = service;
    }

    @GetMapping("/permission-health")
    public ApiResponse<Map<String, Object>> report(
            @RequestParam(value = "days", defaultValue = "30") int days) {
        int safeDays = Math.min(Math.max(days, 1), 365);
        return ApiResponse.ok(service.report(safeDays));
    }
}
