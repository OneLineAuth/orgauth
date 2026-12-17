package com.orgauth.archtest;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import com.orgauth.authz.app.QuotaService;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * 架构守护：配额开关不得被生产代码随手打开（配额）。
 *
 * <p><b>为什么需要这条规则</b>：{@code QuotaService.disabled()} 返回一个"永远不校验"的实现。
 * 它存在的唯一理由是给**兼容构造器**用（存量测试与历史调用），
 * 但它是 {@code src/main} 里的 {@code public} 工厂——任何人图省事写一行
 * {@code QuotaService.disabled()} 就能让配额静默失效，而且**没有任何信号**：
 * 不报错、不告警、不 DENY。这与之前"忘了装配（null）"是同一个后果，只是换了张脸。</p>
 *
 * <p><b>为什么允许 {@code AuthorizationAppService} 调用</b>：它的 7 个兼容构造器需要传值。
 * 这些构造器已全部标 {@code @Deprecated(forRemoval = true)}，编译器会对新增调用点告警；
 * 本规则再把"main 里别处调用 disabled()"变成构建失败，形成双保险。</p>
 *
 * <p><b>注意"空跑通过"陷阱</b>：如果 pom 漏了 authz 依赖，本规则会因为"没有类匹配"而通过。
 * orgauth-archtest 已显式依赖 authz 模块，且这里直接引用 {@link QuotaService} 类，
 * 依赖缺失会编译失败而不是静默通过。</p>
 */
@AnalyzeClasses(
        packages = "com.orgauth",
        importOptions = ImportOption.DoNotIncludeTests.class)
class QuotaSwitchArchitectureTest {

    @ArchTest
    static final ArchRule A14_quota_disabled_only_from_authorization_app_service =
            noClasses()
                    .that().doNotHaveSimpleName("AuthorizationAppService")
                    .and().resideOutsideOfPackage("..orgauth.common..")
                    .should().callMethod(QuotaService.class, "disabled")
                    .because("QuotaService.disabled() 会让配额静默失效；生产装配必须走 "
                            + "AuthorizationAppService 的 @Autowired 构造器，"
                            + "兼容构造器已标 @Deprecated(forRemoval = true)");
}
