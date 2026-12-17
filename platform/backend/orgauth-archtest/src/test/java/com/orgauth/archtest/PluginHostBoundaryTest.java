package com.orgauth.archtest;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * v1.5 P1 / G8：插件宿主与插件都不得反向依赖平台内部。
 *
 * <p>插件包不在编译期 classpath 上，ArchUnit 扫不到；对插件的禁止项由
 * {@code orgauth-plugin-host} 的字节码扫描在加载前强制（Controller / infra·domain / DDL）。
 * 本类负责另一半：<b>宿主自身</b>只能依赖 SPI/contract，不得知道 authz/core/org/assign 的内部结构，
 * 否则"插件隔离"会从宿主这里漏回去。</p>
 */
@AnalyzeClasses(
        packages = "com.orgauth.plugin",
        importOptions = ImportOption.DoNotIncludeTests.class)
class PluginHostBoundaryTest {

    /** 插件宿主不得依赖业务模块内部包（authz/core/org/assign/common）。 */
    @ArchTest
    static final ArchRule hostMustNotDependOnBusinessInternals = noClasses()
            .that().resideInAPackage("com.orgauth.plugin..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "com.orgauth.authz..",
                    "com.orgauth.core..",
                    "com.orgauth.org..",
                    "com.orgauth.assign..",
                    "com.orgauth.common..",
                    "com.orgauth.test..")
            .because("宿主一旦知道业务内部结构，插件隔离边界就已经失守");

    /** 插件宿主不得依赖 Spring Web（宿主不注册 Controller）。 */
    @ArchTest
    static final ArchRule hostMustNotDependOnSpringWeb = noClasses()
            .that().resideInAPackage("com.orgauth.plugin..")
            .should().dependOnClassesThat().resideInAPackage("org.springframework.web..")
            .because("插件不得注册 Controller，宿主也不该引入 Web 绑定");

    /** 插件宿主不得依赖业务 ORM / JDBC：插件不得执行 DDL。 */
    @ArchTest
    static final ArchRule hostMustNotDependOnOrm = noClasses()
            .that().resideInAPackage("com.orgauth.plugin..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "org.apache.ibatis..",
                    "org.mybatis..",
                    "javax.sql..",
                    "java.sql..")
            .because("插件禁止 DDL：宿主不得为插件提供数据库入口");
}
