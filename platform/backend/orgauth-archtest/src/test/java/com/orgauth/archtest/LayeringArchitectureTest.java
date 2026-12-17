package com.orgauth.archtest;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import org.springframework.transaction.annotation.Transactional;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * 架构守护：规范 §4 的 A1-A8 + 本项目追加的 A9/A10 + 双线结构的 A12/A13。
 *
 * <p><b>为什么这些规则必须进 CI（G2），而不是写在文档里：</b>
 * 包边界的破坏几乎全部发生在"赶工期的一次小改动"：注入对方 Mapper 快一点、
 * 在 api 层直接返回实体省一个 DTO、在 domain 里 new 一个 Mapper。
 * 这些改动在编译期完全合法，Review 时又很容易被略过。ArchUnit 把"约定"变成"构建失败"，
 * 成本是一次性的，收益是拆服务时不用重写。
 *
 * <p><b>为什么不允许 @ArchIgnore：</b>
 * 规范 §4 明确：除架构师签字的一次性例外（且必须写 ADR），不得豁免。
 * 一旦允许豁免，第一条被豁免的规则会在三个月内变成"大家都知道但没人修"的技术债。
 *
 * <p><b>注意"空跑通过"陷阱：</b>
 * 如果本模块漏了某个业务模块的依赖，或包名写错，ArchUnit 会因为"没有类匹配"而通过。
 * 因此 pom 里显式依赖了所有被检查模块，且规则中的包名与规范逐字一致。
 */
@AnalyzeClasses(
        packages = "com.orgauth",
        importOptions = ImportOption.DoNotIncludeTests.class)
class LayeringArchitectureTest {

    /* ==================== A1 服务之间不得互相依赖（只允许 contract） ==================== */

    @ArchTest
    static final ArchRule A1_1_org_must_not_depend_on_other_services =
            noClasses().that().resideInAPackage("..orgauth.org..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..orgauth.assign..", "..orgauth.authz..", "..orgauth.core..");

    @ArchTest
    static final ArchRule A1_2_assign_must_not_depend_on_other_services =
            noClasses().that().resideInAPackage("..orgauth.assign..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..orgauth.org..", "..orgauth.authz..", "..orgauth.core..");

    @ArchTest
    static final ArchRule A1_3_authz_must_not_depend_on_other_services =
            noClasses().that().resideInAPackage("..orgauth.authz..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..orgauth.org..", "..orgauth.assign..", "..orgauth.core..");

    @ArchTest
    static final ArchRule A1_4_core_must_not_depend_on_other_services =
            noClasses().that().resideInAPackage("..orgauth.core..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..orgauth.org..", "..orgauth.assign..", "..orgauth.authz..");

    /* ==================== A11 写服务必须接审计 ==================== */

    /**
     * 审计漏接<b>不会自己暴露</b>：少写一行 {@code record()}，接口照常返回 200，
     * 只是 {@code audit_log} 少一条。等到审计被翻出来对不上时，往往已经过了几个月。
     *
     * <p>所以把它变成构建失败。</p>
     *
     * <p><b>这条规则的边界（必须说清）</b>：ArchUnit 只能检查<b>类级依赖</b>，
     * 无法检查某个方法体内有没有调用。因此它拦不住"注入了但在某一个方法里忘了调"，
     * 只拦得住最常见的情形——<b>整个类根本没接审计</b>。
     * 后者恰恰是最容易发生的：新写一个 AppService，根本想不起还有审计这回事。</p>
     */
    @ArchTest
    static final ArchRule A11_app_services_must_depend_on_audit_trail =
            classes().that().haveSimpleNameEndingWith("AppService")
                    // 只读服务不需要审计；AuthorizationAppService 写的是 authz_decision_log
                    //（鉴权留痕，语义不同），也不在此列。
                    // 注意：这里用显式排除而不是"按名字猜"，因为一旦规则对只读服务也报错，
                    // 它会在三个月内被整体豁免掉——架构规则最常见的死法。
                    .and().doNotHaveSimpleName("AuthMeAppService")
                    .and().doNotHaveSimpleName("AuthorizationAppService")
                    // 只读预览：不写库、无副作用，故不接审计。
                    // 约束：该类一旦新增任何写方法（INSERT/UPDATE/closeAndInsert），
                    // 必须移出本清单并接 AuditTrail——否则就是"只读豁免"被当成后门用。
                    .and().doNotHaveSimpleName("RoleImpactAppService")
                    .should().dependOnClassesThat().haveSimpleName("AuditTrail")
                    .because("写接口必须接审计：漏接的后果是 audit_log 静默缺数据，没人会发现");


