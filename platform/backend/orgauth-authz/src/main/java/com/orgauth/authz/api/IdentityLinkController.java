package com.orgauth.authz.api;

import com.orgauth.authz.app.IdentityLinkService;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.web.AdminAuthProperties;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 网关内部身份解析：issuer + username -> tenant/party/admin_role。
 *
 * <p>该路径在 AdminAuthFilter 的 /internal 白名单内，因此必须自己校验网关密钥。</p>
 */
@RestController
@RequestMapping(value = "/internal/identity-links", produces = "application/json;charset=UTF-8")
public class IdentityLinkController {

    private final IdentityLinkService service;
    private final AdminAuthProperties properties;

    public IdentityLinkController(IdentityLinkService service, AdminAuthProperties properties) {
        this.service = service;
        this.properties = properties;
    }

    @GetMapping("/resolve")
    public ApiResponse<Map<String, Object>> resolve(
            @RequestParam String issuer,
            @RequestParam String username,
            @RequestHeader(value = "X-Admin-Gateway-Secret", required = false) String secret) {
        if (secret == null || !secret.equals(properties.getGatewaySecret())) {
            throw new BizException(KernelErrorCode.UNAUTHORIZED, "网关密钥无效");
        }
        return ApiResponse.ok(service.resolve(issuer, username));
    }
}
