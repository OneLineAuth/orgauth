package com.orgauth.common.branding;

import com.orgauth.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 系统外观配置（v1.5 P2 / P3 档 1）。
 *
 * <ul>
 *   <li>{@code GET /api/v1/system/branding}：白标，<b>免鉴权</b>——登录页也要能读；</li>
 *   <li>{@code GET /api/v1/system/ui-config}：字段标签/列显隐/字典。<b>同样免鉴权</b>，
 *       因为它是纯展示元数据（不含租户数据），免鉴权才能保证刷新登录页时也已就绪，
 *       否则未登录的首次渲染会先闪一版默认文案；</li>
 *   <li>{@code GET /api/v1/system/auth-config}：控制台运行时认证模式（local/oidc）。
 *       <b>必须免鉴权</b>：登录页要在渲染任何表单之前拿到它；若受保护，
 *       未登录时永远读不到，又退回"猜一个模式"的老问题。</li>
 * </ul>
 *
 * <p>两个接口都走平台统一信封 {@link ApiResponse}，前端 {@code request()} 解包后拿到 data。
 * 这是全平台一致的规约；单独为白标破例返回裸对象会逼前端写第二套解包。</p>
 *
 * <p>返回对象字段名由全局 SNAKE_CASE 策略决定，类里不写 @JsonProperty。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/system", produces = "application/json;charset=UTF-8")
public class SystemConfigController {

    private final BrandingService brandingService;
    private final UiConfigService uiConfigService;
    private final AuthConfigService authConfigService;

    public SystemConfigController(BrandingService brandingService, UiConfigService uiConfigService,
                                  AuthConfigService authConfigService) {
        this.brandingService = brandingService;
        this.uiConfigService = uiConfigService;
        this.authConfigService = authConfigService;
    }

    @GetMapping("/branding")
    public ApiResponse<Branding> branding() {
        return ApiResponse.ok(brandingService.resolve());
    }

    @GetMapping("/ui-config")
    public ApiResponse<UiConfig> uiConfig() {
        return ApiResponse.ok(uiConfigService.resolve());
    }

    /**
     * 控制台登录页的运行时认证配置。不传任何租户/身份信息，也不读数据库：
     * 部署级配置在进程启动时已解析，登录页只做一次只读拉取。
     */
    @GetMapping("/auth-config")
    public ApiResponse<AuthConfig> authConfig() {
        return ApiResponse.ok(authConfigService.resolve());
    }
}
