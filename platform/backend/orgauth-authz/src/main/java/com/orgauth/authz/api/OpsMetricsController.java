package com.orgauth.authz.api;

import com.orgauth.authz.app.OpsMetricsDtos;
import com.orgauth.authz.app.OpsMetricsService;
import com.orgauth.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运维指标 API：{@code GET /api/v1/insights/metrics?window=24h}。
 *
 * <p>{@code window} 支持 {@code 1h|24h|7d}，默认 {@code 24h}；仅统计当前租户。
 * 字段口径见 {@link OpsMetricsDtos.Response}，实现见 {@link OpsMetricsService}。</p>
 *
 * <p>只新增路由：既有的 {@code /permission-health}、{@code /decision-volume} 不动。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/insights", produces = "application/json;charset=UTF-8")
public class OpsMetricsController {

    private final OpsMetricsService service;

    public OpsMetricsController(OpsMetricsService service) {
        this.service = service;
    }

    @GetMapping("/metrics")
    public ApiResponse<OpsMetricsDtos.Response> metrics(
            @RequestParam(value = "window", defaultValue = "24h") String window) {
        return ApiResponse.ok(service.metrics(window));
    }
}