    /* ==================== A2 api 层不得碰 infra ==================== */

    @ArchTest
    static final ArchRule A2_api_must_not_depend_on_infra =
            noClasses().that().resideInAPackage("..api..")
                    .should().dependOnClassesThat().resideInAPackage("..infra..");

    /* ==================== A3 domain 层不得依赖 Spring Web / MyBatis ==================== */

    @ArchTest
    static final ArchRule A3_domain_must_be_framework_free =
            noClasses().that().resideInAPackage("..domain..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework.web..",
                            "org.springframework.jdbc..",
                            "org.apache.ibatis..",
                            "jakarta.servlet..");

    /* ==================== A4 事务只能出现在 app 层 ==================== */

    @ArchTest
    static final ArchRule A4_1_transactional_methods_only_in_app =
            methods().that().areAnnotatedWith(Transactional.class)
                    .should().beDeclaredInClassesThat().resideInAPackage("..app..");

    @ArchTest
    static final ArchRule A4_2_transactional_classes_only_in_app =
            classes().that().areAnnotatedWith(Transactional.class)
                    .should().resideInAPackage("..app..")
                    // 当前所有服务都把 @Transactional 打在方法上（方法级粒度更准），
                    // 因此本规则在类级别暂时没有匹配对象。ArchUnit 默认会把"空匹配"判为失败，
                    // 这里显式允许空匹配：真正生效的是 A4_1（方法级）。
                    // 一旦有人写类级 @Transactional，本规则立即开始校验。
                    .allowEmptyShould(true);

    /* ==================== A5 core 内部：禁止跨域直接引用其他域的 infra ==================== */

    @ArchTest
    static final ArchRule A5_1_party_infra_is_private =
            crossDomainInfraRule("party");

    @ArchTest
    static final ArchRule A5_2_tenant_infra_is_private =
            crossDomainInfraRule("tenant");

    @ArchTest
    static final ArchRule A5_3_extend_infra_is_private =
            crossDomainInfraRule("extend");

    @ArchTest
    static final ArchRule A5_4_govern_infra_is_private =
            crossDomainInfraRule("govern");

    /**
     * 生成"某域的 infra 只能被本域访问"规则。
     *
     * <p>为什么不用 {@code beAccessedByClassesThat()}（更贴近原文）：
     * 反向访问规则在不同 ArchUnit 版本里 API 有差异，而"依赖方向"是等价且稳定的表达 ——
     * 跨域引用必然表现为"别的域依赖了本域的 infra 类"。规则越稳定，越不会被人以版本问题删掉。
     */
    private static ArchRule crossDomainInfraRule(String domain) {
        String[] otherDomains = java.util.Arrays.stream(new String[]{"party", "tenant", "extend", "govern"})
                .filter(d -> !d.equals(domain))
                .map(d -> "..core." + d + "..")
                .toArray(String[]::new);

        return noClasses().that().resideInAnyPackage(otherDomains)
                .should().dependOnClassesThat().resideInAPackage("..core." + domain + ".infra..");
    }

    /* ==================== A6 common 不得依赖任何业务包 ==================== */

    @ArchTest
    static final ArchRule A6_common_must_not_depend_on_business =
            noClasses().that().resideInAPackage("..orgauth.common..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..orgauth.core..", "..orgauth.org..",
                            "..orgauth.assign..", "..orgauth.authz..",
                            "..orgauth.contract..");

    /* ==================== A7 api 不得依赖 domain（Controller 不得返回实体） ==================== */

    @ArchTest
    static final ArchRule A7_api_must_not_depend_on_domain =
            noClasses().that().resideInAPackage("..api..")
                    .should().dependOnClassesThat().resideInAPackage("..domain..");

    /* ==================== A8 SDK 不得依赖服务端模块 ==================== */

    /**
     * sdk 模块尚未建（v1.1 再抽）。规则先落地：一旦有人建了 sdk 包并引用服务端，
     * 这条会立刻失败。空跑通过在这里是可接受的 —— 因为它保护的对象还不存在。
     */
    @ArchTest
    static final ArchRule A8_sdk_must_not_depend_on_server =
            noClasses().that().resideInAPackage("..orgauth.sdk..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "..orgauth.core..", "..orgauth.org..",
                            "..orgauth.assign..", "..orgauth.authz..")
                    // SDK 模块 v1.1 才建，当前工程里没有 ..orgauth.sdk.. 包。
                    // 允许空匹配，是为了让这条规则现在就能落地、且不制造一个"永远红"的构建；
                    // 一旦 SDK 建起来，规则自动生效，非法依赖立刻失败。
                    .allowEmptyShould(true);

