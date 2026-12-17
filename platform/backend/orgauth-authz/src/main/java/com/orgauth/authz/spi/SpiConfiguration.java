package com.orgauth.authz.spi;

import com.orgauth.spi.ApproverResolver;
import com.orgauth.spi.ConditionEvaluator;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.SubjectResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * L2 扩展点装配（v1.3 S1）。
 *
 * <p><b>加载方式</b>：四个 SPI 实现只要被 Spring 扫描到（{@code @Component} 或客户
 * {@code @Configuration} 里的 {@code @Bean}），就会通过 {@link ObjectProvider} 进入
 * {@link SpiRegistry}。不需要登记文件、不需要改内核配置——ADR-014 的 L2 定义就是"实现接口 +
 * 交给平台加载"。</p>
 *
 * <p><b>未注册时</b>：{@link SpiRegistry} 内部使用内置默认实现（语义 = 无扩展），
 * 判定结果与 v1.2 完全一致。默认实现<b>不注册成 Bean</b>：一旦注册，客户实现与默认实现
 * 就会在按类型注入时产生歧义，而"注入到哪个"正是最不该靠容器顺序决定的事。</p>
 *
 * <p><b>超时预算</b>：{@code orgauth.spi.timeout-ms}，默认 {@value SpiInvocationExecutor#DEFAULT_TIMEOUT_MS}ms。
 * 单次调用预算，不是总预算；总预算（ADR-014 的 200ms）由调用链长度自然约束——
 * 一次 {@code /check} 最多调用 4 个扩展点。</p>
 */
@Configuration(proxyBeanMethods = false)
public class SpiConfiguration {

    private static final Logger log = LoggerFactory.getLogger(SpiConfiguration.class);

    @Bean
    public SpiRegistry spiRegistry(ObjectProvider<ScopeResolver> scopeResolvers,
                                   ObjectProvider<SubjectResolver> subjectResolvers,
                                   ObjectProvider<ApproverResolver> approverResolvers,
                                   ObjectProvider<ConditionEvaluator> conditionEvaluators) {
        SpiRegistry registry = new SpiRegistry(
                scopeResolvers.orderedStream().toList(),
                subjectResolvers.orderedStream().toList(),
                approverResolvers.orderedStream().toList(),
                conditionEvaluators.orderedStream().toList());
        logActive(registry, ScopeResolver.class);
        logActive(registry, SubjectResolver.class);
        logActive(registry, ApproverResolver.class);
        logActive(registry, ConditionEvaluator.class);
        return registry;
    }

    private static <T extends com.orgauth.spi.SpiExtension> void logActive(
            SpiRegistry registry, Class<T> spiType) {
        T active = registry.active(spiType);
        if (active.builtIn()) {
            log.info("L2 扩展点 {} 未注册实现，使用内置默认（语义=无扩展，判定行为与 v1.2 一致）",
                    spiType.getSimpleName());
        } else {
            log.info("L2 扩展点 {} 生效实现 = {}（builtIn=false，调用受 {}ms 预算约束）",
                    spiType.getSimpleName(), active.implementationId(),
                    SpiInvocationExecutor.DEFAULT_TIMEOUT_MS);
        }
    }

    @Bean(destroyMethod = "close")
    public SpiInvocationExecutor spiInvocationExecutor(
            @Value("${orgauth.spi.timeout-ms:50}") long timeoutMs) {
        return new SpiInvocationExecutor(timeoutMs);
    }

    /**
     * 内核拿到的只是 {@link SpiContributor} 接口；真正的调用点
     * {@link SpiContributionGateway} 是包私有的（G7_7）。
     */
    @Bean
    public SpiContributor spiContributor(SpiRegistry registry, SpiInvocationExecutor executor) {
        return new SpiContributionGateway(registry, executor);
    }
}
