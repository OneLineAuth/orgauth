package com.orgauth.plugin;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.List;
import java.util.Set;

/**
 * 单个插件包的独立 ClassLoader。
 *
 * <h2>父委托白名单（不是"黑名单尽量挡"）</h2>
 * <p>只有下列名字交给父加载器，其余一律从插件 jar 里找；找不到就是
 * {@link ClassNotFoundException}，<b>不会</b>回落到平台的同包类：</p>
 * <ul>
 *   <li>JDK：{@code java.} / {@code javax.} / {@code jdk.} / {@code sun.} / {@code com.sun.}；</li>
 *   <li>契约：{@code com.orgauth.spi.} 与 {@code com.orgauth.contract.}；</li>
 *   <li>最小 Spring/日志：{@code org.slf4j.}、{@code org.springframework.core.annotation.}
 *       （{@code @Order} 需要），以及精确的 {@code Ordered}/{@code PriorityOrdered}。</li>
 * </ul>
 *
 * <p><b>插件之间默认不可见</b>：每个插件一个 loader，父 loader 是应用 loader，而应用 loader
 * 看不到 plugins/ 下的 jar——插件 A 的类不会出现在插件 B 的 classpath 里。</p>
 *
 * <p><b>资源也隔离</b>：{@code getResource} 只查自己的 jar（子优先且不回落父），
 * 防止插件通过 {@code getResourceAsStream("application.yml")} 读到平台配置。</p>
 */
public final class PluginClassLoader extends URLClassLoader {

    private static final List<String> PARENT_PREFIXES = List.of(
            "java.",
            "javax.",
            "jdk.",
            "sun.",
            "com.sun.",
            "com.orgauth.spi.",
            "com.orgauth.contract.",
            "org.slf4j.",
            // Spring 的 @Order 注解必须由父加载器提供，否则 OrderUtils 读不到插件的排序意图
            "org.springframework.core.annotation.");

    private static final Set<String> PARENT_CLASSES = Set.of(
            "org.springframework.core.Ordered",
            "org.springframework.core.PriorityOrdered");

    /**
     * 平台内部包：即使插件 jar 里夹带了同名类，也不允许定义（防止影子类）。
     * {@code spi} / {@code contract} 已在上面的父委托白名单里，不在此列。
     */
    private static final List<String> FORBIDDEN_DEFINITION_PREFIXES = List.of(
            "com.orgauth.authz.",
            "com.orgauth.core.",
            "com.orgauth.org.",
            "com.orgauth.assign.",
            "com.orgauth.common.",
            "com.orgauth.plugin.");

    private final String pluginId;

    public PluginClassLoader(String pluginId, Path jar, ClassLoader parent) throws IOException {
        super("orgauth-plugin-" + pluginId, new URL[]{jar.toUri().toURL()}, parent);
        this.pluginId = pluginId;
    }

    public String pluginId() {
        return pluginId;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                if (isParentDelegated(name)) {
                    loaded = getParent().loadClass(name);
                } else {
                    rejectPlatformShadow(name);
                    loaded = findClass(name);
                }
            }
            if (resolve) {
                resolveClass(loaded);
            }
            return loaded;
        }
    }

    /** 只查自己的 jar，不回落父加载器：插件资源与平台资源同样隔离。 */
    @Override
    public URL getResource(String name) {
        return findResource(name);
    }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        return findResources(name);
    }

    private static boolean isParentDelegated(String name) {
        if (PARENT_CLASSES.contains(name)) {
            return true;
        }
        for (String prefix : PARENT_PREFIXES) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static void rejectPlatformShadow(String name) throws ClassNotFoundException {
        for (String prefix : FORBIDDEN_DEFINITION_PREFIXES) {
            if (name.startsWith(prefix)) {
                throw new ClassNotFoundException(
                        "插件（" + name + "）不得加载平台内部类：父委托白名单只有 spi/contract/JDK/最小 Spring");
            }
        }
    }
}
