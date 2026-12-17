/**
 * 认证运行时配置（模块级单例）
 *
 * 为什么需要它而不是直接读 Pinia：
 *  - `auth/idp.ts` 与 `stores/auth.ts` 都可能早于登录页创建，而 Pinia store 之间的
 *    循环依赖会让打包/初始化顺序变得脆弱；
 *  - 这里只保存"已解析的运行时配置"，由 `stores/authConfig.ts` 在接口返回后写入。
 *
 * 任何地方都不再读 `import.meta.env.VITE_AUTH_MODE`。
 */
import { DEFAULT_AUTH_CONFIG, type AuthConfig } from '@/types'

let current: AuthConfig = DEFAULT_AUTH_CONFIG

export function setRuntimeAuthConfig(config: AuthConfig | null | undefined): void {
  current = normalizeAuthConfig(config)
}

export function getRuntimeAuthConfig(): AuthConfig {
  return current
}

/** 未配置/异常时一律回落到 local，避免把本地客户送到不存在的 IdP。 */
export function normalizeAuthConfig(config: AuthConfig | null | undefined): AuthConfig {
  if (!config) return DEFAULT_AUTH_CONFIG
  const mode = config.auth_mode === 'oidc' ? 'oidc' : 'local'
  const oidc = config.oidc ?? DEFAULT_AUTH_CONFIG.oidc
  return {
    auth_mode: mode,
    demo_login_enabled: Boolean(config.demo_login_enabled),
    oidc: {
      authorize_url: oidc.authorize_url ?? '',
      client_id: oidc.client_id ?? '',
      redirect_uri: oidc.redirect_uri ?? '',
      scope: oidc.scope ?? '',
      logout_url: oidc.logout_url ?? '',
      token_url: oidc.token_url ?? ''
    }
  }
}

/** 当前是否本地账号模式（运行时判定，不是构建期常量）。 */
export function isLocalAuthMode(): boolean {
  return getRuntimeAuthConfig().auth_mode !== 'oidc'
}

/** 当前是否 OIDC 模式。 */
export function isOidcAuthMode(): boolean {
  return getRuntimeAuthConfig().auth_mode === 'oidc'
}

/**
 * 仅开发/演示可用的假 IdP。
 *
 * 这不是第四种认证模式，而是"无后端 UI 演示"的开发工具：生产构建里
 * `import.meta.env.DEV` 恒为 false，因此发布包不可能进入 mock 分支。
 * 原 `VITE_AUTH_MODE=mock` 已废弃，场景脚本改用独立的 `VITE_DEV_MOCK_AUTH`。
 */
export function isDevMockAuth(): boolean {
  return import.meta.env.DEV && import.meta.env.VITE_DEV_MOCK_AUTH === 'true'
}

/**
 * 企业 IdP 的 PKCE 依赖 `crypto.subtle.digest`；而 `http://IP` 不是安全上下文，
 * 浏览器会直接不提供 `crypto.subtle`。这里只做能力探测，不调用 crypto。
 */
export function isSecureContextAvailable(): boolean {
  if (typeof window === 'undefined') return false
  if (window.isSecureContext !== true) return false
  return typeof crypto !== 'undefined' && Boolean(crypto?.subtle)
}
