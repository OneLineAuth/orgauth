package com.orgauth.common.config;

import com.orgauth.common.web.AdminAuthProperties;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import java.util.ArrayList;
import java.util.List;

/**
 * 生产环境启动闸门（轨道 A · A3）。
 *
 * <p><b>为什么需要它</b>：管理端认证默认是 {@code dev} 模式，而 dev 模式的语义是
 * "直接信任请求头 {@code X-Tenant-Id} / {@code X-Actor-Id}"。RLS 又恰好按
 * {@code app.current_tenant} 生效——两者叠加的结果是：<b>任何能连到端口的人，改一个
 * header 就能以任意租户身份读写</b>。这不是"配置不佳"，是"合法越权"。</p>
 *
 * <p>同理，{@code /check} 默认不要求 API Key。若带着这两项默认值上生产，安全扫描
 * 第一次就会挂，而且没人会注意到——因为服务看起来一切正常。</p>
 *
 * <p><b>为什么是"拒绝启动"而不是打警告</b>：警告会被日志淹没。生产环境带一个已知的
 * 越权入口继续运行，比启动失败危险得多。宁可让发布失败一次，也不要带着洞上线。</p>
 *
 * <p><b>为什么不提供关闭开关</b>：一旦留了 {@code allow-insecure} 之类的口子，它最终一定会
 * 出现在生产配置里。要绕过本闸门，只能改认证模式本身——那是一个有意识、可审计的动作。</p>
 *
 * <p>触发条件（profile 含 {@code prod} 或 {@code production}）：</p>
 * <ul>
 *   <li>mode = dev → 违规</li>
 *   <li>/check 未强制 API Key → 违规</li>
 * </ul>
 * <p>与 profile 无关的通用校验：gateway 模式缺共享密钥、local 模式缺 Token 密钥、
 * 要求 API Key 但密钥为空——这三种都属于"配了但等于没配"。</p>
 *
 * @see com.orgauth.common.web.AdminAuthFilter
 * @see com.orgauth.common.web.CheckApiKeyFilter
 */
public class ProductionSecurityGuard implements InitializingBean {

    /** 视为生产环境的 profile 名。 */
    private static final Profiles PROD_PROFILES = Profiles.of("prod", "production");

    private final Environment environment;
    private final AdminAuthProperties properties;

    public ProductionSecurityGuard(Environment environment, AdminAuthProperties properties) {
        this.environment = environment;
        this.properties = properties;
    }

    @Override
    public void afterPropertiesSet() {
        List<String> violations = new ArrayList<>();

        boolean prod = environment.acceptsProfiles(PROD_PROFILES);
        String mode = properties.getMode() == null ? "dev" : properties.getMode().trim().toLowerCase();

        if (prod && "dev".equals(mode)) {
            violations.add("生产环境（profile=prod）管理端认证模式不能是 dev。"
                    + "dev 直接信任 X-Tenant-Id / X-Actor-Id，配合按该 header 生效的 RLS，"
                    + "等于任何人都能以任意租户身份读写。"
                    + " 修复：ORGAUTH_ADMIN_AUTH_MODE=gateway（推荐），或 local。");
        }
        if (prod && !properties.isCheckRequireApiKey()) {
            violations.add("生产环境 /check 未强制 API Key（check-require-api-key=false）。"
                    + "任何能连到端口的人都能任意调用判定接口、并往判定日志里写脏数据（北极星指标会失真）。"
                    + " 修复：ORGAUTH_CHECK_REQUIRE_API_KEY=true 并配置 ORGAUTH_CHECK_API_KEY。");
        }
        if ("gateway".equals(mode) && isBlank(properties.getGatewaySecret())) {
            violations.add("认证模式为 gateway，但 gateway-secret 为空。"
                    + "网关模式靠共享密钥辨识「可信网关」，密钥为空等于不做任何校验。"
                    + " 修复：配置 ORGAUTH_ADMIN_GATEWAY_SECRET。");
        }
        if ("local".equals(mode) && isBlank(properties.getTokenSecret())) {
            violations.add("认证模式为 local，但 token-secret 为空。"
                    + "本地管理员 Token 用 HMAC 签发，密钥为空等于任何人都能伪造管理员令牌。"
                    + " 修复：配置 ORGAUTH_ADMIN_TOKEN_SECRET。");
        }
        if (properties.isCheckRequireApiKey() && isBlank(properties.getCheckApiKey())) {
            violations.add("check-require-api-key=true，但 check-api-key 为空。"
                    + "这会让所有 /check 调用被 fail-closed 拒绝——服务能启动，但业务全不可用。"
                    + " 修复：配置 ORGAUTH_CHECK_API_KEY，或关闭 check-require-api-key。");
        }

        if (violations.isEmpty()) {
            return;
        }

        StringBuilder sb = new StringBuilder(512);
        sb.append("\n================ OrgAuth启动闸门：拒绝启动 ================\n");
        sb.append("检测到 ").append(violations.size()).append(" 项不安全配置：\n");
        for (int i = 0; i < violations.size(); i++) {
            sb.append("  ").append(i + 1).append(") ").append(violations.get(i)).append('\n');
        }
        sb.append("依据：docs/管理端认证配置_v1.0.md、ADR-011。");
        sb.append("本闸门不提供关闭开关——要启动，请改认证配置本身。\n");
        sb.append("========================================================\n");
        throw new IllegalStateException(sb.toString());
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
