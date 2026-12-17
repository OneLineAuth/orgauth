/**
 * 令牌存取与静默刷新
 *
 * 策略：
 *  - **内存优先**：access_token 常驻内存，页面运行时零 IO；
 *  - sessionStorage 只做"刷新页面不掉登录"的兜底，**不用 localStorage**（关闭标签即失效，
 *    降低 XSS 长效窃取风险）；若安全要求更严，把 PERSIST_TO_SESSION 改 false 即可，
 *    代价是刷新页面重新走一次 SSO 静默认证。
 *
 * 刷新：
 *  - 到期前 60s 由定时器主动刷新；并发请求撞到 401 时由 ensureFreshAccessToken 单飞（single-flight）
 *    保证只发一次 refresh，避免"十个 401 打十次刷新、后到的把前面的 token 顶掉"。
 *
 * 刷新实现由 `registerTokenRefresher` 注入（auth/idp.ts 注册），
 * 这样 utils 层不依赖具体 IdP 协议，换 IdP 只改 adapter。
 */
import type { TokenSet } from '@/types'

const STORAGE_KEY = 'orgauth.tokens'
const PERSIST_TO_SESSION = true
const REFRESH_LEEWAY_SEC = 60

let memory: TokenSet | null = null
let loadedFromStorage = false
let refreshTimer: ReturnType<typeof setTimeout> | null = null
let refreshing: Promise<TokenSet | null> | null = null

type TokenRefresher = (refreshToken: string) => Promise<TokenSet>
let refresher: TokenRefresher | null = null

const listeners = new Set<(tokens: TokenSet | null) => void>()

export function registerTokenRefresher(fn: TokenRefresher | null): void {
  refresher = fn
  if (fn) scheduleRefresh()
}

export function subscribeTokenSet(cb: (tokens: TokenSet | null) => void): () => void {
  listeners.add(cb)
  return () => listeners.delete(cb)
}

function emit(tokens: TokenSet | null): void {
  for (const cb of listeners) cb(tokens)
}

function readPersisted(): TokenSet | null {
  if (!PERSIST_TO_SESSION) return null
  try {
    const raw = sessionStorage.getItem(STORAGE_KEY)
    if (!raw) return null
    const parsed = JSON.parse(raw) as TokenSet
    return parsed?.access_token ? parsed : null
  } catch {
    return null
  }
}

function persist(tokens: TokenSet | null): void {
  if (!PERSIST_TO_SESSION) return
  try {
    if (tokens) sessionStorage.setItem(STORAGE_KEY, JSON.stringify(tokens))
    else sessionStorage.removeItem(STORAGE_KEY)
  } catch {
    /* 隐私模式/配额满：忽略，内存里仍有 */
  }
}

export function getTokenSet(): TokenSet | null {
  if (!memory && !loadedFromStorage) {
    loadedFromStorage = true
    memory = readPersisted()
  }
  return memory
}

export function getAccessToken(): string {
  return getTokenSet()?.access_token ?? ''
}

export function setTokenSet(tokens: TokenSet): void {
  // 统一补齐 expires_at，避免各处重复算
  const normalized: TokenSet = {
    ...tokens,
    expires_at: tokens.expires_at ?? Date.now() + Math.max(0, tokens.expires_in || 0) * 1000
  }
  memory = normalized
  loadedFromStorage = true
  persist(normalized)
  emit(normalized)
  scheduleRefresh()
}

export function clearTokens(): void {
  memory = null
  loadedFromStorage = true
  persist(null)
  if (refreshTimer) {
    clearTimeout(refreshTimer)
    refreshTimer = null
  }
  emit(null)
}

/** 是否已过期（默认留 60s 提前量，避免"请求在路上时刚好过期"） */
export function isAccessTokenExpired(leewaySec = REFRESH_LEEWAY_SEC): boolean {
  const ts = getTokenSet()
  if (!ts?.expires_at) return true
  return Date.now() >= ts.expires_at - leewaySec * 1000
}

/** 主动刷新：到期前调用；无 refresh_token 时返回 null（由调用方跳 SSO） */
export async function refreshAccessToken(): Promise<TokenSet | null> {
  const ts = getTokenSet()
  if (!ts?.refresh_token || !refresher) return null
  if (!refreshing) {
    refreshing = refresher(ts.refresh_token)
      .then((next) => {
        setTokenSet(next)
        return next
      })
      .catch(() => {
        clearTokens()
        return null
      })
      .finally(() => {
        refreshing = null
      })
  }
  return refreshing
}

/**
 * 拿到一个可用的 access_token：
 * 未过期直接给；过期则尝试刷新；失败返回 null。
 */
export async function ensureFreshAccessToken(): Promise<string | null> {
  const ts = getTokenSet()
  if (!ts) return null
  if (!isAccessTokenExpired(0)) return ts.access_token
  const next = await refreshAccessToken()
  return next?.access_token ?? null
}

function scheduleRefresh(): void {
  if (refreshTimer) {
    clearTimeout(refreshTimer)
    refreshTimer = null
  }
  const ts = getTokenSet()
  if (!ts?.expires_at || !ts.refresh_token) return
  // 提前 60s 刷新；至少 10s 后，避免 expires_in 很小时疯狂刷新
  const delay = Math.max(10_000, ts.expires_at - Date.now() - REFRESH_LEEWAY_SEC * 1000)
  refreshTimer = setTimeout(() => {
    void refreshAccessToken()
  }, delay)
}

// ---- 兼容旧调用点（第一版骨架的 setAccessToken / clearAccessToken） ----
export function setAccessToken(token: string, expiresIn = 3600): void {
  setTokenSet({ access_token: token, expires_in: expiresIn })
}

export function clearAccessToken(): void {
  clearTokens()
}

/** 当前登录人 party_id（来自 /auth/me，缓存供日志/展示用；不作为鉴权依据） */
const PARTY_KEY = 'orgauth.party_id'

export function setCurrentPartyId(partyId: string): void {
  try {
    sessionStorage.setItem(PARTY_KEY, partyId)
  } catch {
    /* ignore */
  }
}

export function getCurrentPartyId(): string {
  try {
    return sessionStorage.getItem(PARTY_KEY) || ''
  } catch {
    return ''
  }
}

/**
 * 管理员代看（Act as）的目标人员。
 *
 * 只落 sessionStorage：刷新页面保持，关闭浏览器失效；**不写 cookie / localStorage**。
 * 它只是"前端希望以谁的身份看"，真正的权限校验与可见范围限制在后端。
 */
const ACT_AS_KEY = 'orgauth.act_as_party_id'

export function setActAsPartyId(partyId: string): void {
  try {
    if (partyId) sessionStorage.setItem(ACT_AS_KEY, partyId)
    else sessionStorage.removeItem(ACT_AS_KEY)
  } catch {
    /* ignore */
  }
}

export function getActAsPartyId(): string {
  try {
    return sessionStorage.getItem(ACT_AS_KEY) || ''
  } catch {
    return ''
  }
}

export function clearActAsPartyId(): void {
  setActAsPartyId('')
}
