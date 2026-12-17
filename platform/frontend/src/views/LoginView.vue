<script setup lang="ts">
/**
 * 登录页（运行时决定认证方式）
 *
 * v1.6 起不再读 `VITE_AUTH_MODE`：
 *  - 启动时（main.ts 挂载前 / 本页 onMounted 兜底）拉 `GET /api/v1/system/auth-config`；
 *  - 接口返回前只显示骨架屏，绝不先渲染一个"猜"出来的分支；
 *  - auth_mode=local → 账号密码表单（本地账号只走 /api/v1/auth/login，不碰 crypto）；
 *  - auth_mode=oidc  → 企业账号登录按钮；PKCE 需要安全上下文，HTTP 下只提示，不抛异常。
 */
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { useAuthConfigStore } from '@/stores/authConfig'
import { useBrandingStore } from '@/stores/branding'
import { isDevMockAuth, isSecureContextAvailable } from '@/auth/runtime'
import { HTTPS_REQUIRED_MESSAGE } from '@/types'
import { clearTokens } from '@/utils/token'

const auth = useAuthStore()
const authConfig = useAuthConfigStore()
const branding = useBrandingStore()
const route = useRoute()
const router = useRouter()

const busy = ref(false)
const error = ref<string | null>(null)

const redirect = computed(() => {
  const r = route.query.redirect
  return typeof r === 'string' && r.startsWith('/') ? r : '/'
})

/** 仅开发/演示：生产构建里 import.meta.env.DEV=false，不可能进入。 */
const isMockMode = isDevMockAuth()
/** 配置未返回前只显示骨架屏，不渲染任何登录分支。 */
const loading = computed(() => !authConfig.loaded)
const isLocalMode = computed(() => authConfig.isLocal)
const isOidcMode = computed(() => authConfig.isOidc && !isMockMode)
const showLocalForm = computed(() => authConfig.isLocal && !isMockMode)

/** 演示环境「一键登录」：仅后端下发 demo_login_enabled=true 时显示 */
const showDemoLogin = computed(() => showLocalForm.value && authConfig.demoLoginEnabled)

/**
 * 只在 OIDC 分支访问 crypto 能力：本地账号模式完全不碰 crypto。
 * `http://IP` 不是安全上下文，crypto.subtle 为 undefined。
 */
const secureContextOk = computed(() => {
  if (!isOidcMode.value) return true
  return isSecureContextAvailable()
})
/** OIDC 三项必填（authorize/client/token）齐全才算配置完成；否则只提示、不跳转。 */
const oidcConfigured = computed(() => authConfig.oidcConfigured)

const username = ref('')
const password = ref('')
/** Mock 模式下把当前模拟身份显示出来，避免"登录后不知道是谁" */
const mockIdentity = computed(() => {
  const tenant = import.meta.env.VITE_DEV_TENANT_ID || '未配置租户'
  const party = import.meta.env.VITE_DEV_PARTY_ID || '未配置操作人'
  return `${party} / ${tenant}`
})
/** 模板里不能直接用 import.meta，先在 setup 暴露成普通常量 */
const appEnv = import.meta.env.VITE_APP_ENV || 'local'

/**
 * 默认构建不显示任何演示口令；口令不写在源码里。
 */
/**
 * 口令本身不再硬编码，部署时由初始化脚本随机生成或运维设定。
 */

async function signIn(): Promise<void> {  busy.value = true
  error.value = null
  try {
    if (isMockMode) {
      await auth.login(redirect.value)
      return
    }
    if (isLocalMode.value) {
      if (!username.value.trim() || !password.value) {
        error.value = '请输入管理员账号和密码'
        busy.value = false
        return
      }
      // 切换账号：先清掉上一次会话（尤其是 mock 模式残留的 orgauth.tokens），
      // 否则旧假 token 会被请求拦截器带进 /auth/login 和随后的 /auth/me。
      clearTokens()
      const path = await auth.loginLocal(username.value.trim(), password.value, redirect.value)
      await router.replace(path)
      return
    }

    // OIDC：先给出可读提示，再决定是否进入 PKCE。这里的判断与按钮禁用一致，
    // 属于防御——即使按钮状态被绕过，也不会把 TypeError 抛给用户。
    if (!secureContextOk.value) {
      error.value = HTTPS_REQUIRED_MESSAGE
      busy.value = false
      return
    }
    if (!oidcConfigured.value) {
      error.value =
        '企业 IdP 尚未配置（OIDC 待接入），请联系管理员配置 ORGAUTH_OIDC_*；或改用本地账号登录'
      busy.value = false
      return
    }
    await auth.login(redirect.value)
  } catch (e) {
    error.value = (e as Error).message || '登录失败，请稍后重试'
    busy.value = false
  }
}

async function signInDemo(): Promise<void> {
  busy.value = true
  error.value = null
  try {
    clearTokens()
    const path = await auth.loginDemo(redirect.value)
    await router.replace(path)
  } catch (e) {
    error.value = (e as Error).message || '一键登录失败，请稍后重试'
    busy.value = false
  }
}

onMounted(async () => {
  // main.ts 已在挂载前拉取；这里兜底，直接打开 /login 或独立挂载时同样成立。
  if (!authConfig.loaded) await authConfig.load()
  // 已登录直接回跳，避免用户看到登录页又点一次
  if (auth.isAuthenticated) void router.replace(redirect.value)
})
</script>

