package com.orgauth.org.api;

import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.contract.org.OrgUnitNameRow;
import com.orgauth.org.app.OrgSnapshotQueryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;
import java.util.List;

/**
 * 内部接口：组织单元「编码 → 名称」批量查询。
 *
 * <p><b>为什么需要它：</b>authz 的集合展开接口只持有组织 ID（判定快照里没有名称），
 * 控制台要显示「集团燃料部」而不是「OU-GROUP-FUEL」。名称属于 org 的主数据，
 * authz 不得跨 schema 直读 {@code orgauth_org.org_unit}，所以走本内部接口
 * （与 {@code /internal/v1/org-hierarchy/snapshot} 同一条 HMAC 通道）。</p>
 *
 * <p>受 common 的 {@code InternalAuthFilter} 保护（{@code /internal/**} 前缀）。</p>
 */
@RestController
@RequestMapping(value = "/internal/v1/org-units", produces = "application/json;charset=UTF-8")
public class InternalOrgUnitNameController {

    private final OrgSnapshotQueryService service;

    public InternalOrgUnitNameController(OrgSnapshotQueryService service) {
        this.service = service;
    }

    /**
     * {@code GET /internal/v1/org-units/names?ids=OU-A,OU-B}。
     *
     * <p>用逗号分隔而不是重复参数：内部调用方是代码，查询串越简单越不容易被代理改写。</p>
     */
    @GetMapping("/names")
    public ApiResponse<List<OrgUnitNameRow>> names(
            @RequestHeader("X-Tenant-Id") String tenantId,
            @RequestParam(name = "ids", required = false) String ids) {
        List<String> orgUnitIds = ids == null || ids.isBlank()
                ? List.of()
                : Arrays.stream(ids.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        TenantContext.set(tenantId);
        try {
            return ApiResponse.ok(service.names(tenantId, orgUnitIds));
        } finally {
            TenantContext.clear();
        }
    }
}