    /* ==================== A9（追加）时态内核必须与 ORM 无关 ==================== */

    /**
     * 只有 {@code common.temporal.mybatis} 子包可以碰 MyBatis / Servlet。
     *
     * <p>这条是"换 ORM 只换一层"这个承诺的技术保证。内核一旦 import 了 MyBatis 的类型，
     * 换 jOOQ/JPA 时业务代码就必须跟着改，承诺立刻作废。
     */
    @ArchTest
    static final ArchRule A9_temporal_kernel_must_be_orm_agnostic =
            noClasses().that().resideInAPackage("..orgauth.common.temporal..")
                    .and().resideOutsideOfPackage("..orgauth.common.temporal.mybatis..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.apache.ibatis..",
                            "org.springframework.web..",
                            "jakarta.servlet..");

    /* ==================== A10（追加）domain 不得反向依赖 app / infra ==================== */

    /**
     * 规范 §2 的分层表已规定 domain 只能依赖 common，但 A3 只覆盖了框架。
     * 真正的腐化往往不是"domain 用了 Spring"，而是"domain 里为了图方便注入了 Repository 实现"。
     */
    @ArchTest
    static final ArchRule A10_domain_must_not_depend_on_app_or_infra =
            noClasses().that().resideInAPackage("..domain..")
                    .should().dependOnClassesThat().resideInAnyPackage("..app..", "..infra..");

    /* ==================== A12（追加）平台线不得依赖应用线 ==================== */

    /**
     * 《产品治理 v1.0》把工程分成两条腿：平台线 {@code platform/} 只做通用能力，
     * 应用线 {@code solutions/<customer>/} 只放配置包与外挂补丁包。
     *
     * <p>方向必须是单向的：应用线可以依赖契约与 SDK，平台线<b>不能反过来引用 solutions</b>。
     * 一旦内核里出现 {@code import solutions.acme...}，就等价于"为某个客户定制内核"，
     * 升级路径当场断掉，且这类改动在编译期完全合法、Review 时极易漏过。</p>
     *
     * <p><b>为什么现在加、即使 solutions 还不存在：</b>规则先落地，等第一个应用线试点
     * 把类放进 classpath 时立刻生效，而不是等到分叉发生后才补规则。</p>
     */
    @ArchTest
    static final ArchRule A12_platform_must_not_depend_on_solutions =
            noClasses().that().resideInAPackage("com.orgauth..")
                    .should().dependOnClassesThat().resideInAPackage("solutions..")
                    .because("平台线只做通用能力：内核引用 solutions 即客户定制，升级路径断裂（产品治理 v1.0）");

    /* ==================== A13（追加）应用线只能依赖契约与 SDK ==================== */

    /**
     * 应用线的接入面只有两个：{@code com.orgauth.contract..}（契约）与
     * {@code com.orgauth.sdk..}（SDK）。不得依赖内核 {@code infra} / {@code domain} / {@code app}，
     * 否则客户包就"看见"了 Mapper 与实体，隔离形同虚设，且内核一改就砸客户包。
     *
     * <p><b>空跑通过是可接受的</b>：当前 classpath 没有 {@code solutions..} 的类，
     * 规则用 {@code allowEmptyShould(true)} 放过；一旦应用线代码进入构建，
     * 规则自动开始校验，非法依赖立刻失败。这与 A8 的取舍一致。</p>
     *
     * <p>白名单里保留 {@code java..} / {@code javax..}：JDK 基础类型不是内核依赖。
     * 其余一律不放行——包括 Spring 与 MyBatis，应用线要用框架能力，应通过 SPI 契约获得。</p>
     */
    @ArchTest
    static final ArchRule A13_solutions_may_only_depend_on_contract_and_sdk =
            classes().that().resideInAPackage("solutions..")
                    .should().onlyDependOnClassesThat().resideInAnyPackage(
                            "solutions..",
                            "com.orgauth.contract..",
                            "com.orgauth.sdk..",
                            // ADR-014 L2：扩展包实现 SPI 的唯一入口就是契约包本身。
                            // 它零依赖（不含 Spring/MyBatis/内核类），因此列入白名单不会
                            // 打开"客户代码看见内核"的口子——这正是把 SPI 独立成模块的理由。
                            "com.orgauth.spi..",
                            "java..",
                            "javax..")
                    .allowEmptyShould(true)
                    .because("应用线只能通过 L1 配置与 L2 扩展点接入：不得依赖内核 infra/domain/app，禁止改内核或 fork 内核");
}
