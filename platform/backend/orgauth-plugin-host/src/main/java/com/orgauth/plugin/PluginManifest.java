package com.orgauth.plugin;

import java.util.List;
import java.util.Map;

/**
 * plugins/&lt;plugin-id&gt;/manifest.json 的只读模型。
 *
 * <p>必填：{@code id} / {@code version} / {@code spiContract}；
 * {@code vendor} / {@code description} / {@code enabled} 可省略（enabled 默认 true）。
 * {@code implementations} 省略时按 jar 内的
 * {@code META-INF/services/com.orgauth.spi.<SpiType>} 发现。</p>
 *
 * @param id              插件唯一标识（同一 plugins 目录内不得重复）
 * @param version         插件自身版本
 * @param spiContract     声明的 SPI 契约版本；主版本必须等于平台
 * @param vendor          供应商标识（白标/排障用）
 * @param description     说明
 * @param enabled         false 时跳过加载
 * @param implementations 显式列出的实现类全限定名；空表示走 ServiceLoader
 * @param dependencies    可选依赖声明（P1 只做记录，不做插件间依赖注入）
 * @param branding        插件级白标（v1.5 P2）：key 为 API 字段名，只允许 8 个已知键；
 *                        部署级配置优先级更高，这里只是"没配置时的默认皮肤"
 */
public record PluginManifest(
        String id,
        String version,
        String spiContract,
        String vendor,
        String description,
        boolean enabled,
        List<String> implementations,
        Map<String, String> dependencies,
        Map<String, String> branding
) {

    public PluginManifest {
        implementations = implementations == null ? List.of() : List.copyOf(implementations);
        dependencies = dependencies == null ? Map.of() : Map.copyOf(dependencies);
        branding = branding == null ? Map.of() : Map.copyOf(branding);
    }

    /** 契约主版本，例如 "1.0" → 1。 */
    public int spiContractMajor() {
        return PlatformContract.majorOf(spiContract);
    }
}
