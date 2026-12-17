package com.orgauth.spi;

/**
 * 四个 SPI 的公共基座：优先级 + 内置标记 + 审计标识。
 *
 * <p><b>优先级</b>：实现类可以用 Spring 的 {@code @Order} / {@code PriorityOrdered}，
 * 也可以直接覆写 {@link #getOrder()}。两者同时存在时以 {@code @Order} 为准
 * （注解是显式声明，方法可能有默认值）；都没有时为 0。数值<b>越小优先级越高</b>，
 * 同一优先级按 {@link #implementationId()} 字典序稳定排序——排序必须确定，
 * 否则"哪个实现生效"会随 classpath 扫描顺序漂移。</p>
 *
 * <p><b>内置标记</b>：{@link #builtIn()} 为 true 的实现视为"无扩展"。
 * 框架在挑选生效实现时优先选非内置实现；只有在没有任何非内置实现时才使用内置默认实现。
 * 这个标记是"默认必须等于当前行为"（v1.2 回归）的落点，不能拿"返回空集/false"冒充默认——
 * 那会把"没有扩展"变成"扩展失败"，等于给存量租户静默收紧权限。</p>
 */
public interface SpiExtension {

    /** 生效顺序，越小越优先。默认 0。 */
    default int getOrder() {
        return 0;
    }

    /**
     * 是否为内核内置默认实现（语义 = "无扩展"）。
     *
     * <p>实现方（客户/实施方代码）恒为 false；不得覆写为 true。</p>
     */
    default boolean builtIn() {
        return false;
    }

    /**
     * 写进决策日志 {@code spi_used} 的实现标识。
     *
     * <p>默认取实现类的全限定名：审计要回答的是"到底哪个类在跑"，
     * 而不是某个可被随意改写的逻辑名。只有需要额外携带版本时才建议覆写。</p>
     */
    default String implementationId() {
        return getClass().getName();
    }
}
