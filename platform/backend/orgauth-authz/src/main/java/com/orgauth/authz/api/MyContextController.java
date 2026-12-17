package com.orgauth.authz.api;

import com.orgauth.authz.app.MyContextService;
import com.orgauth.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 客户系统嵌入用：我的组织/角色/权限/可见范围。
 * 只读；不创建员工账号，不改变登录边界。
 */
@RestController
@RequestMapping(value = "/api/v1", produces = "application/json;charset=UTF-8")
public class MyContextController {

    private final MyContextService service;

    public MyContextController(MyContextService service) {
        this.service = service;
    }

    @GetMapping("/my-context")
    public ApiResponse<MyContextService.Result> context(
            @RequestParam("party_id") String partyId,
            @RequestParam(value = "action", defaultValue = "org:read") String action,
            @RequestParam(value = "view_code", defaultValue = "ADMIN") String viewCode) {
        return ApiResponse.ok(service.context(partyId, action, viewCode));
    }
}
