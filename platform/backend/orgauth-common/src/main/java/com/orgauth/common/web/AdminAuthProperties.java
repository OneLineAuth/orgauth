package com.orgauth.common.web;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 管理端认证配置。
 *
 * <p>默认 dev：沿用 X-Tenant-Id / X-Actor-Id（仅本地开发）。
 * gateway：只接受受信网关注入的请求头 + 共享密钥。
 * local：本地管理员 bootstrap 登录，HMAC Token；默认关闭，仅无 IdP/POC/air-gap 使用。</p>
 */
@ConfigurationProperties(prefix = "orgauth.admin.auth")
public class AdminAuthProperties {

    /** dev | gateway | local */
    private String mode = "dev";

    /** HMAC secret for local admin token. */
    private String tokenSecret = "";

    /** Shared secret that only the trusted gateway knows. */
    private String gatewaySecret = "";

    private String localUsername = "";
    private String localPassword = "";
    private String localTenant = "";
    private String localParty = "";
    private String localRole = "platform_admin";
    private long tokenTtlSeconds = 1800;

    /**
     * 演示环境「一键登录」：登录页一键以本地管理员身份登录（POST /api/v1/auth/demo-login）。
     * 仅用于公开体验站；默认关闭，生产必须关闭。
     */
    private boolean demoLoginEnabled = false;

    /** /check 是否要求 API Key；默认关闭，生产建议开启。 */
    private boolean checkRequireApiKey = false;
    private String checkApiKey = "";

    /**
     * 管理员"切换查看身份"（Act as）总开关，默认开启。
     *
     * <p>关闭时前后端都必须表现为"该能力不存在"：前端不展示入口，后端完全忽略
     * {@code X-Act-As} 头（不报 403，也不切换身份）。</p>
     */
    private boolean actAsEnabled = true;

    /**
     * API Key 的归属名，写入 {@code authz_decision_log.client_id}（V22 北极星口径）。
     *
     * <p>未配置时留空 → {@code client_id} 写 NULL（"未登记调用方"），统计时单列；
     * 不得填 {@code SANDBOX}（该值专属于控制台沙箱）。</p>
     */
    private String checkApiKeyName = "";

    public String getMode() { return mode; }
    public void setMode(String mode) { this.mode = mode; }

    public String getTokenSecret() { return tokenSecret; }
    public void setTokenSecret(String tokenSecret) { this.tokenSecret = tokenSecret; }

    public String getGatewaySecret() { return gatewaySecret; }
    public void setGatewaySecret(String gatewaySecret) { this.gatewaySecret = gatewaySecret; }

    public String getLocalUsername() { return localUsername; }
    public void setLocalUsername(String localUsername) { this.localUsername = localUsername; }

    public String getLocalPassword() { return localPassword; }
    public void setLocalPassword(String localPassword) { this.localPassword = localPassword; }

    public String getLocalTenant() { return localTenant; }
    public void setLocalTenant(String localTenant) { this.localTenant = localTenant; }

    public String getLocalParty() { return localParty; }
    public void setLocalParty(String localParty) { this.localParty = localParty; }

    public String getLocalRole() { return localRole; }
    public void setLocalRole(String localRole) { this.localRole = localRole; }

    public long getTokenTtlSeconds() { return tokenTtlSeconds; }

    public boolean isDemoLoginEnabled() { return demoLoginEnabled; }
    public void setDemoLoginEnabled(boolean demoLoginEnabled) { this.demoLoginEnabled = demoLoginEnabled; }
    public void setTokenTtlSeconds(long tokenTtlSeconds) { this.tokenTtlSeconds = tokenTtlSeconds; }

    public boolean isCheckRequireApiKey() { return checkRequireApiKey; }
    public void setCheckRequireApiKey(boolean checkRequireApiKey) { this.checkRequireApiKey = checkRequireApiKey; }

    public String getCheckApiKey() { return checkApiKey; }
    public void setCheckApiKey(String checkApiKey) { this.checkApiKey = checkApiKey; }

    public String getCheckApiKeyName() { return checkApiKeyName; }
    public void setCheckApiKeyName(String checkApiKeyName) { this.checkApiKeyName = checkApiKeyName; }

    public boolean isActAsEnabled() { return actAsEnabled; }
    public void setActAsEnabled(boolean actAsEnabled) { this.actAsEnabled = actAsEnabled; }
}
