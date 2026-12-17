package com.orgauth.plugin;

import com.example.host.HostOnlyHelper;
import com.example.isv.hidden.HiddenHelper;
import com.example.isv.hidden.HiddenPluginResolver;
import com.example.isv.probe.ProbeScopeResolver;
import com.example.orgauth.plugin.bad.ControllerScopeResolver;
import com.example.orgauth.plugin.bad.DdlScopeResolver;
import com.example.orgauth.plugin.bad.FailingScopeResolver;
import com.example.orgauth.plugin.bad.InfraScopeResolver;
import com.example.orgauth.plugin.good.GoodScopeResolver;
import com.example.orgauth.plugin.good.SecondScopeResolver;
import com.orgauth.spi.ScopeResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PluginManagerTest {

    @TempDir
    Path tempDir;

    @Test
    void loadsValidPluginAndExposesSpiImplementation() throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "good",
                PluginJarFixture.manifest("good", "1.0.0", "1.0", true,
                        GoodScopeResolver.class.getName()),
                GoodScopeResolver.class);

        try (PluginManager manager = PluginManager.load(root)) {
            assertThat(manager.loaded()).hasSize(1);
            assertThat(manager.results().get(0).status()).isEqualTo(PluginLoadResult.Status.LOADED);
            assertThat(manager.extensions()).singleElement()
                    .isInstanceOf(ScopeResolver.class)
                    .satisfies(extension -> assertThat(extension.getClass().getName())
                            .isEqualTo(GoodScopeResolver.class.getName()));
            assertThat(manager.elapsedMs()).isGreaterThanOrEqualTo(0);
        }
    }

    @Test
    void discoversImplementationsThroughServiceLoaderWhenManifestHasNoImplementations()
            throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "service-loader",
                PluginJarFixture.manifest("service-loader", "1.0.0", "1.0", true),
                Map.of(ScopeResolver.class.getName(), SecondScopeResolver.class.getName()),
                SecondScopeResolver.class);

        try (PluginManager manager = PluginManager.load(root)) {
            assertThat(manager.loaded()).hasSize(1);
            assertThat(manager.extensions()).singleElement()
                    .satisfies(extension -> assertThat(extension.getClass().getName())
                            .isEqualTo(SecondScopeResolver.class.getName()));
        }
    }

    @Test
    void rejectsPluginWhenSpiContractMajorDiffers() throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "future",
                PluginJarFixture.manifest("future", "2.0.0", "2.0", true,
                        GoodScopeResolver.class.getName()),
                GoodScopeResolver.class);

        try (PluginManager manager = PluginManager.load(root)) {
            assertThat(manager.loaded()).isEmpty();
            PluginLoadResult result = manager.results().get(0);
            assertThat(result.status()).isEqualTo(PluginLoadResult.Status.REJECTED);
            assertThat(result.reason()).contains("CONTRACT_MISMATCH")
                    .contains("2.0").contains(PlatformContract.version());
        }
    }

    @Test
    void acceptsSameMajorDifferentMinorContract() throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "minor-ok",
                PluginJarFixture.manifest("minor-ok", "1.0.0", "1.9", true,
                        GoodScopeResolver.class.getName()),
                GoodScopeResolver.class);

        try (PluginManager manager = PluginManager.load(root)) {
            assertThat(manager.loaded()).hasSize(1);
        }
    }

    @Test
    void skipsBadManifestWithoutThrowing() throws IOException {
        Path root = tempDir.resolve("plugins");
        Path dir = root.resolve("broken");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), "{ this is not json", StandardCharsets.UTF_8);

        try (PluginManager manager = PluginManager.load(root)) {
            assertThat(manager.loaded()).isEmpty();
            PluginLoadResult result = manager.results().get(0);
            assertThat(result.status()).isEqualTo(PluginLoadResult.Status.REJECTED);
            assertThat(result.reason()).contains("MANIFEST_INVALID");
        }
    }

    @Test
    void rejectsMissingManifestAndMissingJar() throws IOException {
        Path root = tempDir.resolve("plugins");
        Files.createDirectories(root.resolve("no-manifest"));
        Path noJar = root.resolve("no-jar");
        Files.createDirectories(noJar);
        Files.writeString(noJar.resolve("manifest.json"),
                PluginJarFixture.manifest("no-jar", "1.0.0", "1.0", true,
                        GoodScopeResolver.class.getName()), StandardCharsets.UTF_8);

        try (PluginManager manager = PluginManager.load(root)) {
            assertThat(manager.loaded()).isEmpty();
            assertThat(manager.results()).extracting(PluginLoadResult::reason)
                    .anyMatch(reason -> reason.contains("MANIFEST_MISSING"))
                    .anyMatch(reason -> reason.contains("JAR_MISSING"));
        }
    }

    @Test
    void disabledPluginIsSkippedNotRejected() throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "disabled",
                PluginJarFixture.manifest("disabled", "1.0.0", "1.0", false,
                        GoodScopeResolver.class.getName()),
                GoodScopeResolver.class);

        try (PluginManager manager = PluginManager.load(root)) {
            assertThat(manager.loaded()).isEmpty();
            PluginLoadResult result = manager.results().get(0);
            assertThat(result.status()).isEqualTo(PluginLoadResult.Status.SKIPPED);
            assertThat(result.reason()).contains("manifest.enabled=false");
        }
    }

    @Test
    void pluginThrowingInConstructorDoesNotBlockOtherPluginsOrCaller() throws IOException {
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
            try (PluginManager manager = PluginManager.load(root)) {
                assertThat(manager.loaded()).hasSize(1);
                assertThat(manager.loaded().get(0).pluginId()).isEqualTo("good");
                assertThat(manager.results()).filteredOn(
                                result -> result.status() == PluginLoadResult.Status.REJECTED)
                        .singleElement()
                        .satisfies(result -> assertThat(result.reason())
                                .contains("INSTANTIATION_ERROR").contains("demo plugin boom"));
            }
        }).doesNotThrowAnyException();
    }

    @Test
    void rejectsControllerAnnotationBeforeClassLoading() throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "controller",
                PluginJarFixture.manifest("controller", "1.0.0", "1.0", true,
                        ControllerScopeResolver.class.getName()),
                ControllerScopeResolver.class);

        try (PluginManager manager = PluginManager.load(root)) {
            assertThat(manager.loaded()).isEmpty();
            assertThat(manager.results().get(0).reason())
                    .contains("FORBIDDEN_CONTENT").contains("RestController");
        }
    }

    @Test
    void rejectsDdlInPlugin() throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "ddl",
                PluginJarFixture.manifest("ddl", "1.0.0", "1.0", true,
                        DdlScopeResolver.class.getName()),
                DdlScopeResolver.class);

        try (PluginManager manager = PluginManager.load(root)) {
            assertThat(manager.loaded()).isEmpty();
            assertThat(manager.results().get(0).reason())
                    .contains("FORBIDDEN_CONTENT").contains("DDL");
        }
    }

    @Test
    void rejectsPluginDependingOnInfraPackage() throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "infra",
                PluginJarFixture.manifest("infra", "1.0.0", "1.0", true,
                        InfraScopeResolver.class.getName()),
                InfraScopeResolver.class);

        try (PluginManager manager = PluginManager.load(root)) {
            assertThat(manager.loaded()).isEmpty();
            assertThat(manager.results().get(0).reason())
                    .contains("FORBIDDEN_CONTENT").contains("infra");
        }
    }

    @Test
    void pluginsCannotSeeEachOthersClasses() throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "a",
                PluginJarFixture.manifest("a", "1.0.0", "1.0", true,
                        ProbeScopeResolver.class.getName()),
                ProbeScopeResolver.class);
        PluginJarFixture.createPlugin(root, "b",
                PluginJarFixture.manifest("b", "1.0.0", "1.0", true,
                        HiddenPluginResolver.class.getName()),
                HiddenPluginResolver.class, HiddenHelper.class);

        try (PluginManager manager = PluginManager.load(root)) {
            assertThat(manager.loaded()).hasSize(2);
            PluginClassLoader loaderA = loaderOf(manager, "a");
            PluginClassLoader loaderB = loaderOf(manager, "b");

            // A 能加载自己的实现
            assertThat(loadClass(loaderA, ProbeScopeResolver.class.getName())).isNotNull();
            // A 看不到 B 的 jar 里的类
            assertThatThrownBy(() -> loaderA.loadClass(HiddenHelper.class.getName()))
                    .isInstanceOf(ClassNotFoundException.class);
            // B 能看到自己的类
            assertThat(loadClass(loaderB, HiddenHelper.class.getName())).isNotNull();
        }
    }

    @Test
    void parentDelegationIsWhitelistOnly() throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "a",
                PluginJarFixture.manifest("a", "1.0.0", "1.0", true,
                        ProbeScopeResolver.class.getName()),
                ProbeScopeResolver.class);

        try (PluginManager manager = PluginManager.load(root)) {
            PluginClassLoader loader = loaderOf(manager, "a");
            // 契约与 JDK 必须由父加载器提供：插件与平台看到同一个 Class 对象
            assertThat(loadClass(loader, ScopeResolver.class.getName())).isSameAs(ScopeResolver.class);
            assertThat(loadClass(loader, String.class.getName())).isSameAs(String.class);
            // 平台 classpath 上的普通类不自动暴露
            assertThatThrownBy(() -> loader.loadClass(HostOnlyHelper.class.getName()))
                    .isInstanceOf(ClassNotFoundException.class);
            // 平台内部包（authz/core/...）即使父加载器里有也不可见
            assertThatThrownBy(() -> loader.loadClass("com.orgauth.authz.domain.NotVisible"))
                    .isInstanceOf(ClassNotFoundException.class);
        }
    }

    @Test
    void duplicatePluginIdIsRejectedWithoutAffectingFirst() throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "first",
                PluginJarFixture.manifest("same-id", "1.0.0", "1.0", true,
                        GoodScopeResolver.class.getName()),
                GoodScopeResolver.class);
        PluginJarFixture.createPlugin(root, "second",
                PluginJarFixture.manifest("same-id", "1.1.0", "1.0", true,
                        SecondScopeResolver.class.getName()),
                SecondScopeResolver.class);

        try (PluginManager manager = PluginManager.load(root)) {
            assertThat(manager.loaded()).hasSize(1);
            assertThat(manager.results()).filteredOn(
                            result -> result.status() == PluginLoadResult.Status.REJECTED)
                    .singleElement()
                    .satisfies(result -> assertThat(result.reason()).contains("DUPLICATE_ID"));
        }
    }

    @Test
    void duplicateImplementationIdAcrossPluginsIsRejected() throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "one",
                PluginJarFixture.manifest("one", "1.0.0", "1.0", true,
                        GoodScopeResolver.class.getName()),
                GoodScopeResolver.class);
        PluginJarFixture.createPlugin(root, "two",
                PluginJarFixture.manifest("two", "1.0.0", "1.0", true,
                        GoodScopeResolver.class.getName()),
                GoodScopeResolver.class);

        try (PluginManager manager = PluginManager.load(root)) {
            assertThat(manager.loaded()).hasSize(1);
            assertThat(manager.results()).filteredOn(
                            result -> result.status() == PluginLoadResult.Status.REJECTED)
                    .singleElement()
                    .satisfies(result -> assertThat(result.reason())
                            .contains("DUPLICATE_IMPLEMENTATION"));
        }
    }

    @Test
    void exposesBrandingOnlyFromLoadedPlugins() throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "branded",
                """
                {
                  "id": "branded",
                  "version": "1.0.0",
                  "spiContract": "1.0",
                  "vendor": "ISV",
                  "branding": {
                    "product_name": "ISV 皮肤",
                    "theme_primary": "#0f766e",
                    "unknown_key": "ignored"
                  },
                  "implementations": ["%s"]
                }
                """.formatted(GoodScopeResolver.class.getName()),
                GoodScopeResolver.class);
        // 契约不匹配 → 拒载；它的 branding 绝不能生效
        PluginJarFixture.createPlugin(root, "rejected",
                """
                {
                  "id": "rejected",
                  "version": "1.0.0",
                  "spiContract": "2.0",
                  "branding": { "product_name": "坏插件皮肤" },
                  "implementations": ["%s"]
                }
                """.formatted(SecondScopeResolver.class.getName()),
                SecondScopeResolver.class);

        try (PluginManager manager = PluginManager.load(root)) {
            assertThat(manager.loaded()).hasSize(1);
            assertThat(manager.branding())
                    .containsEntry("product_name", "ISV 皮肤")
                    .containsEntry("theme_primary", "#0f766e")
                    .doesNotContainKey("unknown_key")
                    .doesNotContainEntry("product_name", "坏插件皮肤");
            assertThat(manager.loaded().get(0).manifest()).isNotNull();
            assertThat(manager.results()).filteredOn(
                            result -> result.status() == PluginLoadResult.Status.REJECTED)
                    .singleElement()
                    .satisfies(result -> assertThat(result.manifest()).isNull());
        }
    }

    @Test
    void invalidBrandingValueRejectsTheManifest() throws IOException {
        Path root = tempDir.resolve("plugins");
        PluginJarFixture.createPlugin(root, "bad-branding",
                """
                {
                  "id": "bad-branding",
                  "version": "1.0.0",
                  "spiContract": "1.0",
                  "branding": { "product_name": 42 },
                  "implementations": ["%s"]
                }
                """.formatted(GoodScopeResolver.class.getName()),
                GoodScopeResolver.class);

        try (PluginManager manager = PluginManager.load(root)) {
            assertThat(manager.loaded()).isEmpty();
            PluginLoadResult result = manager.results().get(0);
            assertThat(result.status()).isEqualTo(PluginLoadResult.Status.REJECTED);
            assertThat(result.reason()).contains("branding.product_name");
            assertThat(manager.branding()).isEmpty();
        }
    }

    @Test
    void missingPluginDirectoryLoadsNothingAndDoesNotThrow() {
        Path missing = tempDir.resolve("does-not-exist");
        assertThatCode(() -> {
            try (PluginManager manager = PluginManager.load(missing)) {
                assertThat(manager.loaded()).isEmpty();
                assertThat(manager.results()).isEmpty();
            }
        }).doesNotThrowAnyException();
    }

    private static Class<?> loadClass(PluginClassLoader loader, String className) {
        try {
            return loader.loadClass(className);
        } catch (ClassNotFoundException e) {
            throw new AssertionError("预期可加载但失败：" + className, e);
        }
    }

    private static PluginClassLoader loaderOf(PluginManager manager, String pluginId) {
        return manager.loaded().stream()
                .filter(result -> result.pluginId().equals(pluginId))
                .findFirst()
                .map(PluginLoadResult::classLoader)
                .orElseThrow();
    }
}
