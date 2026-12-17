package com.acme.archtest;

import com.acme.leak.LeakyLicenseFixture;
import com.orgauth.license.LeakTarget;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-1 反例自测：证明“核心不得依赖许可实现”的规则不是空跑。
 *
 * <p>用 {@code com.acme.leak.LeakyLicenseFixture}（故意依赖 {@code com.orgauth.license.LeakTarget}）
 * 单独导入并执行规则，必须抛 AssertionError。包名放在 {@code com.orgauth} 之外，
 * 不会被主规则的 {@code @AnalyzeClasses} 扫到。</p>
 */
class LicenseBoundaryNegativeTest {

    @Test
    void 规则必须能红() {
        JavaClasses classes = new ClassFileImporter()
                .importClasses(LeakTarget.class, LeakyLicenseFixture.class);
        ArchRule rule = noClasses().that().resideOutsideOfPackages("com.orgauth.license..")
                .should().dependOnClassesThat().resideInAPackage("com.orgauth.license..");

        AssertionError error = assertThrows(AssertionError.class, () -> rule.check(classes));
        assertTrue(error.getMessage().contains("com.orgauth.license"),
                "失败信息必须指向商业版包，实际：" + error.getMessage());
    }
}
