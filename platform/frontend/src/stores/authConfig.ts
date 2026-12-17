/**
 * 运行时认证配置 Store（v1.6）
 *
 * 登录页挂载前加载一次：`GET /api/v1/system/auth-config`（免鉴权）。
 * 在 `loaded=true` 之前，登录页只显示骨架屏——绝不能先按默认分支画一版
 * 错误表单再切换（那正是"发布默认构建显示企业登录"的现场表现）。
 *
 * 请求失败时回落 `DEFAULT_AUTH_CONFIG`（local），并保留 error 供排查；
 * 后端不可用时仍允许本地账号登录，不白屏。
 */
import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { getAuthConfig } from '@/api/system'
import { DEFAULT_AUTH_CONFIG, type AuthConfig } from '@/types'
import { normalizeAuthConfig, setRuntimeAuthConfig } from '@/auth/runtime'

export const useAuthConfigStore = defineStore('authConfig', () => {
  const config = ref<AuthConfig>({ ...DEFAULT_AUTH_CONFIG })
  const loaded = ref(false)
  const loading = ref(false)
  const error = ref('')

  const authMode = computed(() => config.value.auth_mode)
  const isLocal = computed(() => config.value.auth_mode !== 'oidc')
  const isOidc = computed(() => config.value.auth_mode === 'oidc')
  const oidc = computed(() => config.value.oidc)
  /** 演示环境一键登录开关；后端未开启时登录页不显示按钮 */
  const demoLoginEnabled = computed(() => Boolean(config.value.demo_login_enabled))

  /** OIDC 三个必填项齐全才认为"已配置"；缺一个都只提示，不让点击后抛底层异常。 */
  const oidcConfigured = computed(() => {
    const c = config.value.oidc
    return Boolean(c.authorize_url && c.client_id && c.token_url)
  })

  async function load(force = false): Promise<void> {
    if (loaded.value && !force) return
    if (loading.value) return
    loading.value = true
    try {
      const remote = await getAuthConfig()
      config.value = normalizeAuthConfig(remote)
      error.value = ''
    } catch (e) {
      // 后端不可用不能挡住登录页：回落到 local 默认值。
      config.value = { ...DEFAULT_AUTH_CONFIG }
      error.value = (e as Error).message || '认证配置加载失败'
    } finally {
      // 先写运行时单例再置 loaded：保证骨架屏消失时 idp/store 已能拿到正确模式。
      setRuntimeAuthConfig(config.value)
      loading.value = false
      loaded.value = true
    }
  }

  return {
    config,
    loaded,
    loading,
    error,
    authMode,
    isLocal,
    isOidc,
    oidc,
    oidcConfigured,
    demoLoginEnabled,
    load
  }
})
