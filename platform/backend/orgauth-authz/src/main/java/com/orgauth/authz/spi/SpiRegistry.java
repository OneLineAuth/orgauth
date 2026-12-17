package com.orgauth.authz.spi;

import com.orgauth.spi.ApproverResolver;
import com.orgauth.spi.ConditionEvaluator;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.SpiExtension;
import com.orgauth.spi.SubjectResolver;
import com.orgauth.spi.defaults.DefaultApproverResolver;
import com.orgauth.spi.defaults.DefaultConditionEvaluator;
import com.orgauth.spi.defaults.DefaultScopeResolver;
import com.orgauth.spi.defaults.DefaultSubjectResolver;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.OrderUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 四个 SPI 实现的注册表：Spring Bean 自动发现 + 显式优先级 + 内置默认兜底。
 *
 * <h2>加载与排序规则（顺序必须确定）</h2>
 * <ol>
 *   <li>Spring 容器里该类型的全部 Bean 即候选（构造注入的 {@code ObjectProvider#orderedStream}）；</li>
 *   <li>优先级取 {@code @Order} / {@link org.springframework.core.Ordered}（若有），否则
 *       {@link SpiExtension#getOrder()}；数值越小越优先；</li>
 *   <li>同优先级按 {@link SpiExtension#implementationId()} 字典序——<b>不允许</b>让"哪个实现生效"
 *       依赖 classpath 扫描顺序，那种不确定性在排障时是灾难；</li>
 *   <li>没有任何候选时使用内置默认实现（{@code builtIn=true}，语义 = 无扩展）。</li>
 * </ol>
 *
 * <p><b>只取优先级最高的一个</b>：v1.3 只做静态注册、不做链式组合。
 * 多个实现同时生效会让"范围取交还是取并"变成隐式语义，而这正是 ADR-014 要消除的东西。
 * 其余实现保留在 {@link #ordered} 里供管理端/诊断展示，但不参与判定。</p>
 */
public final class SpiRegistry {

    private final Map<Class<?>, List<? extends SpiExtension>> ordered;
    private final Map<Class<?>, SpiExtension> builtIns;

    public SpiRegistry(List<ScopeResolver> scopeResolvers,
                       List<SubjectResolver> subjectResolvers,
                       List<ApproverResolver> approverResolvers,
                       List<ConditionEvaluator> conditionEvaluators) {
        Map<Class<?>, List<? extends SpiExtension>> orderedMap = new LinkedHashMap<>();
        orderedMap.put(ScopeResolver.class, sort(scopeResolvers));
        orderedMap.put(SubjectResolver.class, sort(subjectResolvers));
        orderedMap.put(ApproverResolver.class, sort(approverResolvers));
        orderedMap.put(ConditionEvaluator.class, sort(conditionEvaluators));
        this.ordered = Collections.unmodifiableMap(orderedMap);

        Map<Class<?>, SpiExtension> builtInMap = new LinkedHashMap<>();
        builtInMap.put(ScopeResolver.class, new DefaultScopeResolver());
        builtInMap.put(SubjectResolver.class, new DefaultSubjectResolver());
        builtInMap.put(ApproverResolver.class, new DefaultApproverResolver());
        builtInMap.put(ConditionEvaluator.class, new DefaultConditionEvaluator());
        this.builtIns = Collections.unmodifiableMap(builtInMap);
    }

    /** 空注册表：四个扩展点全部走内置默认实现。 */
    public static SpiRegistry defaults() {
        return new SpiRegistry(List.of(), List.of(), List.of(), List.of());
    }

    /** 按优先级排好序的全部候选（诊断/管理端展示用，不参与判定）。 */
    @SuppressWarnings("unchecked")
    public <T extends SpiExtension> List<T> ordered(Class<T> spiType) {
        List<? extends SpiExtension> list = ordered.get(spiType);
        return list == null ? List.of() : (List<T>) list;
    }

    /**
     * 实际生效的实现：优先级最高的候选，否则内置默认实现。
     *
     * <p><b>永不返回 null</b>：调用方不需要为"没注册"写分支——缺省是一条正常路径，
     * 而不是异常路径。</p>
     */
    @SuppressWarnings("unchecked")
    public <T extends SpiExtension> T active(Class<T> spiType) {
        List<T> candidates = ordered(spiType);
        if (!candidates.isEmpty()) {
            return candidates.get(0);
        }
        SpiExtension builtIn = builtIns.get(spiType);
        if (builtIn == null) {
            throw new IllegalArgumentException("未知 SPI 类型：" + spiType.getName());
        }
        return (T) builtIn;
    }

    /**
     * 是否存在"外部实现"（非内置）。
     *
     * <p>这是热路径的短路开关：没有外部实现时，适配层<b>完全不调用</b> SPI，
     * 也不产审计条目。默认部署的 {@code /check} 因此零额外开销、结果与 v1.2 完全相同。</p>
     */
    public <T extends SpiExtension> boolean hasExternal(Class<T> spiType) {
        return !active(spiType).builtIn();
    }

    private static <T extends SpiExtension> List<T> sort(List<T> candidates) {
        List<T> copy = new ArrayList<>();
        if (candidates != null) {
            for (T candidate : candidates) {
                if (candidate != null) {
                    copy.add(candidate);
                }
            }
        }
        copy.sort((left, right) -> {
            int byOrder = Integer.compare(orderOf(left), orderOf(right));
            return byOrder != 0 ? byOrder : left.implementationId().compareTo(right.implementationId());
        });
        return List.copyOf(copy);
    }

    /**
     * 生效顺序：注解/接口显式声明优先，其次 SPI 自带的 {@code getOrder()}。
     *
     * <p>两者同时存在时取 {@code @Order}：注解是写在本实现上的显式意图，
     * 而 {@code getOrder()} 可能是从基类继承来的默认值。</p>
     */
    private static int orderOf(SpiExtension extension) {
        // OrderUtils 读 @Order / @Priority（含接口与父类上的声明）；
        // 它不认识 SPI 自带的 getOrder()，所以两条路都要走一遍。
        Integer declarationOrder = OrderUtils.getOrder(extension.getClass());
        if (declarationOrder != null) {
            return declarationOrder;
        }
        if (extension instanceof Ordered ordered) {
            return ordered.getOrder();
        }
        return extension.getOrder();
    }
}
