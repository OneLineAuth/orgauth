package com.orgauth.assign.api;

import com.orgauth.assign.app.AssignmentMigrateAppService;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.tenant.TenantContext;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 内部接口：人员迁移（供 org 变更执行器调用）。
 *
 * <p><b>为什么放在 /internal 前缀下</b>：它不接受用户直接调用，只接受服务间调用。
 * 与对外 `/api/v1` 前缀分离，网关可以按前缀整体拒绝外部流量 ——
 * 这比"在同一个前缀下加一个鉴权判断"更难被绕过。</p>
 *
 * <p>租户从请求体显式取（服务间调用没有用户会话），并且必须在进入
 * {@code @Transactional} 服务方法<b>之前</b>设置到上下文，否则 RLS 拿不到。</p>
 */
@RestController
@RequestMapping(value = "/internal/v1", produces = "application/json;charset=UTF-8")
public class InternalMigrationController {

    private final AssignmentMigrateAppService appService;

    public InternalMigrationController(AssignmentMigrateAppService appService) {
        this.appService = appService;
    }

    @PostMapping(value = "/assignments/migrate", consumes = "application/json")
    public ApiResponse<AssignmentMigrateAppService.MigrateResult> migrate(
            @RequestBody MigrateRequest request) {
        TenantContext.set(request.tenantId());
        try {
            AssignmentMigrateAppService.MigrateResult result = appService.migrate(
                    new AssignmentMigrateAppService.MigrateCommand(
                            request.tenantId(), request.changeId(), request.fromOrgUnitId(),
                            request.toOrgUnitId(), request.effectDate(), request.assignmentIds(),
                            request.allowBackdated()));
            return ApiResponse.ok(result);
        } finally {
            TenantContext.clear();
        }
    }

    public record MigrateRequest(String tenantId, String changeId, String fromOrgUnitId,
                                 String toOrgUnitId, String effectDate, List<String> assignmentIds,
                                 boolean allowBackdated) {
    }
}
