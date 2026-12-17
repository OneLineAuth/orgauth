package com.orgauth.plugin;

import java.net.URI;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;

/**
 * 插件目录解析：<b>相对路径一律相对“jar 所在目录”</b>，而不是进程工作目录。
 *
 * <p><b>为什么必须这样做</b>：{@code Path.of("./plugins")} 是按 {@code user.dir} 解析的。
 * ISV 从 {@code /opt/orgauth/bin} 启动、插件放在 {@code /opt/orgauth/plugins} 时，
 * 旧实现会去找 {@code /opt/orgauth/bin/plugins}，然后 INFO 一句“跳过加载”就静默失效。
 * 改为以 jar 所在目录为基准后，路径只由部署布局决定，与“从哪个目录敲的 java -jar”无关。</p>
 *
 * <p>开发态（classpath 是 {@code target/classes} 目录，不是 jar）没有稳定的“jar 目录”，
 * 回落到 {@code user.dir}，保持本地开发的既有习惯；此时日志会打印基准是“进程工作目录”。</p>
 *
 * <p>绝对路径原样使用（只做 normalize），不会拼接任何基准目录。</p>
 */
public final class PluginsDirResolver {

    public static final String PROPERTY = "orgauth.plugins.dir";
    public static final String DEFAULT_PLUGINS_DIR = "./plugins";

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(PluginsDirResolver.class);

    private PluginsDirResolver() {
    }

    /** 解析基准：jar 所在目录，或开发态的进程工作目录。 */
    public record Base(Path directory, boolean jarDirectory) {

        public String label() {
            return jarDirectory ? "jar 所在目录" : "进程工作目录";
        }
    }

    /**
     * 一次解析结果。
     *
     * @param directory       解析后的绝对路径（已 normalize）
     * @param effectiveValue  实际参与解析的配置值
     * @param fromDefault     是否来自默认值（未配置，或配置值就是默认值）
     * @param base            解析基准
     */
    public record Resolution(Path directory, String effectiveValue, boolean fromDefault, Base base) {

        public boolean exists() {
            return Files.isDirectory(directory);
        }

        /** 日志用来源说明：明确是“配置”还是“默认值”。 */
        public String sourceLabel() {
            return fromDefault ? "默认值 " + DEFAULT_PLUGINS_DIR
                    : "配置 " + PROPERTY + "=" + effectiveValue;
        }
    }

    /** 按当前运行形态（jar / classpath 目录）推导解析基准。 */
    public static Base applicationBase() {
        Path userDir = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        String location = codeSourceLocation();

        // 只有 file: 形式（普通 jar / classpath 目录）才直接映射成本地路径；
        // Spring Boot 的 jar:nested: 代码源交给 outerArchive 处理，绝不按本地路径解释。
        Path locationPath = location != null && location.startsWith("file:")
                ? toPath(location) : null;
        Path outerJar = outerArchive(location);
        Path classpathJar = firstClasspathJar();
        log.debug("[plugins] 基准候选：codeSource={}，locationPath={}，outerJar={}，classpathJar={}",
                location, locationPath, outerJar, classpathJar);
        if (locationPath != null) {
            if (Files.isDirectory(locationPath)) {
                return new Base(userDir, false);
            }
            if (Files.isRegularFile(locationPath) && locationPath.getParent() != null) {
                return new Base(locationPath.getParent().toAbsolutePath().normalize(), true);
            }
        }

        // 2) Spring Boot fat jar：本模块的代码源是 BOOT-INF/lib 里的嵌套 jar，
        //    location 形如 jar:nested:/opt/app.jar/!BOOT-INF/lib/xxx.jar!/，要取最外层应用 jar。
        if (outerJar != null && Files.isRegularFile(outerJar)) {
            return new Base(outerJar.getParent().toAbsolutePath().normalize(), true);
        }

        // 3) 兜底：-jar 启动时 java.class.path 就是应用 jar 本身。
        if (classpathJar != null) {
            return new Base(classpathJar.getParent().toAbsolutePath().normalize(), true);
        }
        return new Base(userDir, false);
    }

    /**
     * 纯解析逻辑（可注入基准，便于测试）。
     *
     * @param configuredValue 原始配置值，null/空白表示未配置
     * @param base            解析基准
     * @throws java.nio.file.InvalidPathException 配置值不是合法路径
     */
    public static Resolution resolve(String configuredValue, Base base) {
        String value = configuredValue == null ? "" : configuredValue.trim();
        boolean fromDefault = value.isEmpty() || DEFAULT_PLUGINS_DIR.equals(value);
        String effective = value.isEmpty() ? DEFAULT_PLUGINS_DIR : value;
        Path configured = Path.of(effective);
        Path absolute = configured.isAbsolute()
                ? configured.normalize()
                : base.directory().resolve(configured).toAbsolutePath().normalize();
        return new Resolution(absolute, effective, fromDefault, base);
    }

    private static String codeSourceLocation() {
        try {
            ProtectionDomain domain = PluginsDirResolver.class.getProtectionDomain();
            CodeSource source = domain == null ? null : domain.getCodeSource();
            return source == null || source.getLocation() == null
                    ? null : source.getLocation().toExternalForm();
        } catch (SecurityException e) {
            return null;
        }
    }

    /** URL → Path；嵌套 jar（jar:nested:…!/BOOT-INF/…）无法直接映射为文件，返回 null。 */
    private static Path toPath(String location) {
        if (location == null || location.isBlank()) {
            return null;
        }
        try {
            return Path.of(URI.create(location));
        } catch (IllegalArgumentException | FileSystemNotFoundException | SecurityException e) {
            return null;
        }
    }

    /**
     * 从 Spring Boot 嵌套 jar 的 URL 中取出最外层应用 jar。
     *
     * <p>兼容两种形态：{@code jar:nested:/opt/app.jar/!BOOT-INF/lib/x.jar!/}（Boot 3.2+）
     * 与 {@code jar:file:/opt/app.jar!/BOOT-INF/lib/x.jar!/}（旧版）。</p>
     */
    static Path outerArchive(String location) {
        if (location == null || !location.startsWith("jar:")) {
            return null;
        }
        String value = location.substring("jar:".length());
        if (value.startsWith("nested:")) {
            value = value.substring("nested:".length());
        } else if (value.startsWith("file:")) {
            value = value.substring("file:".length());
        }
        int boundary = value.indexOf("/!");
        if (boundary < 0) {
            boundary = value.indexOf("!/");
        }
        if (boundary > 0) {
            value = value.substring(0, boundary);
        }
        if (value.isEmpty()) {
            return null;
        }
        // 统一成带前导斜杠的路径，避免 Windows 盘符被当成 URI 的 opaque 部分。
        String absolute = value.startsWith("/") ? value : "/" + value;
        Path path = toPath("file://" + absolute);
        if (path == null) {
            path = toPath("file:" + absolute);
        }
        return path == null ? null : path.toAbsolutePath().normalize();
    }

    private static Path firstClasspathJar() {
        String classpath = System.getProperty("java.class.path", "");
        for (String entry : classpath.split(java.io.File.pathSeparator)) {
            if (entry.isEmpty() || !entry.endsWith(".jar")) {
                continue;
            }
            Path path = Path.of(entry).toAbsolutePath().normalize();
            if (Files.isRegularFile(path)) {
                return path;
            }
        }
        return null;
    }
}
