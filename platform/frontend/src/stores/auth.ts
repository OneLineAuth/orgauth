/**
 * 认证 Store
 *
 * 职责：持有令牌与当前用户（契约 §1），提供登录/回跳/登出。
 * 不持有业务数据，也不做权限缓存之外的判断。
 *
 * 流程（OIDC 授权码）：
 *   未登录访问受保护路由 → guard 跳 /login
 *   /login → idp.authorize() → 浏览器跳 IdP
 *   IdP → /auth/callback?code=&state= → exchangeCode → setTokenSet → getMe → 回跳原地址
 */
import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import type { MeResponse } from '@/types'
import { getMe, loginDemo as loginDemoApi, loginLocal as loginLocalApi } from '@/api/auth'
import { idp, resolveRedirectUri } from '@/auth/idp'
import { isLocalAuthMode } from '@/auth/runtime'
import {
  clearActAsPartyId,
  clearTokens,
  getAccessToken,
  getActAsPartyId,
  registerTokenRefresher,
  setCurrentPartyId,
  setTokenSet,
  subscribeTokenSet
} from '@/utils/token'

const RETURN_TO_KEY = 'orgauth.auth.return_to'

export const useAuthStore = defineStore('auth', () => {
  const me = ref<MeResponse | null>(null)
  const loading = ref(false)
  const error = ref<string | null>(null)
  const initialized = ref(false)
  const tokenPresent = ref(Boolean(getAccessToken()))

  // 刷新实现注入到 utils/token（避免 utils 反向依赖 IdP 协议）。
  // 认证模式是运行时读到的，store 可能早于登录页创建，所以不能在模块初始化时
  // 按模式选择"注册/不注册"；改为注册一个动态分派器，调用时再判定：
  // local 模式没有 refresh_token，本就不会触发；万一触发也只给"请重新登录"。
  registerTokenRefresher((refreshToken) => {
    if (isLocalAuthMode()) {
      return Promise.reject(new Error('本地账号模式不支持令牌刷新，请重新登录'))
    }
    return idp.refresh(refreshToken)
  })
  subscribeTokenSet((tokens) => {
    tokenPresent.value = Boolean(tokens?.access_token)
    if (!tokens) me.value = null
  })

  const permissions = computed(() => new Set(me.value?.permissions ?? []))
  const roles = computed(() => me.value?.roles ?? [])
  const views = computed(() => me.value?.views ?? [])
  const displayName = computed(() => me.value?.party_name || me.value?.party_id || '')
  // S5：缓存/快照对账改用 current_policy_version（"当前最新"）；
  // 后端过渡期缺该字段时回退到 policy_version（判定所依据的值）。
  const policyVersion = computed(
    () => me.value?.current_policy_version ?? me.value?.policy_version ?? 0
  )
  const isAuthenticated = computed(() => tokenPresent.value && Boolean(me.value))

  /** 控制台按钮可见性唯一依据（契约 §1） */
  function can(code?: string): boolean {
    if (!code) return false
    return permissions.value.has(code)
  }

  function saveReturnTo(path: string): void {
    try {
      sessionStorage.setItem(RETURN_TO_KEY, path)
    } catch {
      /* ignore */
    }
  }

  function popReturnTo(): string {
    try {
      const v = sessionStorage.getItem(RETURN_TO_KEY) || '/'
      sessionStorage.removeItem(RETURN_TO_KEY)
      return v
    } catch {
      return '/'
    }
  }

  /** 拉取当前用户；401 时清空令牌并返回 false */
  async function fetchMe(allowActAsRetry = true): Promise<boolean> {
    if (!getAccessToken()) return false
    loading.value = true
    error.value = null
    try {
      me.value = await getMe()
      setCurrentPartyId(me.value.party_id)
      return true
    } catch (e) {
      error.value = (e as Error).message
      const status = (e as { httpStatus?: number }).httpStatus
      if (status === 401) {
        clearTokens()
        me.value = null
      } else if (status === 403 && allowActAsRetry && getActAsPartyId()) {
        // 代看目标已停用/超出可见范围：丢掉本地会话，按管理员重新取一次。
        clearActAsPartyId()
        return fetchMe(false)
      }
      return false
    } finally {
      loading.value = false
      initialized.value = true
    }
  }

  /** 应用启动时调用一次：有令牌就换用户信息 */
  async function bootstrap(): Promise<void> {
    if (initialized.value) return
    if (!getAccessToken()) {
      initialized.value = true
      return
    }
    await fetchMe()
  }

  /** 本地管理员 fallback 登录；成功后回跳。 */
  async function loginLocal(username: string, password: string, redirect = '/'): Promise<string> {
    // 新登录不继承上一个会话的代看身份
    clearActAsPartyId()
    saveReturnTo(redirect || '/')
    const res = await loginLocalApi(username, password)
    setTokenSet({
      access_token: res.access_token,
      token_type: res.token_type,
      expires_in: res.expires_in
    })
    const ok = await fetchMe()
    if (!ok) throw new Error('登录成功但获取用户信息失败，请重试')
    return popReturnTo()
  }

  /** 演示环境一键登录（后端开关关闭时请求会失败，调用方负责展示错误） */
  async function loginDemo(redirect = '/'): Promise<string> {
    clearActAsPartyId()
    saveReturnTo(redirect || '/')
    const res = await loginDemoApi()
    setTokenSet({
      access_token: res.access_token,
      token_type: res.token_type,
      expires_in: res.expires_in
    })
    const ok = await fetchMe()
    if (!ok) throw new Error('登录成功但获取用户信息失败，请重试')
    return popReturnTo()
  }

  /** 跳 IdP 登录；redirect 为登录后回跳的前端路径 */
  async function login(redirect = '/'): Promise<void> {
    saveReturnTo(redirect || '/')
    const url = await idp.authorize({ redirectUri: resolveRedirectUri() })
    window.location.assign(url)
  }

  /** 处理 /auth/callback：换令牌 + 拉用户，返回应回跳的路径 */
  async function handleCallback(code: string, state: string): Promise<string> {
    const tokens = await idp.exchangeCode(code, state, resolveRedirectUri())
    setTokenSet(tokens)
    const ok = await fetchMe()
    if (!ok) throw new Error('登录成功但获取用户信息失败，请重试')
    return popReturnTo()
  }

  /** 登出：清本地令牌，返回 IdP 登出地址（调用方决定跳不跳） */
  function logout(): string {
    clearActAsPartyId()
    clearTokens()
    me.value = null
    return idp.buildLogoutUrl()
  }

  return {
    me,
    loading,
    error,
    initialized,
    tokenPresent,
    permissions,
    roles,
    views,
    displayName,
    policyVersion,
    isAuthenticated,
    can,
    fetchMe,
    bootstrap,
    login,
    loginLocal,
    loginDemo,
    handleCallback,
    logout
  }
})
