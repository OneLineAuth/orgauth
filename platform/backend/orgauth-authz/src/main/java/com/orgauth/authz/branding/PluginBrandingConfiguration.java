package com.orgauth.authz.branding;

import com.orgauth.common.branding.BrandingManifestSource;
import com.orgauth.plugin.PluginManager;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * 把"已加载插件的白标"接进公共白标解析链（v1.5 P2）。
 *
 * <p>接口 {@link BrandingManifestSource} 定义在 orgauth-common，实现放在 authz：
 * 只有 authz 依赖 orgauth-plugin-host。这样 common 不需要认识插件宿主，
 * org/assign 也照常只返回部署级 + 默认值，模块边界不被白标这件事撕开。</p>
 *
 * <p>插件宿主关闭（{@code orgauth.plugins.enabled=false}）时拿不到 {@link PluginManager}，
 * 返回空 Map，白标自动回落到部署级/默认值。</p>
 */
@Configuration(proxyBeanMethods = false)
public class PluginBrandingConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public BrandingManifestSource pluginBrandingManifestSource(
            ObjectProvider<PluginManager> pluginManager) {
        return () -> {
            PluginManager manager = pluginManager.getIfAvailable();
            return manager == null ? Map.of() : manager.branding();
        };
    }
}
