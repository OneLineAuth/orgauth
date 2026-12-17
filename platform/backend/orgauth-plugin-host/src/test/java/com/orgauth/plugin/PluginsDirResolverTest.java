package com.orgauth.plugin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 插件目录解析规则：相对路径相对 jar 所在目录（开发态回落进程工作目录），
 * 绝对路径原样使用。这是 ISV 部署“插件静默失效”的根因修复点。
 */
class PluginsDirResolverTest {

    @TempDir
    Path tempDir;

    @Test
    void relativePathResolvesAgainstJarDirectory() {
        Path jarDir = tempDir.resolve("opt/orgauth/bin");
        PluginsDirResolver.Base base = new PluginsDirResolver.Base(jarDir, true);

        PluginsDirResolver.Resolution resolution = PluginsDirResolver.resolve("./plugins", base);

        assertThat(resolution.directory()).isEqualTo(jarDir.resolve("plugins").toAbsolutePath().normalize());
        assertThat(resolution.base().jarDirectory()).isTrue();
        assertThat(resolution.base().label()).isEqualTo("jar 所在目录");
        // 关键：解析结果绝不能等于进程工作目录下的 plugins（旧实现就是在这里静默失效）
        assertThat(resolution.directory())
                .isNotEqualTo(Path.of(System.getProperty("user.dir")).resolve("plugins").toAbsolutePath().normalize());
    }

    @Test
    void relativePathResolvesAgainstWorkingDirectoryWhenClasspathIsDirectory() {
        Path workingDir = tempDir.resolve("dev-workdir");
        PluginsDirResolver.Base base = new PluginsDirResolver.Base(workingDir, false);

        PluginsDirResolver.Resolution resolution = PluginsDirResolver.resolve("plugins", base);

        assertThat(resolution.directory()).isEqualTo(workingDir.resolve("plugins").toAbsolutePath().normalize());
        assertThat(resolution.base().jarDirectory()).isFalse();
        assertThat(resolution.base().label()).isEqualTo("进程工作目录");
    }

    @Test
    void absolutePathIsUsedAsIs() throws Exception {
        Path absolute = tempDir.resolve("srv/opt/orgauth/plugins").toAbsolutePath();
        Files.createDirectories(absolute);
        PluginsDirResolver.Base unrelatedBase =
                new PluginsDirResolver.Base(tempDir.resolve("somewhere/else"), true);

        PluginsDirResolver.Resolution resolution =
                PluginsDirResolver.resolve(absolute.toString(), unrelatedBase);

        assertThat(resolution.directory()).isEqualTo(absolute.normalize());
        assertThat(resolution.sourceLabel()).contains("配置 orgauth.plugins.dir=");
        assertThat(resolution.fromDefault()).isFalse();
        assertThat(resolution.exists()).isTrue();
    }

    @Test
    void blankOrMissingConfigurationFallsBackToDefault() {
        Path jarDir = tempDir.resolve("app");
        PluginsDirResolver.Base base = new PluginsDirResolver.Base(jarDir, true);

        PluginsDirResolver.Resolution missing = PluginsDirResolver.resolve(null, base);
        PluginsDirResolver.Resolution blank = PluginsDirResolver.resolve("  ", base);
        PluginsDirResolver.Resolution explicitDefault = PluginsDirResolver.resolve("./plugins", base);

        assertThat(missing.fromDefault()).isTrue();
        assertThat(missing.sourceLabel()).isEqualTo("默认值 ./plugins");
        assertThat(missing.directory()).isEqualTo(jarDir.resolve("plugins").toAbsolutePath().normalize());
        assertThat(blank.fromDefault()).isTrue();
        assertThat(explicitDefault.fromDefault()).isTrue();
    }

    @Test
    void dotSegmentsAreNormalizedInsideResolvedPath() {
        Path jarDir = tempDir.resolve("opt/orgauth/bin");
        PluginsDirResolver.Base base = new PluginsDirResolver.Base(jarDir, true);

        PluginsDirResolver.Resolution resolution = PluginsDirResolver.resolve("../plugins", base);

        assertThat(resolution.directory())
                .isEqualTo(tempDir.resolve("opt/orgauth/plugins").toAbsolutePath().normalize());
    }

    @Test
    void nestedSpringBootJarUrlResolvesToOuterApplicationJarDirectory() throws Exception {
        // Spring Boot fat jar 里本模块的代码源是 BOOT-INF/lib 下的嵌套 jar，
        // 解析基准必须是“最外层应用 jar 所在目录”，不能回落到启动目录。
        Path appJar = tempDir.resolve("opt/orgauth/bin/orgauth-authz-1.0.0-SNAPSHOT.jar");
        Files.createDirectories(appJar.getParent());
        Files.writeString(appJar, "placeholder");

        String nestedUrl = "jar:nested:" + appJar.toAbsolutePath().toString().replace('\\', '/')
                + "/!BOOT-INF/lib/orgauth-plugin-host-1.0.0-SNAPSHOT.jar!/";
        String legacyUrl = "jar:file:" + appJar.toAbsolutePath().toString().replace('\\', '/')
                + "!/BOOT-INF/lib/orgauth-plugin-host-1.0.0-SNAPSHOT.jar!/";

        assertThat(PluginsDirResolver.outerArchive(nestedUrl))
                .isEqualTo(appJar.toAbsolutePath().normalize());
        assertThat(PluginsDirResolver.outerArchive(legacyUrl))
                .isEqualTo(appJar.toAbsolutePath().normalize());
    }
}
