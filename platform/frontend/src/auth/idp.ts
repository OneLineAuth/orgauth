/**
 * IdP 适配层（OIDC 授权码 + PKCE）
 *
 * 为什么要有这一层：客户 IdP 尚未最终确认（可能是 Keycloak / Azure AD / 企业微信 / 自研 OAuth2）。
 * 控制台只依赖 `IdpAdapter` 这 4 个方法；换厂商只新增一个实现类，不动页面与 store。
 *
 * v1.6 关键变化：**认证模式与 OIDC 参数全部来自后端运行时配置**
 * （`GET /api/v1/system/auth-config`），不再读 `VITE_AUTH_MODE` / `VITE_OIDC_*`。
 * 同一个发布包因此可以按部署切换 local / oidc。
 *
 * 安全约定：
 *  - 授权码模式 + PKCE(S256)，state 与 code_verifier 都存 sessionStorage 且一次性使用；
 *  - **不在前端保存 client_secret**；令牌交换若涉及机密，应由后端代理（B-16，未冻结）。
 *    当前实现直连 IdP token endpoint，前提是该端点允许 CORS 且 client 为 public client；
 *  - **PKCE 需要安全上下文**：`http://IP` 下 `crypto.subtle` 为 undefined。
 *    进入 crypto 之前先做能力检查，失败给业务可读提示，绝不把 TypeError 抛给用户。
 */
import type { TokenSet } from '@/types'
import { HTTPS_REQUIRED_MESSAGE } from '@/types'
import {
  getRuntimeAuthConfig,
  isDevMockAuth,
  isLocalAuthMode,
  isSecureContextAvailable
} from './runtime'

const VERIFIER_KEY = 'orgauth.oidc.verifier'
const STATE_KEY = 'orgauth.oidc.state'

export interface AuthorizeParams {
  redirectUri: string
  /** 额外参数，如 prompt=login */
  extra?: Record<string, string>
}

export interface IdpAdapter {
  /** 生成授权跳转 URL（内部会生成并暂存 state / PKCE verifier） */
  authorize(params: AuthorizeParams): Promise<string>
  /** 用授权码换令牌；同时校验 state，防 CSRF/重放 */
  exchangeCode(code: string, state: string, redirectUri: string): Promise<TokenSet>
  /** 静默刷新 */
  refresh(refreshToken: string): Promise<TokenSet>
  /** 登出 URL（若无单点登出则返回空串，由页面本地清理） */
  buildLogoutUrl(): string
}

function requireSecureContext(): void {
  if (!isSecureContextAvailable()) {
    throw new Error(HTTPS_REQUIRED_MESSAGE)
  }
}

function randomString(bytes = 32): string {
  // 调用方必须先过 requireSecureContext；这里的防御只兜住被绕过的情况。
  requireSecureContext()
  const arr = new Uint8Array(bytes)
  crypto.getRandomValues(arr)
  return base64Url(arr)
}

function base64Url(bytes: Uint8Array): string {
  let str = ''
  for (const b of bytes) str += String.fromCharCode(b)
  return btoa(str).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}

async function challengeOf(verifier: string): Promise<string> {
  requireSecureContext()
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(verifier))
  return base64Url(new Uint8Array(digest))
}

function oidcConfig() {
  return getRuntimeAuthConfig().oidc
}

function requireOidcConfigured(): void {
  const cfg = oidcConfig()
  if (!cfg.authorize_url || !cfg.client_id) {
    throw new Error(
      '企业 IdP 尚未配置（缺少 ORGAUTH_OIDC_AUTHORIZE_URL / ORGAUTH_OIDC_CLIENT_ID），请联系系统管理员'
    )
  }
}

/** 标准 OIDC（Keycloak / Azure AD / Okta 等） */
export class OidcAdapter implements IdpAdapter {
  async authorize({ redirectUri, extra }: AuthorizeParams): Promise<string> {
    // 顺序很重要：先给配置/HTTPS 提示，再碰 crypto。HTTP 下 crypto.subtle 不存在，
    // 直接 digest 会得到 "Cannot read properties of undefined (reading 'digest')"。
    requireOidcConfigured()
    requireSecureContext()
    const cfg = oidcConfig()

    const verifier = randomString(48)
    const challenge = await challengeOf(verifier)
    const state = randomString(16)
    sessionStorage.setItem(VERIFIER_KEY, verifier)
    sessionStorage.setItem(STATE_KEY, state)

    const url = new URL(cfg.authorize_url)
    url.searchParams.set('response_type', 'code')
    url.searchParams.set('client_id', cfg.client_id)
    url.searchParams.set('redirect_uri', cfg.redirect_uri || redirectUri)
    url.searchParams.set('scope', cfg.scope || 'openid profile')
    url.searchParams.set('state', state)
    url.searchParams.set('code_challenge', challenge)
    url.searchParams.set('code_challenge_method', 'S256')
    for (const [k, v] of Object.entries(extra ?? {})) url.searchParams.set(k, v)
    return url.toString()
  }

