package com.orgauth.authz.api;

import com.orgauth.authz.app.DecisionVolumeDtos;
import com.orgauth.authz.app.DecisionVolumeService;
import com.orgauth.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 判定量周统计 API：{@code GET /api/v1/insights/decision-volume?weeks=8}。
 *
 * <p>返回 {@code data=[{week, client_id, decisions}]}，口径见 {@link DecisionVolumeService}：
 * 排除 {@code SANDBOX}，{@code client_id=null} 单独成行。</p>
 *
 * <p>不复用 {@code PermissionHealthController}：那是"体检报告"聚合，本接口是北极星时间序列，
 * 消费方与刷新频率都不同；只新增路由，不改既有接口。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/insights", produces = "application/json;charset=UTF-8")
public class DecisionVolumeController {

    private final DecisionVolumeService service;

    public DecisionVolumeController(DecisionVolumeService service) {
        this.service = service;
    }

    @GetMapping("/decision-volume")
    public ApiResponse<List<DecisionVolumeDtos.Row>> decisionVolume(
            @RequestParam(value = "weeks", defaultValue = "8") Integer weeks) {
        return ApiResponse.ok(service.weekly(weeks));
    }
}
