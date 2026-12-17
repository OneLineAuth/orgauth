package com.orgauth.authz.api;

import com.orgauth.authz.app.SnapshotBackfillService;
import com.orgauth.common.api.ApiResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 内部接口：TD-007 快照回填 快照回填（受 common InternalAuthFilter 保护）。
 *
 * <p>一次只回填一个租户，避免"全租户长事务"和签名租户头语义不清。</p>
 */
@RestController
@RequestMapping(value = "/internal/v1/authz/snapshot", produces = "application/json;charset=UTF-8")
public class InternalSnapshotBackfillController {

    private final SnapshotBackfillService service;

    public InternalSnapshotBackfillController(SnapshotBackfillService service) {
        this.service = service;
    }

    @PostMapping("/backfill")
    public ApiResponse<SnapshotBackfillService.Result> backfill(
            @RequestParam("tenant_id") String tenantId) {
        return ApiResponse.ok(service.backfill(tenantId));
    }
}