  async exchangeCode(code: string, state: string, redirectUri: string): Promise<TokenSet> {
    const expected = sessionStorage.getItem(STATE_KEY)
    // state 一次性：无论成败都清掉，防重放
    sessionStorage.removeItem(STATE_KEY)
    const verifier = sessionStorage.getItem(VERIFIER_KEY)
    sessionStorage.removeItem(VERIFIER_KEY)

    if (!expected || expected !== state) {
      throw new Error('登录回调校验失败（state 不匹配），请重新登录')
    }
    if (!verifier) throw new Error('登录会话已失效（缺少 PKCE verifier），请重新登录')

    const cfg = oidcConfig()
    const body = new URLSearchParams({
      grant_type: 'authorization_code',
      code,
      redirect_uri: cfg.redirect_uri || redirectUri,
      client_id: cfg.client_id,
      code_verifier: verifier
    })
    return this.postToken(body)
  }

  async refresh(refreshToken: string): Promise<TokenSet> {
    const body = new URLSearchParams({
      grant_type: 'refresh_token',
      refresh_token: refreshToken,
      client_id: oidcConfig().client_id
    })
    return this.postToken(body)
  }

  private async postToken(body: URLSearchParams): Promise<TokenSet> {
    const tokenUrl = oidcConfig().token_url
    if (!tokenUrl) {
      throw new Error('企业 IdP 尚未配置令牌端点（ORGAUTH_OIDC_TOKEN_URL），请联系系统管理员')
    }
    const resp = await fetch(tokenUrl, {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body
    })
    if (!resp.ok) {
      throw new Error(`换取令牌失败（HTTP ${resp.status}）`)
    }
    return (await resp.json()) as TokenSet
  }

  buildLogoutUrl(): string {
    const cfg = oidcConfig()
    if (!cfg.logout_url) return ''
    const url = new URL(cfg.logout_url)
    url.searchParams.set('client_id', cfg.client_id)
    url.searchParams.set(
      'post_logout_redirect_uri',
      window.location.origin + (import.meta.env.VITE_PUBLIC_PATH || '/')
    )
    return url.toString()
  }
}

/**
 * 本地开发用的假 IdP（仅 `VITE_DEV_MOCK_AUTH=true` 且开发模式）。
 * 不联网、不产生真实令牌，只为了让"登录 → 回跳 → 拉 /auth/me"的链路能跑通。
 */
export class MockIdpAdapter implements IdpAdapter {
  async authorize({ redirectUri }: AuthorizeParams): Promise<string> {
    const state = 'mock-state'
    sessionStorage.setItem(STATE_KEY, state)
    sessionStorage.setItem(VERIFIER_KEY, 'mock-verifier')
    return `${redirectUri}?code=mock-code&state=${state}`
  }

  async exchangeCode(_code: string, state: string): Promise<TokenSet> {
    if (sessionStorage.getItem(STATE_KEY) !== state) throw new Error('state 不匹配')
    sessionStorage.removeItem(STATE_KEY)
    sessionStorage.removeItem(VERIFIER_KEY)
    return { access_token: 'mock-access-token', refresh_token: 'mock-refresh-token', expires_in: 3600 }
  }

  async refresh(): Promise<TokenSet> {
    return { access_token: 'mock-access-token-2', refresh_token: 'mock-refresh-token', expires_in: 3600 }
  }

  buildLogoutUrl(): string {
    return ''
  }
}

/**
 * 本地账号密码模式（运行时 `auth_mode=local`）的占位适配器。
 *
 * 该模式没有 IdP：登录只走 POST /api/v1/auth/login，access_token 全生命周期
 * 由后端签发与校验；这里显式报错，避免误跳到 OIDC 或触发任何前端刷新。
 * **本类不引用 crypto，也不读取任何 OIDC 配置。**
 */
export class LocalIdpAdapter implements IdpAdapter {
  async authorize(): Promise<string> {
    throw new Error('local 模式不经过 IdP，请使用账号密码登录')
  }

  async exchangeCode(): Promise<TokenSet> {
    throw new Error('local 模式没有 OIDC 回调，请重新登录')
  }

  async refresh(): Promise<TokenSet> {
    throw new Error('local 模式不刷新令牌，请重新登录')
  }

  buildLogoutUrl(): string {
    // 没有单点登出：只清本地令牌
    return ''
  }
}

const localIdp = new LocalIdpAdapter()
const oidcIdp = new OidcAdapter()
const mockIdp = new MockIdpAdapter()

/** 每次调用再决定适配器：配置在登录页拉取，不能在模块加载时固化。 */
function currentIdp(): IdpAdapter {
  if (isDevMockAuth()) return mockIdp
  return isLocalAuthMode() ? localIdp : oidcIdp
}

/**
 * 门面：页面与 store 只依赖这个对象；模式切换不需要重建模块。
 * 本地模式下所有调用都落到 LocalIdpAdapter，不会触碰 crypto / OIDC 端点。
 */
export const idp: IdpAdapter = {
  authorize: (params) => currentIdp().authorize(params),
  exchangeCode: (code, state, redirectUri) => currentIdp().exchangeCode(code, state, redirectUri),
  refresh: (refreshToken) => currentIdp().refresh(refreshToken),
  buildLogoutUrl: () => currentIdp().buildLogoutUrl()
}

/** 回调地址：优先用后端下发的 redirect_uri（必须与 IdP 侧登记一致）。 */
export function resolveRedirectUri(): string {
  const configured = oidcConfig().redirect_uri
  if (configured) return configured
  return `${window.location.origin}${import.meta.env.BASE_URL}auth/callback`
}
