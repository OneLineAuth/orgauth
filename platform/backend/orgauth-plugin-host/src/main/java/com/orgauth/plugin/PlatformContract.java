package com.orgauth.plugin;

import com.orgauth.spi.ApproverResolver;
import com.orgauth.spi.ConditionEvaluator;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.SpiContract;
import com.orgauth.spi.SpiExtension;
import com.orgauth.spi.SubjectResolver;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 平台侧 SPI 契约版本的唯一读取点。
 *
 * <p>版本不是配置项，而是 SPI 接口上的 {@link SpiContract @SpiContract} 注解——插件不能靠
 * 改配置绕过它，平台也不能在升级时忘了改常量：注解改了，校验自然跟着变。</p>
 *
 * <p><b>只比主版本</b>：{@code 1.0} / {@code 1.3} 都接受（同一主版本内保证二进制兼容）；
 * {@code 2.0} 一律拒载。宁可少一个功能，不可让旧插件以旧语义参与判定。</p>
 */
public final class PlatformContract {

    /** SpiRegistry 认识的四个扩展点；插件实现必须命中其中之一，否则注册了也不会生效。 */
    public static final List<Class<? extends SpiExtension>> SPI_TYPES = List.of(
            ScopeResolver.class,
            SubjectResolver.class,
            ApproverResolver.class,
            ConditionEvaluator.class);

    private static final String VERSION = resolveVersion();

    private PlatformContract() {
    }

    /** 平台当前契约版本，例如 {@code 1.0}。 */
    public static String version() {
        return VERSION;
    }

    /** 平台契约主版本。 */
    public static int major() {
        return majorOf(VERSION);
    }

    /** 判断插件声明的契约主版本是否兼容。非数字版本已在 manifest 校验阶段拒绝。 */
    public static boolean accepts(String pluginContractVersion) {
        return majorOf(pluginContractVersion) == major();
    }

    /** 解析主版本号（第一个点之前的部分）。格式非法时返回 -1，调用方按不兼容处理。 */
    public static int majorOf(String version) {
        if (version == null || version.isBlank()) {
            return -1;
        }
        String trimmed = version.trim();
        int dot = trimmed.indexOf('.');
        String major = dot < 0 ? trimmed : trimmed.substring(0, dot);
        try {
            return Integer.parseInt(major);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * 插件实现属于哪个 SPI 扩展点。
     *
     * @return 命中的第一个扩展点；不是任何已知 SPI 时返回 null
     */
    public static Class<? extends SpiExtension> spiTypeOf(Object extension) {
        for (Class<? extends SpiExtension> spiType : SPI_TYPES) {
            if (spiType.isInstance(extension)) {
                return spiType;
            }
        }
        return null;
    }

    /** 已知 SPI 扩展点的简单名列表，用于日志。 */
    public static Set<String> spiTypeNames() {
        Set<String> names = new LinkedHashSet<>();
        for (Class<? extends SpiExtension> spiType : SPI_TYPES) {
            names.add(spiType.getSimpleName());
        }
        return names;
    }

    private static String resolveVersion() {
        String resolved = null;
        for (Class<? extends SpiExtension> spiType : SPI_TYPES) {
            SpiContract contract = spiType.getAnnotation(SpiContract.class);
            if (contract == null || contract.version().isBlank()) {
                throw new IllegalStateException("SPI 接口缺少 @SpiContract 版本声明：" + spiType.getName());
            }
            String version = contract.version().trim();
            if (resolved == null) {
                resolved = version;
            } else if (majorOf(resolved) != majorOf(version)) {
                // 四个扩展点必须同主版本：否则插件只带一个版本号，平台无法判断它能用在哪几个扩展点。
                throw new IllegalStateException("SPI 扩展点契约主版本不一致："
                        + ScopeResolver.class.getSimpleName() + "=" + resolved + "，"
                        + spiType.getSimpleName() + "=" + version);
            }
        }
        return resolved;
    }
}
