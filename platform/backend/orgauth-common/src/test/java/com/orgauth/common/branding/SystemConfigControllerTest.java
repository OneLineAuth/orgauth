package com.orgauth.common.branding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接口契约（v1.5 P2/P3）：字段名必须与接口定义逐字一致。
 *
 * <p>直接对 controller 返回值做序列化断言，而不是只断言 Java 对象：
 * 前端看到的是 JSON 键，命名策略配错时 Java 断言仍然会绿。</p>
 */
class SystemConfigControllerTest {

    private static final ObjectMapper SNAKE = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    @Test
    void brandingEndpointExposesTheFrozenFieldNames() throws Exception {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("ORGAUTH_BRAND_PRODUCT_NAME", "验收产品名")
                .withProperty("ORGAUTH_BRAND_THEME_PRIMARY", "#0f766e")
                .withProperty("ORGAUTH_BRAND_FOOTER_TEXT", "验收页脚")
                .withProperty("ORGAUTH_BRAND_DEMO_NOTICE", "演示环境：数据每天 03:00 自动重置，请勿录入真实数据。");
        BrandingService brandingService = new BrandingService(
                environment, new BrandingProperties(),
                new DefaultListableBeanFactory().getBeanProvider(BrandingManifestSource.class));
        UiConfigService uiConfigService = new UiConfigService(environment, new ObjectMapper());
        SystemConfigController controller = new SystemConfigController(
                brandingService, uiConfigService, authConfigService(environment));

        var response = controller.branding();
        String json = SNAKE.writeValueAsString(response);

        assertThat(response.code()).isEqualTo("OK");
        assertThat(response.data().productName()).isEqualTo("验收产品名");
        assertThat(json).contains("\"product_name\":\"验收产品名\"");
        assertThat(json).contains("\"logo_url\"");
        assertThat(json).contains("\"theme_primary\":\"#0f766e\"");
        assertThat(json).contains("\"login_title\"");
        assertThat(json).contains("\"login_subtitle\"");
        assertThat(json).contains("\"footer_text\":\"验收页脚\"");
        assertThat(json).contains("\"favicon_url\"");
        assertThat(json).contains("\"demo_notice\":\"演示环境：数据每天 03:00 自动重置，请勿录入真实数据。\"");
    }

    @Test
    void authConfigDefaultsToLocalWhenNothingConfigured() throws Exception {
        MockEnvironment environment = new MockEnvironment();
        SystemConfigController controller = new SystemConfigController(
                new BrandingService(environment, new BrandingProperties(),
                        new DefaultListableBeanFactory().getBeanProvider(BrandingManifestSource.class)),
                new UiConfigService(environment, new ObjectMapper()), authConfigService(environment));

        var response = controller.authConfig();
        String json = SNAKE.writeValueAsString(response);

        assertThat(response.code()).isEqualTo("OK");
        assertThat(response.data().authMode()).isEqualTo("local");
        assertThat(json).contains("\"auth_mode\":\"local\"");
        assertThat(json).contains("\"oidc\"");
        assertThat(json).contains("\"authorize_url\":\"\"");
        assertThat(json).contains("\"client_id\":\"\"");
        assertThat(json).contains("\"redirect_uri\":\"\"");
        assertThat(json).contains("\"logout_url\":\"\"");
    }

    @Test
    void authConfigIsServedAtTheDocumentedHttpPath() throws Exception {
        MockEnvironment environment = new MockEnvironment();
        SystemConfigController controller = new SystemConfigController(
                new BrandingService(environment, new BrandingProperties(),
                        new DefaultListableBeanFactory().getBeanProvider(BrandingManifestSource.class)),
                new UiConfigService(environment, new ObjectMapper()), authConfigService(environment));

        // 真实 HTTP 路径：类级 /api/v1/system + 方法级 /auth-config。
        // 只断言 Controller 返回值不够——路径写错时 Java 断言仍然会绿。
        // 同时挂载生产同款的 SNAKE_CASE ObjectMapper，证明前端拿到的是 auth_mode 而不是 authMode。
        var converter = new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(SNAKE);
        MockMvcBuilders.standaloneSetup(controller).setMessageConverters(converter).build()
                .perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/system/auth-config"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.data.auth_mode").value("local"));
    }

    @Test
    void authConfigExposesOidcFieldsWhenAdminModeIsOidc() throws Exception {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("ORGAUTH_ADMIN_AUTH_MODE", "OIDC")
                .withProperty("ORGAUTH_OIDC_AUTHORIZE_URL", "https://idp.example.com/authorize")
                .withProperty("ORGAUTH_OIDC_TOKEN_URL", "https://idp.example.com/token")
                .withProperty("ORGAUTH_OIDC_CLIENT_ID", "orgauth-console")
                .withProperty("ORGAUTH_OIDC_REDIRECT_URI", "https://console.example.com/auth/callback")
                .withProperty("ORGAUTH_OIDC_SCOPE", "openid profile email")
                .withProperty("ORGAUTH_OIDC_LOGOUT_URL", "https://idp.example.com/logout");
        SystemConfigController controller = new SystemConfigController(
                new BrandingService(environment, new BrandingProperties(),
                        new DefaultListableBeanFactory().getBeanProvider(BrandingManifestSource.class)),
                new UiConfigService(environment, new ObjectMapper()), authConfigService(environment));

        String json = SNAKE.writeValueAsString(controller.authConfig());

        assertThat(controller.authConfig().data().authMode()).isEqualTo("oidc");
        assertThat(json).contains("\"auth_mode\":\"oidc\"");
        assertThat(json).contains("\"authorize_url\":\"https://idp.example.com/authorize\"");
        assertThat(json).contains("\"token_url\":\"https://idp.example.com/token\"");
        assertThat(json).contains("\"client_id\":\"orgauth-console\"");
        assertThat(json).contains("\"redirect_uri\":\"https://console.example.com/auth/callback\"");
        assertThat(json).contains("\"scope\":\"openid profile email\"");
        assertThat(json).contains("\"logout_url\":\"https://idp.example.com/logout\"");
    }

    /** 与控制器构造保持一致的最小服务；测试只关心环境变量到 JSON 的映射。 */
    private static AuthConfigService authConfigService(MockEnvironment environment) {
        return new AuthConfigService(environment, new com.orgauth.common.web.AdminAuthProperties());
    }

    @Test
    void uiConfigEndpointExposesPagesAndSnakeCaseKeys() throws Exception {
        MockEnvironment environment = new MockEnvironment();
        UiConfigService uiConfigService = new UiConfigService(environment, new ObjectMapper());
        SystemConfigController controller = new SystemConfigController(
                new BrandingService(environment, new BrandingProperties(),
                        new DefaultListableBeanFactory().getBeanProvider(BrandingManifestSource.class)),
                uiConfigService, authConfigService(environment));

        String json = SNAKE.writeValueAsString(controller.uiConfig());

        assertThat(json).contains("\"pages\"");
        assertThat(json).contains("\"list_columns\"");
        assertThat(json).contains("\"role_scope_type\"");
        assertThat(controller.uiConfig().data().pages().get("role").fields().get("role_code"))
                .isEqualTo("角色编码");
    }
}
