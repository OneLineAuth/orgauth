package com.orgauth.common.branding;

import com.orgauth.common.web.AdminAuthProperties;
import org.springframework.core.env.Environment;

/**
 * 把部署级环境变量解析成控制台运行时认证配置。
 *
 * <p><b>为什么每次请求都解析</b>：与白标一致——本版明确不做热更新，"改配置重启"
 * 必须生效；缓存只会让运维怀疑配置没读到。</p>
 *
 * <p><b>模式映射</b>：{@code ORGAUTH_ADMIN_AUTH_MODE=oidc} → {@code auth_mode=oidc}；
 * 其余值（未配置、dev、gateway、local）→ {@code auth_mode=local}。控制台只区分
 * "账号密码表单"与"跳企业 IdP"两种渲染，网关/dev 的鉴权语义由后端过滤器负责，
 * 不在这里另造第三、第四种前端模式。</p>
 *
 * <p>所有 OIDC 字段未配置时返回空串，不抛异常：接口必须永远可用，否则登录页
 * 会因为一个可选集成没配而白屏。</p>
 */
public class AuthConfigService {

    /** 复用已有的管理端认证模式配置，不新增第二套模式开关。 */
    public static final String ENV_AUTH_MODE = "ORGAUTH_ADMIN_AUTH_MODE";

    public static final String ENV_OIDC_AUTHORIZE_URL = "ORGAUTH_OIDC_AUTHORIZE_URL";
    public static final String ENV_OIDC_CLIENT_ID = "ORGAUTH_OIDC_CLIENT_ID";
    public static final String ENV_OIDC_REDIRECT_URI = "ORGAUTH_OIDC_REDIRECT_URI";
    public static final String ENV_OIDC_SCOPE = "ORGAUTH_OIDC_SCOPE";
    public static final String ENV_OIDC_LOGOUT_URL = "ORGAUTH_OIDC_LOGOUT_URL";
    public static final String ENV_OIDC_TOKEN_URL = "ORGAUTH_OIDC_TOKEN_URL";
    /** 演示环境一键登录开关（默认关闭；仅公开体验站开启）。 */
    public static final String ENV_DEMO_LOGIN_ENABLED = "ORGAUTH_ADMIN_AUTH_DEMO_LOGIN_ENABLED";

    private final Environment environment;
    private final AdminAuthProperties adminAuthProperties;

    public AuthConfigService(Environment environment, AdminAuthProperties adminAuthProperties) {
        this.environment = environment;
        this.adminAuthProperties = adminAuthProperties;
    }

    public AuthConfig resolve() {
        String mode = resolveMode();
        return new AuthConfig(mode, resolveOidc(), resolveDemoLoginEnabled(mode));
    }

    /**
     * 一键登录仅在「本地账号模式 + 显式开启 + 本地管理员凭据齐备」时下发；
     * 任一条件不满足就返回 false，登录页不显示按钮（点了也必然失败，不该出现）。
     */
    private boolean resolveDemoLoginEnabled(String mode) {
        if (!AuthConfig.MODE_LOCAL.equals(mode)) {
            return false;
        }
        boolean enabled;
        String raw = value(ENV_DEMO_LOGIN_ENABLED);
        if (!raw.isEmpty()) {
            enabled = "true".equalsIgnoreCase(raw);
        } else {
            enabled = adminAuthProperties != null && adminAuthProperties.isDemoLoginEnabled();
        }
        if (!enabled || adminAuthProperties == null) {
            return false;
        }
        return !trimToEmpty(adminAuthProperties.getLocalUsername()).isEmpty()
                && !trimToEmpty(adminAuthProperties.getLocalPassword()).isEmpty()
                && !trimToEmpty(adminAuthProperties.getLocalTenant()).isEmpty()
                && !trimToEmpty(adminAuthProperties.getLocalParty()).isEmpty();
    }

    private String resolveMode() {
        String raw = value(ENV_AUTH_MODE);
        if (raw.isEmpty() && adminAuthProperties != null) {
            raw = trimToEmpty(adminAuthProperties.getMode());
        }
        return AuthConfig.MODE_OIDC.equalsIgnoreCase(raw) ? AuthConfig.MODE_OIDC : AuthConfig.MODE_LOCAL;
    }

    private AuthConfig.Oidc resolveOidc() {
        return new AuthConfig.Oidc(
                value(ENV_OIDC_AUTHORIZE_URL),
                value(ENV_OIDC_CLIENT_ID),
                value(ENV_OIDC_REDIRECT_URI),
                value(ENV_OIDC_SCOPE),
                value(ENV_OIDC_LOGOUT_URL),
                value(ENV_OIDC_TOKEN_URL));
    }

    private String value(String key) {
        String fromEnv = environment == null ? null : environment.getProperty(key);
        return trimToEmpty(fromEnv);
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
