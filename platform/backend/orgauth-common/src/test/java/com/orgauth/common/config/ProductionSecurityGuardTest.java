package com.orgauth.common.config;

import com.orgauth.common.web.AdminAuthProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 生产闸门行为测试（A3）。
 *
 * <p>重点不在"能不能抛异常"，而在<b>边界</b>：本地 dev 不能被误伤，
 * 生产必须有明确、可执行的修复提示。</p>
 */
class ProductionSecurityGuardTest {

    private static AdminAuthProperties props(String mode, boolean requireApiKey,
                                             String gatewaySecret, String tokenSecret, String apiKey) {
        AdminAuthProperties p = new AdminAuthProperties();
        p.setMode(mode);
        p.setCheckRequireApiKey(requireApiKey);
        p.setGatewaySecret(gatewaySecret);
        p.setTokenSecret(tokenSecret);
        p.setCheckApiKey(apiKey);
        return p;
    }

    private static MockEnvironment env(String... profiles) {
        MockEnvironment e = new MockEnvironment();
        if (profiles.length > 0) {
            e.setActiveProfiles(profiles);
        }
        return e;
    }

    @Test
    @DisplayName("生产 + dev 模式：拒绝启动，并给出改法")
    void prodWithDevModeFails() {
        AdminAuthProperties p = props("dev", true, "", "", "k");
        assertThatThrownBy(() -> new ProductionSecurityGuard(env("prod"), p).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不能是 dev")
                .hasMessageContaining("ORGAUTH_ADMIN_AUTH_MODE");
    }

    @Test
    @DisplayName("生产 + /check 未强制 API Key：拒绝启动")
    void prodWithoutApiKeyFails() {
        AdminAuthProperties p = props("gateway", false, "gw-secret", "", "");
        assertThatThrownBy(() -> new ProductionSecurityGuard(env("prod"), p).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未强制 API Key");
    }

    @Test
    @DisplayName("生产 + gateway + 密钥齐备：放行")
    void prodProperlyConfiguredPasses() {
        AdminAuthProperties p = props("gateway", true, "gw-secret", "", "api-key");
        assertThatCode(() -> new ProductionSecurityGuard(env("prod"), p).afterPropertiesSet())
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("profile 写作 production 也识别为生产")
    void productionAliasAlsoChecked() {
        AdminAuthProperties p = props("dev", false, "", "", "");
        assertThatThrownBy(() -> new ProductionSecurityGuard(env("production"), p).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("本地 dev（无 prod profile）不受影响，保持开箱可跑")
    void localDevUnaffected() {
        AdminAuthProperties p = props("dev", false, "", "", "");
        assertThatCode(() -> new ProductionSecurityGuard(env("local"), p).afterPropertiesSet())
                .doesNotThrowAnyException();
        assertThatCode(() -> new ProductionSecurityGuard(env(), p).afterPropertiesSet())
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("gateway 缺共享密钥：任何环境都拒绝（等于不校验）")
    void gatewayWithoutSecretFailsAnywhere() {
        AdminAuthProperties p = props("gateway", false, "", "", "");
        assertThatThrownBy(() -> new ProductionSecurityGuard(env("local"), p).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gateway-secret");
    }

    @Test
    @DisplayName("local 缺 Token 密钥：拒绝（否则管理员令牌可伪造）")
    void localWithoutTokenSecretFails() {
        AdminAuthProperties p = props("local", false, "", "", "");
        assertThatThrownBy(() -> new ProductionSecurityGuard(env("local"), p).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("token-secret");
    }

    @Test
    @DisplayName("要求 API Key 但密钥为空：拒绝（服务能起但业务全不可用）")
    void requireApiKeyButBlankFails() {
        AdminAuthProperties p = props("dev", true, "", "", "");
        assertThatThrownBy(() -> new ProductionSecurityGuard(env("local"), p).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("check-api-key");
    }

    @Test
    @DisplayName("多项违规时一次性列全，不让人修一项重启一次")
    void reportsAllViolationsAtOnce() {
        AdminAuthProperties p = props("dev", false, "", "", "");
        assertThatThrownBy(() -> new ProductionSecurityGuard(env("prod"), p).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("2 项不安全配置");
    }
}
