package com.orgauth.archtest;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaType;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import com.orgauth.spi.ApproverResolver;
import com.orgauth.spi.ConditionEvaluator;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.SubjectContext;
import com.orgauth.spi.SubjectResolver;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.simpleName;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * G7 门禁：<b>SPI 不得夺权</b>（SPI 边界约束 S1 / ADR-014 §4 / I3）。
 *
 * <h2>这条规则为什么必须是构建失败而不是 Review 项</h2>
 * <p>"扩展不能返回 ALLOW/DENY"在文档里写了三遍，仍然会有人为了"就这一次"加一个
 * {@code boolean allowed} 字段——因为那样最省事，而且编译通过、单测通过、评审很容易漏。
 * 一旦有了这个字段，判定语义就分裂成两套，且再也无法证明"扩展只能收窄"。
 * 所以把它做成类型级约束：返回值里出现 decision 类型 → 构建红。</p>
 *
 * <h2>G7 的 4 类断言（本文件）</h2>
 * <ol>
 *   <li><b>签名</b>：SPI 包与四个接口的全部实现类，返回值/参数里不得出现 decision 类型
 *       （ArchUnit 扫字节码 + 反射扫泛型，两条互补：前者覆盖实现类，后者能看进泛型参数）；</li>
 *   <li><b>入口唯一</b>：只有 {@code authz.spi} 适配层能依赖 {@code com.orgauth.spi..}；
 *       真实调用点 {@code SpiContributionGateway} 必须包私有；</li>
 *   <li><b>顺序</b>：{@code PostIsolationGate} 只能由 {@code IsolationGate} 产出（构造器全私有），
 *       且判定主流程确实依赖它——SPI 调用点因此被钉在隔离闸门之后；</li>
 *   <li><b>隔离</b>：SPI 契约零框架依赖、看不见内核；适配层看不见 Mapper/实体。</li>
 * </ol>
 *
 * <p><b>诚实说明边界</b>：ArchUnit 断言不了"方法体第几行调用"。所以第 3 条是
 * "唯一入口 + 令牌不可伪造"的<b>结构性</b>证明，另配行为测试
 * （隔离 DENY 时 SPI 实现一次都不会被调用）。两条加起来才闭合。</p>
 */
@AnalyzeClasses(
        packages = "com.orgauth",
        importOptions = {ImportOption.DoNotIncludeTests.class,
                SpiArchitectureTest.ExcludeTestOutput.class})
class SpiArchitectureTest {

    /**
     * 兜底排除测试输出目录。
     *
     * <p>为什么在 {@link ImportOption.DoNotIncludeTests} 之外还要这一条：后者依赖类路径里
     * 出现 {@code target/test-classes} 这类规范目录名。CI 通过
     * {@code -Dorgauth.build.root} 把构建目录重定向后仍带 {@code test-classes}，
     * 但本地手工/脚本编译（以及某些 IDE）不一定，此时测试夹具会被当成生产类扫描，
     * 造成"本地红、CI 绿"的假失败——规则必须对运行方式不敏感，否则迟早被整条删掉。</p>
     */
    static final class ExcludeTestOutput implements ImportOption {
        @Override
        public boolean includes(com.tngtech.archunit.core.importer.Location location) {
            return !location.contains("test-classes")
                    && !location.contains("/build/classes/java/test/")
                    && !location.contains("/build/classes/kotlin/test/");
        }
    }

    /** decision 类型禁词：命中即视为"扩展给出了决定"。 */
    private static final List<String> FORBIDDEN_SIMPLE_NAMES = List.of(
            "decision", "checkresult", "authorizationdecision", "evaldecision",
            "verdict", "judgement", "judgment", "allow", "deny", "permit");

    /* ==================== G7_1 SPI 包内签名不得出现 decision 类型 ==================== */

    @ArchTest
    static final ArchRule G7_1_spi_package_signatures_must_not_contain_decision_types =
            classes().that().resideInAPackage("com.orgauth.spi..")
                    .should(noDecisionTypesInSignatures())
                    .because("I3：SPI 只能提供事实（范围/身份/候选人/布尔），不得提供决定");

