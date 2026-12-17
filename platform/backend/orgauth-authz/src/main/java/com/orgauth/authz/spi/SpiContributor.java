package com.orgauth.authz.spi;

/**
 * 内核侧对"扩展点贡献"的唯一抽象。
 *
 * <p><b>为什么是接口而不是直接注入实现类</b>：实现类 {@link SpiContributionGateway} 必须是
 * 包私有（G7_7），否则任何内核类都能绕过 {@link PostIsolationGate} 直接调 SPI。
 * 判定层只持有这个接口，且只在 {@code gate.spi(contributor, ctx)} 里使用它。</p>
 *
 * <p>{@link #disabled()} 供 v1.2 兼容构造器与单元测试使用：语义是"没有注册任何扩展"，
 * 不加载、不调用、不产生 {@code spi_used} 记录——判定结果与 v1.2 完全一致。</p>
 */
public interface SpiContributor {

    /**
     * 收集一次判定所需的扩展贡献。
     *
     * <p>实现必须是纯读：不写库、不发同步外部调用、不改变入参。</p>
     */
    SpiContributions collect(SpiCallContext context);

    /**
     * 对一条<b>授权关系上</b>的条件表达式做一次求值（v1.3 S2 时间窗）。
     *
     * <p>为什么不复用 {@link #collect}：一次判定里同一条件只问一次，而时间窗是
     * 每条授权关系各带一份规则（同一角色不同人可以有不同班次）。复用 collect 会把
     * Scope/Subject/Approver 也跟着重复调用一遍，既浪费预算又会让审计出现重复条目。</p>
     *
     * <p>默认返回 absent 只服务"没有扩展"的测试路径；{@code AuthorizationAppService}
     * 对<b>非空时间窗</b>把 absent 也按 false 处理——否则"没有求值器"会退化成
     * "时间窗不存在"，是明确的收宽。</p>
     */
    default SpiContributions evaluateCondition(SpiCallContext context, String expression) {
        return SpiContributions.absent();
    }

    /** 禁用扩展（等价于"没有任何实现被注册"）：永远返回 absent，不产生审计条目。 */
    static SpiContributor disabled() {
        return context -> SpiContributions.absent();
    }
}
