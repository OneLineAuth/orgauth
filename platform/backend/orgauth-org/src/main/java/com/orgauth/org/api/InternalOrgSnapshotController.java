package com.orgauth.org.api;

import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.contract.common.SnapshotPage;
import com.orgauth.contract.org.OrgHierarchySnapshotRow;
import com.orgauth.contract.org.OrgViewSnapshotRow;
import com.orgauth.org.app.OrgSnapshotQueryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 内部接口：org_hierarchy 全量快照分页（TD-007 快照回填，供 authz 回填）。
 * 受 common 的 InternalAuthFilter 保护。
 */
@RestController
@RequestMapping(value = "/internal/v1/org-hierarchy", produces = "application/json;charset=UTF-8")
public class InternalOrgSnapshotController {

    private final OrgSnapshotQueryService service;

    public InternalOrgSnapshotController(OrgSnapshotQueryService service) {
        this.service = service;
    }

    @GetMapping("/snapshot")
    public ApiResponse<SnapshotPage<OrgHierarchySnapshotRow>> snapshot(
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

    @GetMapping("/views/snapshot")
    public ApiResponse<List<OrgViewSnapshotRow>> views(
            @RequestHeader("X-Tenant-Id") String tenantId) {
        TenantContext.set(tenantId);
        try {
            return ApiResponse.ok(service.views(tenantId));
        } finally {
            TenantContext.clear();
        }
    }
}