    /* ==================== G7_2-G7_5 四个 SPI 的实现类同样不得出现 ==================== */

    @ArchTest
    static final ArchRule G7_2_scope_resolver_impls_must_not_return_decisions =
            classes().that().implement(ScopeResolver.class)
                    .should(noDecisionTypesInSignatures())
                    .because("ScopeResolver 只能返回范围集合，不能返回 ALLOW/DENY");

    @ArchTest
    static final ArchRule G7_3_subject_resolver_impls_must_not_return_decisions =
            classes().that().implement(SubjectResolver.class)
                    .should(noDecisionTypesInSignatures())
                    .because("SubjectResolver 只能返回身份上下文，不能返回 ALLOW/DENY");

    @ArchTest
    static final ArchRule G7_4_approver_resolver_impls_must_not_return_decisions =
            classes().that().implement(ApproverResolver.class)
                    .should(noDecisionTypesInSignatures())
                    .because("ApproverResolver 只能返回候选人，不能返回「批准/驳回」");

    @ArchTest
    static final ArchRule G7_5_condition_evaluator_impls_must_not_return_decisions =
            classes().that().implement(ConditionEvaluator.class)
                    .should(noDecisionTypesInSignatures())
                    .because("ConditionEvaluator 只能返回布尔真假，不能返回 decision");

    /* ==================== G7_6 只有适配层能依赖 SPI 契约 ==================== */

    @ArchTest
    static final ArchRule G7_6_only_adapter_may_depend_on_spi_contract =
            noClasses().that().resideOutsideOfPackages(
                            "com.orgauth.spi..",
                            "com.orgauth.authz.spi..",
                            // v1.5 P1：插件宿主只做"加载 + 注册 Bean"，不调用 SPI；
                            // 它必须看见 SPI 类型才能校验实现并交给 SpiRegistry。
                            "com.orgauth.plugin..")
                    .should().dependOnClassesThat(
                            resideInAPackage("com.orgauth.spi..")
                                    .and(DescribedPredicate.not(licensePortFamily())))
                    .because("SPI 调用点必须唯一：内核任何类直接 import SPI 都会绕过降级/超时/审计与隔离闸门；"
                            + "LicensePort 是核心显式端口，不属于扩展调用点");

    /* ==================== G7_7 真实调用点是包私有的 ==================== */

    @ArchTest
    static final ArchRule G7_7_spi_call_gateway_must_not_be_public =
            classes().that().haveSimpleName("SpiContributionGateway")
                    .should().notBePublic()
                    .because("公开 → 任何内核类都能直接调 SPI，绕过 PostIsolationGate");

    /* ==================== G7_8 闸门令牌不可伪造，且确实在判定路径上 ==================== */

    @ArchTest
    static final ArchRule G7_8_post_isolation_gate_can_only_be_produced_by_the_gate =
            classes().that().haveSimpleName("PostIsolationGate")
                    .should().haveOnlyPrivateConstructors()
                    .because("构造器一旦可用，「SPI 在闸门之后」就退化成注释约定（I5）");

    @ArchTest
    static final ArchRule G7_9_authorization_flow_must_go_through_the_gate =
            classes().that().haveSimpleName("AuthorizationAppService")
                    .should().dependOnClassesThat().haveSimpleName("PostIsolationGate")
                    .because("判定主流程必须通过闸门令牌调用 SPI：这是 G7「调用点在闸门之后」的结构性证据");

    /* ==================== G7_10 SPI 契约零框架依赖、看不见内核 ==================== */

    @ArchTest
    static final ArchRule G7_10_spi_contract_must_be_framework_and_kernel_free =
            noClasses().that().resideInAPackage("com.orgauth.spi..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework..",
                            "org.apache.ibatis..",
                            "java.sql..",
                            "javax.sql..",
                            "com.orgauth.authz..",
                            "com.orgauth.org..",
                            "com.orgauth.assign..",
                            "com.orgauth.core..",
                            "com.orgauth.common..",
                            "com.orgauth.contract..")
                    .because("SPI 必须能被 L3 受限 classloader 单独暴露：它能看见 Mapper/实体就等于隔离失效（R2）");

