package com.orgauth.plugin;

/**
 * 插件加载失败的原因分类。
 *
 * <p>分类是给运维/ISV 看的：日志里必须能区分"包没放对"、"契约版本不符"、
 * "违反禁止项"和"插件自己的代码炸了"，否则排障只能靠猜。任何一类都只影响
 * 当前插件，平台继续启动（G9 约束）。</p>
 */
public enum PluginFailure {

    /** 目录里没有 manifest.json。 */
    MANIFEST_MISSING("manifest.json 缺失"),
    /** manifest.json 不是合法 JSON，或缺必填字段/字段格式非法。 */
    MANIFEST_INVALID("manifest.json 非法"),
    /** 目录里没有 plugin.jar。 */
    JAR_MISSING("plugin.jar 缺失"),
    /** manifest.enabled = false：按配置跳过，不算错误。 */
    DISABLED("插件被 manifest.enabled=false 停用"),
    /** manifest.spiContract 主版本与平台不一致。 */
    CONTRACT_MISMATCH("SPI 契约主版本不匹配"),
    /** 违反禁止项：Controller / infra/domain 依赖 / DDL。 */
    FORBIDDEN_CONTENT("违反插件禁止项"),
    /** 同一个 plugins 目录下 id 重复。 */
    DUPLICATE_ID("插件 id 重复"),
    /** 与已加载插件产生相同的 implementationId（会让生效实现不确定）。 */
    DUPLICATE_IMPLEMENTATION("实现标识与已加载插件重复"),
    /** 类加载失败、类不存在、不是 SPI 实现等。 */
    CLASS_LOAD_ERROR("插件类加载失败"),
    /** 构造器/静态初始化抛异常。 */
    INSTANTIATION_ERROR("插件初始化异常"),
    /** 没有发现任何 SPI 实现。 */
    NO_IMPLEMENTATION("未发现 SPI 实现"),
    /** 读 jar / 目录 IO 失败。 */
    IO_ERROR("读取插件文件失败");

    private final String label;

    PluginFailure(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
