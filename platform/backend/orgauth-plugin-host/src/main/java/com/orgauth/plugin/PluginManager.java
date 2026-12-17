package com.orgauth.plugin;

import com.orgauth.spi.SpiExtension;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 插件加载器：扫描目录 → 校验 manifest → 版本校验 → 禁止项扫描 → 类加载 → 实例化。
 *
 * <h2>失败隔离</h2>
 * <p>每个插件目录单独 try/catch：缺 manifest、坏 JSON、契约不匹配、类加载炸、构造器抛异常，
 * 都只产生一条 {@link PluginLoadResult.Status#REJECTED} 记录，<b>不会</b>把异常抛给
 * Spring 启动流程。平台照常启动，SPI 回落内置默认实现（G9）。</p>
 *
 * <h2>顺序</h2>
 * <p>先校验后加载：manifest/版本/禁止项全部通过才 new {@link PluginClassLoader}。
 * 这样"契约不匹配"的插件连静态初始化都不会执行——不允许半加载。</p>
 */
public final class PluginManager implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PluginManager.class);

    private final Path directory;
    private final List<PluginLoadResult> results;
    private final long elapsedMs;

    private PluginManager(Path directory, List<PluginLoadResult> results, long elapsedMs) {
        this.directory = directory;
        this.results = List.copyOf(results);
        this.elapsedMs = elapsedMs;
    }

    /** 用应用 ClassLoader 作为插件父加载器。 */
    public static PluginManager load(Path directory) {
        return load(directory, PluginManager.class.getClassLoader());
    }

    /**
     * @param directory 插件根目录，其下每个子目录是一个插件
     * @param parent    父加载器；生产是应用 ClassLoader
     */
    public static PluginManager load(Path directory, ClassLoader parent) {
        long startedAt = System.nanoTime();
        Path root = directory.toAbsolutePath().normalize();
        log.info("[plugins] 扫描插件目录：{}", root);

        List<PluginLoadResult> results = new ArrayList<>();
        if (!Files.isDirectory(root)) {
            long elapsed = elapsedMs(startedAt);
            // 必须是 WARN 而不是 INFO：目录配错时插件会静默不生效，ISV 现场很难发现。
            // 提示要能直接照做：给绝对路径，而不是让人猜“相对谁”。
            log.warn("[plugins] 插件目录不存在或不是目录：{}；已跳过插件加载，SPI 使用内置默认实现。"
                            + "若期望加载插件，请把 {} 设置为绝对路径（如 Linux 的 /opt/orgauth/plugins），"
                            + "目录下每个子目录放 plugin.jar + manifest.json；平台会照常启动。耗时 {}ms",
                    root, PluginsDirResolver.PROPERTY, elapsed);
            return new PluginManager(root, results, elapsed);
        }

        List<Path> pluginDirs;
        try (Stream<Path> stream = Files.list(root)) {
            pluginDirs = stream
                    .filter(Files::isDirectory)
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            long elapsed = elapsedMs(startedAt);
            log.warn("[plugins] 无法列出插件目录 {}：{}（平台继续启动，SPI 使用内置默认实现）",
                    root, e.getMessage());
            return new PluginManager(root, results, elapsed);
        }

        // 同一目录下 id / implementationId 必须唯一：否则"哪个实现生效"会依赖目录遍历顺序。
        Set<String> loadedIds = new HashSet<>();
        Set<String> loadedImplementationIds = new HashSet<>();
        for (Path pluginDir : pluginDirs) {
            results.add(loadOne(pluginDir, parent, loadedIds, loadedImplementationIds));
        }

        long elapsed = elapsedMs(startedAt);
        long loaded = results.stream().filter(PluginLoadResult::loaded).count();
        long skipped = results.stream()
                .filter(result -> result.status() == PluginLoadResult.Status.SKIPPED).count();
        long rejected = results.stream()
                .filter(result -> result.status() == PluginLoadResult.Status.REJECTED).count();

        if (loaded == 0) {
            log.info("[plugins] 加载完成：扫描 {} 个，成功 0，跳过 {}，拒载 {}，总耗时 {}ms；"
                            + "SPI 全部回落内置默认实现（行为与无插件一致）",
                    pluginDirs.size(), skipped, rejected, elapsed);
        } else {
            List<String> loadedNames = results.stream()
                    .filter(PluginLoadResult::loaded)
                    .map(result -> result.pluginId() + "@" + result.version())
                    .toList();
            log.info("[plugins] 加载完成：扫描 {} 个，成功 {}，跳过 {}，拒载 {}，总耗时 {}ms；已加载={}",
                    pluginDirs.size(), loaded, skipped, rejected, elapsed, loadedNames);
        }
        return new PluginManager(root, results, elapsed);
    }

    private static PluginLoadResult loadOne(Path pluginDir,
                                            ClassLoader parent,
                                            Set<String> loadedIds,
                                            Set<String> loadedImplementationIds) {
        long startedAt = System.nanoTime();
        String dirName = pluginDir.getFileName().toString();
        PluginClassLoader classLoader = null;
        try {
            PluginManifest manifest = ManifestReader.read(pluginDir.resolve("manifest.json"));
            if (!manifest.enabled()) {
                long elapsed = elapsedMs(startedAt);
                log.info("[plugins] 插件跳过：{}（{}，id={}）", dirName,
                        PluginFailure.DISABLED.label(), manifest.id());
                return new PluginLoadResult(pluginDir, manifest.id(), manifest.version(),
                        PluginLoadResult.Status.SKIPPED, PluginFailure.DISABLED.label(),
                        elapsed, List.of(), null, manifest);
            }

            Path jar = pluginDir.resolve("plugin.jar");
            if (!Files.isRegularFile(jar)) {
                throw new PluginLoadException(PluginFailure.JAR_MISSING,
                        "缺少 " + pluginDir.resolve("plugin.jar"));
            }

            if (!PlatformContract.accepts(manifest.spiContract())) {
                throw new PluginLoadException(PluginFailure.CONTRACT_MISMATCH,
                        "插件 spiContract=" + manifest.spiContract()
                                + "，平台 spiContract=" + PlatformContract.version()
                                + "（只允许主版本相同；拒绝半加载）");
            }

            java.util.Optional<String> violation = PluginContentGuard.violation(jar);
            if (violation.isPresent()) {
                throw new PluginLoadException(PluginFailure.FORBIDDEN_CONTENT, violation.get());
            }

            if (loadedIds.contains(manifest.id())) {
                throw new PluginLoadException(PluginFailure.DUPLICATE_ID,
                        "插件 id 重复：" + manifest.id());
            }

            classLoader = new PluginClassLoader(manifest.id(), jar, parent);
            List<SpiExtension> extensions = instantiate(manifest, classLoader);

            // 先在本插件内查重，再与已加载插件查重；任何重复都整包拒载。
            // 只有整包校验通过后才写进 loadedIds/loadedImplementationIds：
            // 否则一个加载到一半失败的插件会"占住" id，让后面的同名插件无法加载。
            Set<String> localIds = new HashSet<>();
            for (SpiExtension extension : extensions) {
                String implementationId = extension.implementationId();
                if (implementationId == null || implementationId.isBlank()) {
                    throw new PluginLoadException(PluginFailure.CLASS_LOAD_ERROR,
                            "实现 " + extension.getClass().getName() + " 的 implementationId 为空");
                }
                if (!localIds.add(implementationId)) {
                    throw new PluginLoadException(PluginFailure.DUPLICATE_IMPLEMENTATION,
                            "同一插件内 implementationId 重复：" + implementationId);
                }
                if (loadedImplementationIds.contains(implementationId)) {
                    throw new PluginLoadException(PluginFailure.DUPLICATE_IMPLEMENTATION,
                            "implementationId 与已加载插件重复：" + implementationId);
                }
            }
            loadedIds.add(manifest.id());
            loadedImplementationIds.addAll(localIds);

            long elapsed = elapsedMs(startedAt);
            String types = PlatformContract.spiTypeNames().toString();
            for (SpiExtension extension : extensions) {
                Class<? extends SpiExtension> spiType = PlatformContract.spiTypeOf(extension);
                log.info("[plugins] 插件已加载：{} v{}（契约 {}，vendor={}，实现 {} → {}，耗时 {}ms）",
                        manifest.id(), manifest.version(), manifest.spiContract(),
                        manifest.vendor().isBlank() ? "-" : manifest.vendor(),
                        extension.getClass().getName(),
                        spiType == null ? "?" : spiType.getSimpleName(), elapsed);
            }
            log.debug("[plugins] 插件 {} 可注册的扩展点集合：{}", manifest.id(), types);
            return new PluginLoadResult(pluginDir, manifest.id(), manifest.version(),
                    PluginLoadResult.Status.LOADED, "", elapsed, extensions, classLoader, manifest);
        } catch (PluginLoadException e) {
            return rejected(pluginDir, dirName, startedAt, e, classLoader);
        } catch (Throwable t) {
            // 类加载错误 / 静态初始化 Error / 构造器抛出的任意 Throwable：
            // 只拒载当前插件，不能打断平台启动。
            PluginLoadException wrapped = new PluginLoadException(PluginFailure.CLASS_LOAD_ERROR,
                    t.getClass().getSimpleName() + ": " + safeMessage(t), t);
            return rejected(pluginDir, dirName, startedAt, wrapped, classLoader);
        }
    }

    private static PluginLoadResult rejected(Path pluginDir,
                                             String dirName,
                                             long startedAt,
                                             PluginLoadException failure,
                                             PluginClassLoader classLoader) {
        closeQuietly(classLoader);
        long elapsed = elapsedMs(startedAt);
        // manifest 都读不出来时只能拿目录名当标识；能读到 manifest 时用 manifest.id 更好排障。
        log.warn("[plugins] 插件拒载：{}（{}，耗时 {}ms）— {}",
                dirName, failure.failure().label(), elapsed, failure.getMessage());
        return new PluginLoadResult(pluginDir, dirName, "", PluginLoadResult.Status.REJECTED,
                failure.getMessage(), elapsed, List.of(), null, null);
    }

    private static List<SpiExtension> instantiate(PluginManifest manifest,
                                                  PluginClassLoader classLoader)
            throws PluginLoadException {
        List<SpiExtension> extensions = new ArrayList<>();
        if (!manifest.implementations().isEmpty()) {
            Set<String> seen = new LinkedHashSet<>();
            for (String className : manifest.implementations()) {
                if (seen.add(className)) {
                    extensions.add(instantiateOne(className, classLoader));
                }
            }
        } else {
            extensions.addAll(discover(classLoader));
        }
        if (extensions.isEmpty()) {
            throw new PluginLoadException(PluginFailure.NO_IMPLEMENTATION,
                    "manifest.implementations 为空，且 jar 内 META-INF/services 未声明 SPI 实现");
        }
        return extensions;
    }

    private static SpiExtension instantiateOne(String className, PluginClassLoader classLoader)
            throws PluginLoadException {
        Class<?> type;
        try {
            type = Class.forName(className, true, classLoader);
        } catch (ExceptionInInitializerError e) {
            // 静态初始化炸了：归到"初始化异常"，与"类不存在/链接失败"分开排障。
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new PluginLoadException(PluginFailure.INSTANTIATION_ERROR,
                    className + " 静态初始化抛出 " + cause.getClass().getSimpleName()
                            + "：" + safeMessage(cause), cause);
        } catch (ClassNotFoundException | LinkageError e) {
            throw new PluginLoadException(PluginFailure.CLASS_LOAD_ERROR,
                    "找不到或无法链接类 " + className + "：" + safeMessage(e), e);
        }
        if (!SpiExtension.class.isAssignableFrom(type)) {
            throw new PluginLoadException(PluginFailure.CLASS_LOAD_ERROR,
                    className + " 未实现 com.orgauth.spi.SpiExtension");
        }
        if (type.isInterface() || Modifier.isAbstract(type.getModifiers())) {
            throw new PluginLoadException(PluginFailure.CLASS_LOAD_ERROR,
                    className + " 是接口/抽象类，不能实例化");
        }
        Object instance;
        try {
            instance = type.getDeclaredConstructor().newInstance();
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new PluginLoadException(PluginFailure.INSTANTIATION_ERROR,
                    className + " 构造器抛出 " + cause.getClass().getSimpleName()
                            + "：" + safeMessage(cause), cause);
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new PluginLoadException(PluginFailure.INSTANTIATION_ERROR,
                    className + " 实例化失败：" + safeMessage(e), e);
        }
        SpiExtension extension = (SpiExtension) instance;
        if (PlatformContract.spiTypeOf(extension) == null) {
            throw new PluginLoadException(PluginFailure.CLASS_LOAD_ERROR,
                    className + " 不是平台已知的 SPI 扩展点（Scope/Subject/Approver/Condition）");
        }
        return extension;
    }

    private static List<SpiExtension> discover(PluginClassLoader classLoader)
            throws PluginLoadException {
        List<SpiExtension> discovered = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Class<? extends SpiExtension> spiType : PlatformContract.SPI_TYPES) {
            try {
                for (SpiExtension extension : ServiceLoader.load(spiType, classLoader)) {
                    if (seen.add(extension.getClass().getName())) {
                        discovered.add(extension);
                    }
                }
            } catch (ServiceConfigurationError e) {
                throw new PluginLoadException(PluginFailure.CLASS_LOAD_ERROR,
                        "META-INF/services 声明无法加载：" + safeMessage(e), e);
            }
        }
        return discovered;
    }

    /** 空管理器：配置了非法路径时使用，仍然保证平台启动。 */
    static PluginManager empty(Path directory) {
        return new PluginManager(directory, List.of(), 0L);
    }

    public Path directory() {
        return directory;
    }

    public long elapsedMs() {
        return elapsedMs;
    }

    /** 全部结果（含跳过/拒载），按目录名排序。 */
    public List<PluginLoadResult> results() {
        return results;
    }

    public List<PluginLoadResult> loaded() {
        return results.stream().filter(PluginLoadResult::loaded).toList();
    }

    public List<SpiExtension> extensions() {
        List<SpiExtension> all = new ArrayList<>();
        for (PluginLoadResult result : loaded()) {
            all.addAll(result.extensions());
        }
        return List.copyOf(all);
    }

    /**
     * 已加载插件声明的白标（v1.5 P2），key 为 API 字段名（product_name / logo_url / ...）。
     *
     * <p>只合并 {@code LOADED} 的插件：被拒载/跳过的插件连 branding 都不能生效，
     * 否则"坏插件"也能改客户界面。多个插件都有白标时按目录名排序后者覆盖前者，
     * 结果确定、不依赖文件系统返回顺序。</p>
     */
    public Map<String, String> branding() {
        Map<String, String> merged = new LinkedHashMap<>();
        for (PluginLoadResult result : loaded()) {
            if (result.manifest() != null) {
                merged.putAll(result.manifest().branding());
            }
        }
        return Map.copyOf(merged);
    }

    @Override
    public void close() {
        for (PluginLoadResult result : results) {
            closeQuietly(result.classLoader());
        }
    }

    private static void closeQuietly(PluginClassLoader classLoader) {
        if (classLoader == null) {
            return;
        }
        try {
            classLoader.close();
        } catch (IOException ignored) {
            // 关闭失败不影响平台：类已经加载完，最坏是文件句柄晚释放。
        }
    }

    private static long elapsedMs(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }

    private static String safeMessage(Throwable throwable) {
        String message = throwable.getMessage();
        return message == null ? "" : message.length() <= 300 ? message : message.substring(0, 300) + "…";
    }
}