    /* ==================== G7_11 适配层不得依赖 infra/domain/api/app ==================== */

    @ArchTest
    static final ArchRule G7_11_adapter_must_not_see_infra_or_domain =
            noClasses().that().resideInAPackage("com.orgauth.authz.spi..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..authz.infra..", "..authz.domain..", "..authz.api..", "..authz.app..")
                    .because("适配层只做加载/超时/降级/审计；一旦它能读库，SPI 就获得了写内核数据的路径（R2）");

    /* ==================== G7_12 判定层之外不得持有 SpiContributor ==================== */

    @ArchTest
    static final ArchRule G7_12_only_authorization_service_may_hold_the_spi_contributor =
            noClasses().that().resideInAPackage("com.orgauth.authz..")
                    .and().resideOutsideOfPackage("com.orgauth.authz.spi..")
                    .and().doNotHaveSimpleName("AuthorizationAppService")
                    .should().dependOnClassesThat().haveSimpleName("SpiContributor")
                    .because("多一个持有者就多一条不受隔离闸门约束的 SPI 调用路径");

    /* ==================== 反射补充：泛型参数也扫（ArchUnit 只看擦除后的原始类型） ==================== */

    @Test
    @DisplayName("G7-a 四个 SPI 接口（含泛型参数）不出现 decision 类型")
    void spiInterfaceSignaturesAreDecisionFree() {
        for (Class<?> spi : List.of(ScopeResolver.class, SubjectResolver.class,
                ApproverResolver.class, ConditionEvaluator.class)) {
            for (Method method : spi.getDeclaredMethods()) {
                for (Class<?> raw : rawTypesOf(method.getGenericReturnType())) {
                    assertFalse(isDecisionType(raw.getSimpleName()),
                            spi.getSimpleName() + "#" + method.getName()
                                    + " 的返回类型含 decision 类型 " + raw.getName() + "（I3）");
                }
                for (Type parameterType : method.getGenericParameterTypes()) {
                    for (Class<?> raw : rawTypesOf(parameterType)) {
                        assertFalse(isDecisionType(raw.getSimpleName()),
                                spi.getSimpleName() + "#" + method.getName()
                                        + " 的参数含 decision 类型 " + raw.getName() + "（I3）");
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("G7-b SubjectResolver 的结果类型没有维度字段（不得改变请求声明的维度）")
    void subjectContextCannotCarryDimension() {
        for (java.lang.reflect.RecordComponent component : SubjectContext.class.getRecordComponents()) {
            assertFalse(component.getName().toLowerCase(Locale.ROOT).contains("dimension"),
                    "SubjectContext 不得携带维度：扩展在类型上就不能改变判定维度");
        }
        for (Method method : SubjectContext.class.getMethods()) {
            if (method.getDeclaringClass() == Object.class) {
                continue;
            }
            assertFalse(method.getName().toLowerCase(Locale.ROOT).contains("dimension"),
                    "SubjectContext 不得暴露维度相关方法：" + method.getName());
        }
    }

    @Test
    @DisplayName("G7-c 四个 SPI 接口都带 @SpiContract(version=1.0)")
    void allSpiInterfacesDeclareContractVersion() {
        for (Class<?> spi : List.of(ScopeResolver.class, SubjectResolver.class,
                ApproverResolver.class, ConditionEvaluator.class)) {
            assertEquals(List.of("1.0"), contractVersions(spi),
                    spi.getSimpleName() + " 必须且只能声明一个 @SpiContract(version=\"1.0\")");
        }
    }

    /*
     * G7-d（审计条目只含 spi/impl/ms/degraded/reason 五个事实字段）已迁到
     * orgauth-authz 模块的 SpiCallAuditContractTest，断言完全一致。
     *
     * 原因：archtest 在 reactor 中排在 authz 之后，此时 authz 的主构件已被
     * spring-boot-maven-plugin 重打包成可执行 fat jar（类在 BOOT-INF/classes），
     * 编译期无法解析 com.orgauth.authz.spi.SpiCallAudit —— 这不是依赖
     * 声明缺失，而是"被测类不在 jar 根部"。两条路：给 authz 加 exec classifier（会改掉
     * 部署脚本引用的 jar 名）或把针对该类的断言放回它自己的模块。选后者：测试与
     * 被测类型同模块，模块自测不依赖重打包后的产物布局；archtest 继续只看包结构，
     * 不再引用任何被重打包模块的内部类。
     */

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static ArchCondition<JavaClass> noDecisionTypesInSignatures() {
        return new ArchCondition<>("签名（返回值与参数）中不得出现 decision 类型") {
            @Override
            public void check(JavaClass item, ConditionEvents events) {
                for (JavaMethod method : item.getMethods()) {
                    if (method.getOwner().getName().equals("java.lang.Object")) {
                        continue;
                    }
                    checkType(item, method, method.getReturnType(), "返回类型", events);
                    for (JavaType parameterType : method.getParameterTypes()) {
                        checkType(item, method, parameterType, "参数", events);
                    }
                }
            }

            private void checkType(JavaClass item, JavaMethod method, JavaType type,
                                   String position, ConditionEvents events) {
                for (JavaClass raw : type.getAllInvolvedRawTypes()) {
                    if (isDecisionType(raw.getSimpleName())) {
                        events.add(SimpleConditionEvent.violated(item,
                                method.getFullName() + " 的" + position + "包含 " + raw.getName()
                                        + "：SPI 只能提供事实，最终 decision 永远由内核合成（I3）"));
                    }
                }
            }
        };
    }

    private static DescribedPredicate<JavaClass> licensePortFamily() {
        return DescribedPredicate.describe("LicensePort 及其嵌套类型",
                c -> c.getName().equals("com.orgauth.spi.LicensePort")
                        || c.getName().startsWith("com.orgauth.spi.LicensePort$"));
    }

    private static boolean isDecisionType(String simpleName) {        if (simpleName == null) {
            return false;
        }
        String normalized = simpleName.toLowerCase(Locale.ROOT);
        for (String forbidden : FORBIDDEN_SIMPLE_NAMES) {
            if (normalized.equals(forbidden) || normalized.contains(forbidden)) {
                return true;
            }
        }
        return false;
    }

    private static Set<Class<?>> rawTypesOf(Type type) {
        Set<Class<?>> collected = new LinkedHashSet<>();
        collectRawTypes(type, collected);
        return collected;
    }

    private static void collectRawTypes(Type type, Set<Class<?>> collected) {
        if (type instanceof Class<?> clazz) {
            collected.add(clazz);
            return;
        }
        if (type instanceof ParameterizedType parameterized) {
            Type raw = parameterized.getRawType();
            if (raw instanceof Class<?> clazz) {
                collected.add(clazz);
            }
            for (Type argument : parameterized.getActualTypeArguments()) {
                collectRawTypes(argument, collected);
            }
            return;
        }
        if (type instanceof java.lang.reflect.GenericArrayType array) {
            collectRawTypes(array.getGenericComponentType(), collected);
            return;
        }
        if (type instanceof java.lang.reflect.WildcardType wildcard) {
            for (Type bound : wildcard.getUpperBounds()) {
                collectRawTypes(bound, collected);
            }
            for (Type bound : wildcard.getLowerBounds()) {
                collectRawTypes(bound, collected);
            }
        }
    }

    private static List<String> contractVersions(Class<?> spi) {
        List<String> versions = new ArrayList<>();
        for (Annotation annotation : spi.getAnnotations()) {
            if (annotation instanceof com.orgauth.spi.SpiContract contract) {
                versions.add(contract.version());
            }
        }
        return versions;
    }

    @Test
    @DisplayName("G7-e 反例自检：禁词判定必须真的能命中（避免规则空转）")
    void forbiddenNameMatcherIsNotVacuous() {
        assertTrue(isDecisionType("AuthorizationDecision"));
        assertTrue(isDecisionType("ALLOW"));
        assertTrue(isDecisionType("CheckResult"));
        assertFalse(isDecisionType("ScopeResult"));
        assertFalse(isDecisionType("ApproverCandidate"));
        assertNotNull(SpiArchitectureTest.class);
    }
}
