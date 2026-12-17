package com.orgauth.authz.spi;

/**
 * "隔离闸门已放行"的令牌，同时是调用 SPI 的<b>唯一</b>入口。
 *
 * <p><b>构造器私有 + 工厂包内</b>：磁盘上任何内核类都无法 {@code new} 出它，
 * 只能从 {@link IsolationGate#evaluate} 得到。{@link #spi} 在未放行时直接抛异常——
 * 这是运行时断言，不是注释约定（架构测试 G7_8 断言本类只有私有构造器）。</p>
 */
public final class PostIsolationGate {

    private static final PostIsolationGate ADMITTED = new PostIsolationGate(true);
    private static final PostIsolationGate DENIED = new PostIsolationGate(false);

    private final boolean admitted;

    private PostIsolationGate(boolean admitted) {
        this.admitted = admitted;
    }

    static PostIsolationGate granted() {
        return ADMITTED;
    }

    static PostIsolationGate refused() {
        return DENIED;
    }

    public boolean admitted() {
        return admitted;
    }

    /**
     * 在闸门之后调用 L2 扩展点。
     *
     * @throws IllegalStateException 闸门未放行时（说明调用点绕过了隔离闸门，属缺陷）
     */
    public SpiContributions spi(SpiContributor contributor, SpiCallContext context) {
        if (!admitted) {
            throw new IllegalStateException(
                    "SPI 不得在隔离闸门之前调用（ADR-015 D4 / I5）：必须先通过主体与资源的隔离单元校验");
        }
        return contributor.collect(context);
    }

    /**
     * 在闸门之后对一条授权关系的条件表达式求值（v1.3 S2 时间窗）。
     *
     * <p>与 {@link #spi} 共用同一张令牌与同一套放行条件：没有通过隔离闸门，
     * 这条路径同样拿不到入口。条件求值只返回布尔事实，最终是否采用仍由内核决定。</p>
     *
     * @throws IllegalStateException 闸门未放行时
     */
    public SpiContributions condition(SpiContributor contributor, SpiCallContext context,
                                      String expression) {
        if (!admitted) {
            throw new IllegalStateException(
                    "SPI 条件求值不得在隔离闸门之前调用（ADR-015 D4 / I5）");
        }
        return contributor.evaluateCondition(context, expression);
    }
}
