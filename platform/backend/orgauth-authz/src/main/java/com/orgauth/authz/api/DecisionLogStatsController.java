package com.orgauth.authz.api;

import com.orgauth.authz.app.DecisionLogStats;
import com.orgauth.authz.app.DecisionLogWriter;
import com.orgauth.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 决策日志异步写的运行指标：{@code GET /api/v1/insights/decision-log}。
 *
 * <p>v1.5 性能修复要求"降级次数、丢队列次数（应为 0）、flush 平均耗时"可被外部观测；
 * 与 {@code /metrics} 一样只新增路由、只读，不写库、不改表。计数口径见
 * {@link DecisionLogStats}，数值即进程内累计值（重启归零）。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/insights", produces = "application/json;charset=UTF-8")
public class DecisionLogStatsController {

    private final DecisionLogWriter writer;

    public DecisionLogStatsController(DecisionLogWriter writer) {
        this.writer = writer;
    }

    @GetMapping("/decision-log")
    public ApiResponse<DecisionLogStats> stats() {
        return ApiResponse.ok(writer.stats());
    }
}