<template>
  <div class="login">
    <div class="login__panel">
      <!-- 演示环境提示：文案完全来自后端 branding.demo_notice，前端不拼任何前缀 -->
      <el-alert
        v-if="branding.demoNotice"
        class="login__demo-alert"
        type="warning"
        :closable="false"
        show-icon
        :title="branding.demoNotice"
      />
      <div class="login__card">
        <el-skeleton v-if="loading" class="login__skeleton" :rows="5" animated />

        <template v-else>
          <div class="login__brand">
            <img
              v-if="branding.hasLogo"
              class="login__logo"
              :src="branding.branding.logo_url"
              :alt="branding.productName"
            />
            <template v-else>
              {{ branding.productName }}
              <span v-if="branding.isDefaultProduct">OrgAuth</span>
            </template>
          </div>
          <h1 class="login__title">{{ branding.branding.login_title }}</h1>
          <p class="login__desc">{{ branding.branding.login_subtitle }}</p>

          <el-alert
            v-if="isMockMode"
            class="login__alert"
            type="warning"
            :closable="false"
            show-icon
            title="当前为本地 Mock 认证（仅开发/演示）"
            :description="`不会真的跳转 IdP；当前模拟身份：${mockIdentity}。生产环境由企业 IdP 决定。`"
          />

          <el-alert
            v-if="isLocalMode && !isMockMode"
            class="login__alert"
            type="info"
            :closable="false"
            show-icon
            title="本地管理员登录"
            description="使用部署时配置的管理员账号；企业 IdP 由部署方按需启用。"
          />

          <!-- OIDC：HTTP 非安全上下文。只提示，不抛 crypto 异常。 -->
          <el-alert
            v-if="isOidcMode && !secureContextOk"
            class="login__alert"
            type="error"
            :closable="false"
            show-icon
            title="企业 IdP 登录需要 HTTPS"
            :description="HTTPS_REQUIRED_MESSAGE"
          />

          <!-- OIDC：安全上下文 OK，但后端未下发完整 OIDC 参数（当前版本 OIDC 待接入）。 -->
          <el-alert
            v-if="isOidcMode && secureContextOk && !oidcConfigured"
            class="login__alert"
            type="warning"
            :closable="false"
            show-icon
            title="企业 IdP 尚未配置（OIDC 待接入）"
            description="请联系管理员配置 ORGAUTH_OIDC_*，或将 ORGAUTH_ADMIN_AUTH_MODE 切回 local 使用本地账号登录。"
          />

          <div v-if="error" class="login__error">{{ error }}</div>

          <div v-if="showLocalForm" class="login__form">
            <el-input
              v-model="username"
              size="large"
              placeholder="管理员账号"
              autocomplete="off"
              @keyup.enter="signIn"
            />
            <el-input
              v-model="password"
              size="large"
              type="password"
              show-password
              placeholder="密码"
              autocomplete="current-password"
              @keyup.enter="signIn"
            />
            <el-button type="primary" size="large" :loading="busy" class="login__btn" @click="signIn">
              登录
            </el-button>
            <el-button
              v-if="showDemoLogin"
              size="large"
              class="login__btn login__btn--demo"
              :loading="busy"
              @click="signInDemo"
            >
              一键登录（演示）
            </el-button>
          </div>

          <el-button
            v-else-if="isMockMode"
            type="primary"
            size="large"
            :loading="busy"
            class="login__btn"
            @click="signIn"
          >
            Mock 登录（演示）
          </el-button>

          <el-button
            v-else
            type="primary"
            size="large"
            :loading="busy"
            :disabled="!secureContextOk || !oidcConfigured"
            class="login__btn"
            @click="signIn"
          >
            使用企业账号登录
          </el-button>

          <div class="login__foot">
            <span>{{ branding.branding.footer_text }}</span>
            <span class="login__env">{{ appEnv }}</span>
          </div>
        </template>
      </div>
    </div>
  </div>
</template>

<style scoped lang="scss">
.login {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 100vh;
  background: linear-gradient(135deg, #f8fafc 0%, #eef2ff 100%);
}

.login__panel {
  display: flex;
  flex-direction: column;
  /* 与登录卡片同宽（420 内容 + 左右各 32 内边距），提示条与卡片左对齐 */
  width: 484px;
}

.login__card {
  width: 100%;
  box-sizing: border-box;
  padding: 36px 32px 24px;
  background: #fff;
  border-radius: 12px;
  box-shadow: 0 10px 40px rgba(15, 23, 42, 0.08);
}

.login__skeleton {
  padding: 8px 0;
}

.login__demo-alert {
  margin-bottom: 16px;
}


.login__brand {
  font-size: 22px;
  font-weight: 700;
  /* v1.5 P2：主色由 branding 驱动，回退值=改造前的蓝色 */
  color: var(--orgauth-color-primary, #1d4ed8);
  letter-spacing: 1px;

  span {
    font-size: 12px;
    font-weight: 400;
    color: var(--orgauth-color-primary, #1e40af);
    background: var(--orgauth-color-primary-bg, #dbeafe);
    padding: 2px 6px;
    border-radius: 4px;
    margin-left: 6px;
  }
}

.login__logo {
  height: 40px;
  max-width: 260px;
  object-fit: contain;
}

.login__title {
  margin: 16px 0 8px;
  font-size: 20px;
  color: #111827;
}

.login__desc {
  margin: 0 0 20px;
  font-size: 13px;
  line-height: 1.7;
  color: #6b7280;
}

.login__alert {
  margin-bottom: 16px;
}

.login__error {
  margin-bottom: 12px;
  padding: 8px 12px;
  font-size: 12px;
  color: #b91c1c;
  background: #fef2f2;
  border: 1px solid #fecaca;
  border-radius: 6px;
}

.login__form {
  display: flex;
  flex-direction: column;
  gap: 12px;
  margin-bottom: 4px;
}

.login__btn {
  width: 100%;
}

.login__foot {
  display: flex;
  justify-content: space-between;
  margin-top: 18px;
  font-size: 11px;
  color: #9ca3af;
}

.login__env {
  font-family: ui-monospace, monospace;
}
</style>
