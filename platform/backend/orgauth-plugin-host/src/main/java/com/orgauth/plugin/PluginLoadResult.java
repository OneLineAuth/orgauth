package com.orgauth.plugin;

import com.orgauth.spi.SpiExtension;

import java.nio.file.Path;
import java.util.List;

/**
 * 一个插件目录的加载结果。
 *
 * <p>三种状态必须分开：{@link Status#LOADED 已加载}、{@link Status#SKIPPED 按配置跳过}、
 * {@link Status#REJECTED 拒载}。只有 LOADED 的 extensions 会注册进 Spring；
 * 任何失败都不会把"半个插件"的类留在容器里。</p>
 *
 * <p>{@code manifest} 在成功解析后才有值：白标（P2）只允许读<b>已加载</b>插件的
 * manifest，被拒载的插件不能通过白标留下痕迹。拒载/跳过时该字段为 {@code null}。</p>
 */
public record PluginLoadResult(
        Path directory,
        String pluginId,
        String version,
        Status status,
        String reason,
        long elapsedMs,
        List<SpiExtension> extensions,
        PluginClassLoader classLoader,
        PluginManifest manifest
) {

    public enum Status {
        LOADED,
        SKIPPED,
        REJECTED
    }

    public PluginLoadResult {
        extensions = extensions == null ? List.of() : List.copyOf(extensions);
    }

    public boolean loaded() {
        return status == Status.LOADED;
    }
}
