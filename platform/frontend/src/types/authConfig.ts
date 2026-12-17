/**
 * 控制台运行时认证配置（v1.6）
 *
 * 唯一来源：`GET /api/v1/system/auth-config`（免鉴权，登录页渲染前读取）。
 *
 * **为什么不再是构建期变量**：同一个发布包要同时服务"本地账号"和"企业 IdP"
 * 两类客户；模式一旦被打进 JS，客户部署后只能重新构建才能改。
 */
export type AuthMode = 'local' | 'oidc'

export interface OidcRuntimeConfig {
  authorize_url: string
  client_id: string
  redirect_uri: string
  scope: string
  logout_url: string
  /**
   * 令牌端点。任务给定的 5 个字段之外补充：没有它无法完成授权码换令牌。
   * OIDC 待接入阶段允许为空，前端只做提示，不抛底层异常。
   */
  token_url: string
}

export interface AuthConfig {
  auth_mode: AuthMode
  oidc: OidcRuntimeConfig
  /** 是否开放演示环境「一键登录」；由后端 ORGAUTH_ADMIN_AUTH_DEMO_LOGIN_ENABLED 决定，默认 false */
  demo_login_enabled: boolean
}

/**
 * 接口失败时的回落值：未配置 = 本地账号模式（与后端默认一致）。
 * 宁可显示账号密码表单，也不能默认跳一个可能不存在的企业 IdP。
 */
export const DEFAULT_AUTH_CONFIG: AuthConfig = {
  auth_mode: 'local',
  demo_login_enabled: false,
  oidc: {
    authorize_url: '',
    client_id: '',
    redirect_uri: '',
    scope: '',
    logout_url: '',
    token_url: ''
  }
}

/** 企业 IdP 登录需要安全上下文（HTTPS 或 localhost）；这是给用户看的统一文案。 */
export const HTTPS_REQUIRED_MESSAGE =
  '当前为 HTTP 非安全上下文，企业 IdP 登录需要 HTTPS；请改用本地账号登录或启用 HTTPS'
