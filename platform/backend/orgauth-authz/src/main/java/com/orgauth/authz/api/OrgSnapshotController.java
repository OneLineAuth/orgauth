package com.orgauth.authz.api;

import com.orgauth.authz.app.OrgSnapshotService;
import com.orgauth.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** SDK 组织快照（边表），用于本地 OrgSnapshot + 周期对账。 */
@RestController
@RequestMapping(value = "/api/v1", produces = "application/json;charset=UTF-8")
public class OrgSnapshotController {

    private final OrgSnapshotService service;

    public OrgSnapshotController(OrgSnapshotService service) {
        this.service = service;
    }

    @GetMapping("/org-snapshot")
    public ApiResponse<OrgSnapshotService.Result> snapshot(
            @RequestParam(value = "view_code", defaultValue = "ADMIN") String viewCode) {
        return ApiResponse.ok(service.snapshot(viewCode));
    }
}
