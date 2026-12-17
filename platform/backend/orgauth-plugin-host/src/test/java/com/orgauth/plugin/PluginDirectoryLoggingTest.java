package com.orgauth.plugin;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.orgauth.spi.ScopeResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 部署防呆：目录不存在必须是 WARN（不能静默），且平台仍能正常启动；
 * 解析后的绝对路径与来源（配置/默认）必须出现在日志里，现场排障只看日志就能定位。
 */
class PluginDirectoryLoggingTest {

    @TempDir
    Path tempDir;

    @Test
    void missingPluginDirectoryLogsWarnAndPlatformStillStarts() {
        Path missing = tempDir.resolve("missing-plugins");
        ListAppender<ILoggingEvent> appender = attach(PluginManager.class);

        try (AnnotationConfigApplicationContext context = contextFor(missing, true)) {
            // 平台照常启动：容器 active、SPI 回落内置默认实现
            assertThat(context.isActive()).isTrue();
            assertThat(context.getBean(Collector.class).scopeResolvers()).isEmpty();
            assertThat(context.getBean(PluginManager.class).loaded()).isEmpty();
            assertThat(appender.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage())
                        .contains("插件目录不存在")
                        .contains("orgauth.plugins.dir")
                        .contains("绝对路径");
            });
        } finally {
            detach(PluginManager.class, appender);
        }
    }

    @Test
    void configuredAbsoluteDirectoryIsLoggedWithResolvedPathAndSource() throws Exception {
        Path root = tempDir.resolve("plugins");
        Files.createDirectories(root);
        ListAppender<ILoggingEvent> appender = attach(PluginBeanRegistrar.class);

        try (AnnotationConfigApplicationContext context = contextFor(root, true)) {
            assertThat(context.isActive()).isTrue();
            assertThat(registrarInfoMessages(appender))
                    .anySatisfy(message -> assertThat(message)
                            .contains("插件目录解析为")
                            .contains(root.toAbsolutePath().normalize().toString())
                            .contains("来源：配置 orgauth.plugins.dir="));
        } finally {
            detach(PluginBeanRegistrar.class, appender);
        }
    }

    @Test
    void unconfiguredDirectoryLogsDefaultSourceInsteadOfPretendingItIsConfigured() {
        ListAppender<ILoggingEvent> appender = attach(PluginBeanRegistrar.class);

        try (AnnotationConfigApplicationContext context = contextFor(null, false)) {
            assertThat(context.isActive()).isTrue();
            assertThat(registrarInfoMessages(appender))
                    .anySatisfy(message -> assertThat(message)
                            .contains("插件目录解析为")
                            .contains("来源：默认值 ./plugins"));
        } finally {
            detach(PluginBeanRegistrar.class, appender);
        }
    }

    private static List<String> registrarInfoMessages(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.INFO)
                .map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.toList());
    }

    private static AnnotationConfigApplicationContext contextFor(Path pluginsRoot, boolean withProperty) {
        StandardEnvironment environment = new StandardEnvironment();
        if (withProperty) {
            environment.getPropertySources().addFirst(new MapPropertySource("test-plugins",
                    Map.of(PluginBeanRegistrar.PLUGINS_DIR_PROPERTY, pluginsRoot.toString())));
        }

        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.setEnvironment(environment);
        context.registerBean(PluginBeanRegistrar.class,
                () -> new PluginBeanRegistrar(environment));
        context.register(CollectorConfiguration.class);
        context.refresh();
        return context;
    }

    private static ListAppender<ILoggingEvent> attach(Class<?> type) {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(type)).addAppender(appender);
        return appender;
    }

    private static void detach(Class<?> type, ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(type)).detachAppender(appender);
        appender.stop();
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
