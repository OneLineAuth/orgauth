package com.orgauth.assign.api;

import com.orgauth.assign.app.AssignmentSnapshotQueryService;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.contract.assign.AssignmentSnapshotRow;
import com.orgauth.contract.common.SnapshotPage;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 内部接口：任职全量快照分页（TD-007 快照回填，供 authz 回填）。
 *
 * <p>受 common 的 InternalAuthFilter 保护（HMAC + 时间窗）；租户从请求头取，
 * 必须在进入 @Transactional 服务方法前设置 TenantContext。</p>
 */
@RestController
@RequestMapping(value = "/internal/v1/assignments", produces = "application/json;charset=UTF-8")
public class InternalAssignmentSnapshotController {

    private final AssignmentSnapshotQueryService service;

    public InternalAssignmentSnapshotController(AssignmentSnapshotQueryService service) {
        this.service = service;
    }

    @GetMapping("/snapshot")
    public ApiResponse<SnapshotPage<AssignmentSnapshotRow>> snapshot(
            @RequestHeader("X-Tenant-Id") String tenantId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "500") int size) {
        TenantContext.set(tenantId);
        try {
            return ApiResponse.ok(service.page(tenantId, page, size));
        } finally {
            TenantContext.clear();
        }
    }
}
