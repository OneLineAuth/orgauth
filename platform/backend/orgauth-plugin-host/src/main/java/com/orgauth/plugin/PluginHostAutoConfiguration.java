package com.orgauth.plugin;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * 插件宿主自动配置。
 *
 * <p>通过 {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports}
 * 被发现，<b>不需要</b>在业务服务的启动类或配置里加 {@code @Import}、也不需要
 * {@code @ComponentScan} 覆盖本包。这是"不改平台源码即可接入"的落点之一。</p>
 *
 * <p>开关：{@code orgauth.plugins.enabled}（默认 true）。目录：
 * {@code orgauth.plugins.dir}（默认 {@code ./plugins}）。</p>
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "orgauth.plugins", name = "enabled",
        havingValue = "true", matchIfMissing = true)
public class PluginHostAutoConfiguration {

    /**
     * 必须是 static：BeanFactoryPostProcessor 在配置类实例化之前就要被创建，
     * 非 static 方法会迫使整个配置类提前初始化，属于 Spring 明确警告的用法。
     */
    @Bean
    public static PluginBeanRegistrar orgauthPluginBeanRegistrar(Environment environment) {
        return new PluginBeanRegistrar(environment);
    }
}
