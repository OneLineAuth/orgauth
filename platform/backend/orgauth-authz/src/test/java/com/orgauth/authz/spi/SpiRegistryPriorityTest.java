package com.orgauth.authz.spi;

import com.orgauth.spi.ApproverRequest;
import com.orgauth.spi.ApproverResolver;
import com.orgauth.spi.ApproverResult;
import com.orgauth.spi.ConditionEvaluator;
import com.orgauth.spi.EvalRequest;
import com.orgauth.spi.EvalResult;
import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;
import com.orgauth.spi.SpiExtension;
import com.orgauth.spi.SubjectContext;
import com.orgauth.spi.SubjectRequest;
import com.orgauth.spi.SubjectResolver;
import com.orgauth.spi.defaults.DefaultApproverResolver;
import com.orgauth.spi.defaults.DefaultConditionEvaluator;
import com.orgauth.spi.defaults.DefaultScopeResolver;
import com.orgauth.spi.defaults.DefaultSubjectResolver;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.Order;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验收 1：四个 SPI 的<b>加载与优先级顺序</b>。
 *
 * <p>为什么优先级也要测：多个实现同时被扫描到时，"谁生效"如果依赖 classpath 顺序，
 * 同一个部署在重启后可能换一个实现——那是最难排查的一类事故。</p>
 */
class SpiRegistryPriorityTest {

    @Test
    @DisplayName("未注册任何实现：四个 SPI 全部回落到内置默认（语义=无扩展）")
    void emptyRegistryFallsBackToBuiltInDefaults() {
        SpiRegistry registry = SpiRegistry.defaults();

        assertTrue(registry.active(ScopeResolver.class) instanceof DefaultScopeResolver);
        assertTrue(registry.active(SubjectResolver.class) instanceof DefaultSubjectResolver);
        assertTrue(registry.active(ApproverResolver.class) instanceof DefaultApproverResolver);
        assertTrue(registry.active(ConditionEvaluator.class) instanceof DefaultConditionEvaluator);
        for (Class<? extends SpiExtension> type : List.of(ScopeResolver.class, SubjectResolver.class,
                ApproverResolver.class, ConditionEvaluator.class)) {
            assertFalse(registry.hasExternal(type), "内置默认实现不得被当作外部扩展");
        }
        assertTrue(registry.ordered(ScopeResolver.class).isEmpty());
    }

    @Test
    @DisplayName("getOrder：数值小的优先，且 ordered 返回完整排序")
    void lowerOrderWinsAndOrderingIsStable() {
        ScopeResolver slow = new DemoScope("slow", 200);
        ScopeResolver fast = new DemoScope("fast", 10);
        SpiRegistry registry = registry(ScopeResolver.class, List.of(slow, fast));

        assertEquals("fast", registry.active(ScopeResolver.class).implementationId());
        assertEquals(List.of("fast", "slow"), registry.ordered(ScopeResolver.class).stream()
                .map(SpiExtension::implementationId).toList());
        assertTrue(registry.hasExternal(ScopeResolver.class));
    }

    @Test
    @DisplayName("@Order 注解优先于 getOrder()（注解是显式意图）")
    void annotationOrderBeatsMethodOrder() {
        SubjectResolver plain = new DemoSubject("plain", 50);
        SubjectResolver annotated = new AnnotatedSubject();
        SpiRegistry registry = registry(SubjectResolver.class, List.of(plain, annotated));

        assertEquals("annotated", registry.active(SubjectResolver.class).implementationId(),
                "@Order(1) 应胜过 getOrder()=50");
    }

    @Test
    @DisplayName("同优先级按 implementationId 字典序（不允许依赖扫描顺序）")
    void tieIsBrokenByImplementationId() {
        ConditionEvaluator bravo = new DemoCondition("bravo", 0);
        ConditionEvaluator alpha = new DemoCondition("alpha", 0);
        SpiRegistry registry = registry(ConditionEvaluator.class, List.of(bravo, alpha));

        assertEquals("alpha", registry.active(ConditionEvaluator.class).implementationId());
    }

    @Test
    @DisplayName("只注册一个实现时即使 order 很大也生效（不被内置默认顶替）")
    void anyRegisteredImplementationBeatsBuiltInDefault() {
        ApproverResolver only = new DemoApprover("only", Integer.MAX_VALUE - 1);
        SpiRegistry registry = registry(ApproverResolver.class, List.of(only));

        assertEquals("only", registry.active(ApproverResolver.class).implementationId());
        assertTrue(registry.hasExternal(ApproverResolver.class));
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static <T extends SpiExtension> SpiRegistry registry(Class<T> type, List<T> impls) {
        List<ScopeResolver> scopes = type == ScopeResolver.class
                ? (List<ScopeResolver>) (List<?>) impls : List.of();
        List<SubjectResolver> subjects = type == SubjectResolver.class
                ? (List<SubjectResolver>) (List<?>) impls : List.of();
        List<ApproverResolver> approvers = type == ApproverResolver.class
                ? (List<ApproverResolver>) (List<?>) impls : List.of();
        List<ConditionEvaluator> conditions = type == ConditionEvaluator.class
                ? (List<ConditionEvaluator>) (List<?>) impls : List.of();
        return new SpiRegistry(scopes, subjects, approvers, conditions);
    }

    /** 测试用 Demo 实现：没有任何业务语义，只回报一个 id。 */
    private static final class DemoScope extends BaseExtension implements ScopeResolver {
        DemoScope(String id, int order) {
            super(id, order);
        }

        @Override
        public ScopeResult resolve(ScopeRequest request) {
            return ScopeResult.absent();
        }
    }

    private static final class DemoSubject extends BaseExtension implements SubjectResolver {
        DemoSubject(String id, int order) {
            super(id, order);
        }

        @Override
        public SubjectContext resolve(SubjectRequest request) {
            return SubjectContext.none();
        }
    }

    private static final class DemoApprover extends BaseExtension implements ApproverResolver {
        DemoApprover(String id, int order) {
            super(id, order);
        }

        @Override
        public ApproverResult resolve(ApproverRequest request) {
            return ApproverResult.none();
        }
    }

    private static final class DemoCondition extends BaseExtension implements ConditionEvaluator {
        DemoCondition(String id, int order) {
            super(id, order);
        }

        @Override
        public EvalResult evaluate(EvalRequest request) {
            return EvalResult.none();
        }
    }

    @Order(1)
    private static final class AnnotatedSubject extends BaseExtension implements SubjectResolver {
        AnnotatedSubject() {
            super("annotated", 50);
        }

        @Override
        public SubjectContext resolve(SubjectRequest request) {
            return SubjectContext.none();
        }
    }

    private abstract static class BaseExtension implements SpiExtension {
        private final String id;
        private final int order;

        private BaseExtension(String id, int order) {
            this.id = id;
            this.order = order;
        }

        @Override
        public int getOrder() {
            return order;
        }

        @Override
        public String implementationId() {
            return id;
        }

        @Override
        public boolean builtIn() {
            return false;
        }
    }

    @Test
    @DisplayName("反例自检：内置默认实现的 builtIn=true，外部实现 builtIn=false")
    void builtInFlagIsNotVacuous() {
        assertTrue(new DefaultScopeResolver().builtIn());
        assertFalse(new DemoScope("x", 0).builtIn());
    }
}
