package com.orgauth.common.branding;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 白标优先级（v1.5 P2）：部署级（环境变量 / 配置文件） > 插件 manifest > OrgAuth默认值。
 *
 * <p>这些断言直接对应验收："只改 ORGAUTH_BRAND_* 配置重启 → 接口返回新值"，
 * 以及"没配置时与改造前完全一致"。</p>
 */
class BrandingServiceTest {

    @Test
    void defaultsWhenNothingConfigured() {
        Branding branding = service(new MockEnvironment(), new BrandingProperties(),
                (BrandingManifestSource) null).resolve();

        assertThat(branding.productName()).isEqualTo(Branding.DEFAULT_PRODUCT_NAME);
        assertThat(branding.logoUrl()).isEmpty();
        assertThat(branding.themePrimary()).isEqualTo(Branding.DEFAULT_THEME_PRIMARY);
        assertThat(branding.loginTitle()).isEqualTo(Branding.DEFAULT_LOGIN_TITLE);
        assertThat(branding.loginSubtitle()).isEqualTo(Branding.DEFAULT_LOGIN_SUBTITLE);
        assertThat(branding.footerText()).isEqualTo(Branding.DEFAULT_FOOTER_TEXT);
        assertThat(branding.faviconUrl()).isEmpty();
        assertThat(branding.demoNotice()).isEmpty();
    }

    @Test
    void deployEnvironmentVariablesWinOverManifestAndDefaults() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("ORGAUTH_BRAND_PRODUCT_NAME", "某某集团权限中心")
                .withProperty("ORGAUTH_BRAND_THEME_PRIMARY", "#c2410c")
                .withProperty("ORGAUTH_BRAND_LOGIN_TITLE", "某某集团统一门户");
        Branding branding = service(environment, new BrandingProperties(), Map.of(
                "product_name", "插件皮肤",
                "theme_primary", "#0f766e",
                "login_title", "插件登录标题")).resolve();

        assertThat(branding.productName()).isEqualTo("某某集团权限中心");
        assertThat(branding.themePrimary()).isEqualTo("#c2410c");
        assertThat(branding.loginTitle()).isEqualTo("某某集团统一门户");
        // 未覆盖的字段继续按 manifest → 默认值回落
        assertThat(branding.loginSubtitle()).isEqualTo(Branding.DEFAULT_LOGIN_SUBTITLE);
    }

    @Test
    void deployPropertiesWinOverManifest() {
        BrandingProperties properties = new BrandingProperties();
        properties.setProductName("配置文件产品名");
        properties.setFooterText("配置文件页脚");

        Branding branding = service(new MockEnvironment(), properties, Map.of(
                "product_name", "插件皮肤",
                "footer_text", "插件页脚")).resolve();

        assertThat(branding.productName()).isEqualTo("配置文件产品名");
        assertThat(branding.footerText()).isEqualTo("配置文件页脚");
    }

    @Test
    void demoNoticeFallsBackToManifestAndDeployLevelWins() {
        Branding defaults = service(new MockEnvironment(), new BrandingProperties(),
                Map.of("demo_notice", "插件演示提示")).resolve();
        // 未配部署级时回落插件值；出厂默认（无 manifest）另行断言为空
        assertThat(defaults.demoNotice()).isEqualTo("插件演示提示");

        MockEnvironment environment = new MockEnvironment()
                .withProperty("ORGAUTH_BRAND_DEMO_NOTICE", "部署级演示提示");
        Branding branding = service(environment, new BrandingProperties(),
                Map.of("demo_notice", "插件演示提示")).resolve();
        assertThat(branding.demoNotice()).isEqualTo("部署级演示提示");
    }

    @Test
    void manifestIsUsedWhenDeployLevelLeavesFieldBlank() {
        BrandingProperties properties = new BrandingProperties();
        properties.setProductName("   ");

        Branding branding = service(new MockEnvironment(), properties, Map.of(
                "product_name", "插件皮肤",
                "logo_url", "https://cdn.example.com/logo.png",
                "login_subtitle", "插件登录说明")).resolve();

        assertThat(branding.productName()).isEqualTo("插件皮肤");
        assertThat(branding.logoUrl()).isEqualTo("https://cdn.example.com/logo.png");
        assertThat(branding.loginSubtitle()).isEqualTo("插件登录说明");
    }

    @Test
    void invalidThemeFallsBackToDefaultInsteadOfBreakingCss() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("ORGAUTH_BRAND_THEME_PRIMARY", "red; background: url(x)");
        Branding branding = service(environment, new BrandingProperties(),
                (BrandingManifestSource) null).resolve();

        assertThat(branding.themePrimary()).isEqualTo(Branding.DEFAULT_THEME_PRIMARY);
    }

    @Test
    void manifestReadFailureDoesNotFailTheEndpoint() {
        BrandingManifestSource broken = () -> {
            throw new IllegalStateException("manifest gone");
        };
        Branding branding = service(new MockEnvironment(), new BrandingProperties(), broken).resolve();

        assertThat(branding.productName()).isEqualTo(Branding.DEFAULT_PRODUCT_NAME);
    }

    private static BrandingService service(MockEnvironment environment,
                                           BrandingProperties properties,
                                           Map<String, String> manifest) {
        return service(environment, properties, manifest == null ? null : (BrandingManifestSource) () -> manifest);
    }

    private static BrandingService service(MockEnvironment environment,
                                           BrandingProperties properties,
                                           BrandingManifestSource source) {
        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        if (source != null) {
            beanFactory.registerSingleton("brandingManifestSource", source);
        }
        ObjectProvider<BrandingManifestSource> provider =
                beanFactory.getBeanProvider(BrandingManifestSource.class);
        return new BrandingService(environment, properties, provider);
    }
}
