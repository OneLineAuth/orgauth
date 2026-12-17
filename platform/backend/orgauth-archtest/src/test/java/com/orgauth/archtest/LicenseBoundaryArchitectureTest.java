package com.orgauth.archtest;

import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * P0-1：许可实现（{@code com.orgauth.license..}）只能被自己引用。
 *
 * <p>开源核心只允许依赖 {@code com.orgauth.spi.LicensePort}；任何核心类直连
 * {@code com.orgauth.license.*} 都意味着“社区版离不开商业 jar”，必须构建失败。</p>
 *
 * <p>本类不排除测试类：规则要同时覆盖 main 与 test 的字节码。
 * 反例自测放在 {@code com.acme.archtest} 包，避免测试代码自己引用
 * {@code com.orgauth.license} 而触发本规则。</p>
 */
@AnalyzeClasses(packages = "com.orgauth")
class LicenseBoundaryArchitectureTest {

    @ArchTest
    static final ArchRule 只有_license_模块可以引用许可实现 =
            noClasses().that().resideOutsideOfPackages("com.orgauth.license..")
                    .should().dependOnClassesThat().resideInAPackage("com.orgauth.license..")
                    .because("许可实现属商业版；开源核心只能依赖 com.orgauth.spi.LicensePort");
}
