package com.orgauth.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 租户 RLS 配置。
 *
 * <p>{@code failFast} 默认 true：如果切面没跑在事务里（ORDER 配错），
 * 宁可启动/首次调用就报错，也不能在没有 RLS 的情况下查数据。
 * 只有本地无 PG 的纯接口调试场景才允许关掉。
 */
@ConfigurationProperties(prefix = "orgauth.tenant.rls")
public class TenantRlsProperties {

    private boolean enabled = true;
    private boolean failFast = true;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isFailFast() {
        return failFast;
    }

    public void setFailFast(boolean failFast) {
        this.failFast = failFast;
    }
}
