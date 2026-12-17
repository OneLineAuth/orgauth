package com.orgauth.plugin;

import com.orgauth.spi.SpiExtension;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.config.SingletonBeanRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.DefaultSingletonBeanRegistry;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;

/**
 * 把已加载的插件 SPI 实现注册成 Spring 单例 Bean。
 *
 * <p><b>为什么用 {@link BeanDefinitionRegistryPostProcessor} 而不是 @ComponentScan</b>：
 * 插件类在子 ClassLoader 里，Spring 的扫描器看不到；而且扫描器要求类上有 {@code @Component}，
 * 等于把"能不能被加载"降级成"ISV 有没有写对注解"。这里是宿主主动注册：插件只需要实现 SPI。</p>
 *
 * <p>注册发生在普通 Bean 实例化之前，因此 {@code SpiConfiguration} 里的
 * {@code ObjectProvider<ScopeResolver>} 能像发现普通 Bean 一样发现插件；
 * 平台侧一行代码都不用改，SPI 接口签名也不变。</p>
 *
 * <p>插件目录：{@code orgauth.plugins.dir}，默认 {@code ./plugins}。相对路径
 * <b>相对 jar 所在目录</b>解析（开发态 classpath 为目录时回落到进程工作目录），
 * 详见 {@link PluginsDirResolver}；解析结果与来源会以 INFO 打印，目录不存在时由
 * {@link PluginManager} 打 WARN，避免“插件静默失效”。</p>
 */
public final class PluginBeanRegistrar implements BeanDefinitionRegistryPostProcessor, Ordered {

    public static final String PLUGINS_DIR_PROPERTY = PluginsDirResolver.PROPERTY;
    public static final String DEFAULT_PLUGINS_DIR = PluginsDirResolver.DEFAULT_PLUGINS_DIR;
    public static final String MANAGER_BEAN_NAME = "orgauthPluginManager";

    private static final Logger log = LoggerFactory.getLogger(PluginBeanRegistrar.class);

    private final Environment environment;
    private volatile PluginManager pluginManager;

    public PluginBeanRegistrar(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
        Path pluginsDir = resolvePluginsDir();
        PluginManager manager;
        try {
            manager = PluginManager.load(pluginsDir);
        } catch (RuntimeException e) {
            // 插件宿主自身绝不能让平台启动失败：目录权限、路径异常都降级为"没有插件"。
            log.error("[plugins] 插件加载器异常，按无插件启动：{}", e.getMessage(), e);
            manager = PluginManager.empty(pluginsDir);
        }
        this.pluginManager = manager;

        if (!(registry instanceof SingletonBeanRegistry singletonRegistry)) {
            log.warn("[plugins] 当前 BeanDefinitionRegistry 不支持单例注册（{}），插件已加载但不会生效",
                    registry.getClass().getName());
            return;
        }

        int registered = 0;
        for (PluginLoadResult result : manager.loaded()) {
            for (SpiExtension extension : result.extensions()) {
                String beanName = beanName(result.pluginId(), extension);
                if (singletonRegistry.containsSingleton(beanName)) {
                    log.warn("[plugins] Bean 名冲突，跳过注册：{}", beanName);
                    continue;
                }
                singletonRegistry.registerSingleton(beanName, extension);
                registered++;
            }
        }

        singletonRegistry.registerSingleton(MANAGER_BEAN_NAME, manager);
        if (registry instanceof DefaultSingletonBeanRegistry disposableRegistry) {
            // 容器关闭时释放插件 ClassLoader（不做热部署，但句柄要还）。
            disposableRegistry.registerDisposableBean(MANAGER_BEAN_NAME, manager::close);
        }
        if (registered > 0) {
            log.info("[plugins] 已注册 {} 个插件 SPI Bean 到 Spring 容器（插件目录 {}）",
                    registered, manager.directory());
        } else {
            log.info("[plugins] 没有插件 SPI Bean 注册，SpiRegistry 将使用内置默认实现");
        }
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
        // 不需要修改 Bean 定义：单例已在 postProcessBeanDefinitionRegistry 阶段注册。
    }

    /** 必须早于 SpiConfiguration 的 ObjectProvider 解析。 */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    public PluginManager pluginManager() {
        return pluginManager;
    }

    private Path resolvePluginsDir() {
        String configured = environment == null ? null
                : environment.getProperty(PLUGINS_DIR_PROPERTY);
        PluginsDirResolver.Base base = PluginsDirResolver.applicationBase();
        PluginsDirResolver.Resolution resolution;
        try {
            resolution = PluginsDirResolver.resolve(configured, base);
        } catch (InvalidPathException e) {
            // 非法路径不能打断启动：退回默认值，但必须把原始值打出来，否则等同于静默。
            log.error("[plugins] {}={} 不是合法路径，按默认值 {} 处理（解析基准：{} {}）",
                    PLUGINS_DIR_PROPERTY, configured, DEFAULT_PLUGINS_DIR,
                    base.label(), base.directory(), e);
            resolution = PluginsDirResolver.resolve(null, base);
        }
        String note = base.jarDirectory()
                ? "；相对路径按 jar 所在目录解析，与启动时的工作目录无关"
                : "；未以 jar 方式启动（开发态 classpath 目录），相对路径回落进程工作目录";
        log.info("[plugins] 插件目录解析为：{}（来源：{}；解析基准：{} {}）{}",
                resolution.directory(), resolution.sourceLabel(),
                base.label(), base.directory(), note);
        return resolution.directory();
    }

    private static String beanName(String pluginId, SpiExtension extension) {
        // 不做大小写折叠：Bean 名本身大小写敏感，折叠会把 id=A/a 的两个插件误判为冲突。
        return "orgauthPlugin." + pluginId + "." + extension.getClass().getName();
    }
}
