package com.orgauth.common.branding;

/**
 * 控制台运行时认证配置（v1.6）。
 *
 * <p><b>为什么放在后端</b>：认证模式属于"这个部署卖给谁"的部署级信息，必须在
 * <b>同一个发布包</b>里按客户切换。构建期变量（原 {@code VITE_AUTH_MODE}）把模式
 * 焊死在 JS 里，一个包无法同时服务本地账号客户与企业 IdP 客户。</p>
 *
 * <p><b>JSON 字段</b>：全局 Jackson 使用 SNAKE_CASE，故序列化为
 * {@code auth_mode}、{@code oidc.authorize_url} 等；前端类型与之一一对应。</p>
 *
 * <p><b>当前边界</b>：OIDC 适配尚未接入网关/令牌交换，本版只负责把部署方配置的
 * 端点与客户端信息下发给前端；未配置的字段返回空串，前端据此给出明确提示，
 * 不做"假装支持"。</p>
 *
 * @param authMode {@code local} 或 {@code oidc}；默认 local
 * @param oidc     OIDC 客户端参数；local 模式下各字段为空串
 * @param demoLoginEnabled 是否开放演示环境「一键登录」（默认 false；仅公开体验站开启）
 */
public record AuthConfig(String authMode, Oidc oidc, boolean demoLoginEnabled) {

    /** 兼容旧调用方（2 参构造）：一键登录默认关闭。 */
    public AuthConfig(String authMode, Oidc oidc) {
        this(authMode, oidc, false);
    }

    public static final String MODE_LOCAL = "local";
    public static final String MODE_OIDC = "oidc";

    /**
     * OIDC 客户端参数。
     *
     * <p>{@code tokenUrl} 在任务给定的 5 个字段之外补充：现有 {@code OidcAdapter}
     * 需要用授权码换令牌，没有令牌端点就无法完成回调。OIDC 真正接入前该字段
     * 允许为空，前端会明确报"企业 IdP 尚未配置"，而不是抛出底层异常。</p>
     */
    public record Oidc(
            String authorizeUrl,
            String clientId,
            String redirectUri,
            String scope,
            String logoutUrl,
            String tokenUrl
    ) {
        public static final Oidc EMPTY = new Oidc("", "", "", "", "", "");
    }
}
