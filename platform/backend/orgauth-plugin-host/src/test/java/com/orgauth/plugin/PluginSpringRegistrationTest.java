package com.orgauth.plugin;

import com.example.orgauth.plugin.bad.FailingScopeResolver;
import com.example.orgauth.plugin.good.GoodScopeResolver;
import com.orgauth.spi.ScopeResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 注册链路测试：插件实例必须作为普通 Spring Bean 出现在
 * {@code ObjectProvider<ScopeResolver>} 里，SpiRegistry 才会选中它。
 */
class PluginSpringRegistrationTest {

    @TempDir
    Path tempDir;

    @Test
    void pluginImplementationIsVisibleToObjectProvider() throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "good",
                PluginJarFixture.manifest("good", "1.0.0", "1.0", true,
                        GoodScopeResolver.class.getName()),
                GoodScopeResolver.class);

        try (AnnotationConfigApplicationContext context = contextFor(root)) {
            Collector collector = context.getBean(Collector.class);
            assertThat(collector.scopeResolvers()).hasSize(1);
            assertThat(collector.scopeResolvers().get(0).getClass().getName())
                    .isEqualTo(GoodScopeResolver.class.getName());

            PluginManager manager = context.getBean(PluginManager.class);
            assertThat(manager.loaded()).hasSize(1);
            assertThat(manager.directory()).isEqualTo(root.toAbsolutePath().normalize());
        }
    }

    @Test
    void brokenPluginDoesNotBlockContextRefresh() throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "bad-init",
                PluginJarFixture.manifest("bad-init", "1.0.0", "1.0", true,
                        FailingScopeResolver.class.getName()),
                FailingScopeResolver.class);
        PluginJarFixture.createPlugin(root, "good",
                PluginJarFixture.manifest("good", "1.0.0", "1.0", true,
                        GoodScopeResolver.class.getName()),
                GoodScopeResolver.class);

        assertThatCode(() -> {
            try (AnnotationConfigApplicationContext context = contextFor(root)) {
                assertThat(context.getBean(Collector.class).scopeResolvers()).hasSize(1);
                // 容器能正常启动，说明坏插件没有把 refresh 打挂
                assertThat(context.isActive()).isTrue();
            }
        }).doesNotThrowAnyException();
    }

    @Test
    void noPluginMeansEmptyProvider() throws IOException {
        Path root = tempDir.resolve("plugins");
        java.nio.file.Files.createDirectories(root);

        try (AnnotationConfigApplicationContext context = contextFor(root)) {
            assertThat(context.getBean(Collector.class).scopeResolvers()).isEmpty();
        }
    }

    private static AnnotationConfigApplicationContext contextFor(Path pluginsRoot) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test-plugins",
                Map.of(PluginBeanRegistrar.PLUGINS_DIR_PROPERTY, pluginsRoot.toString())));

        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.setEnvironment(environment);
        context.registerBean(PluginBeanRegistrar.class,
                () -> new PluginBeanRegistrar(environment));
        context.register(CollectorConfiguration.class);
        context.refresh();
        return context;
    }

    @Configuration(proxyBeanMethods = false)
    static class CollectorConfiguration {

        @Bean
        Collector collector(ObjectProvider<ScopeResolver> scopeResolvers) {
            return new Collector(scopeResolvers.orderedStream().toList());
        }
    }

    record Collector(List<ScopeResolver> scopeResolvers) {
    }
}
