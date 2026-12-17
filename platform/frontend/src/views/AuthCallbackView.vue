<script setup lang="ts">
/**
 * OIDC 回调页（/auth/callback?code=&state=）
 *
 * 职责：校验 state → 用授权码换令牌 → 拉 /auth/me → 回跳原地址。
 * 失败一律停在错误态，**不要自动重试**（授权码一次性，重试会撞 invalid_grant）。
 */
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const error = ref<string | null>(null)
const slow = ref(false)

async function run(): Promise<void> {
  const q = route.query
  const idpError = typeof q.error === 'string' ? q.error : ''
  if (idpError) {
    error.value = `统一认证返回错误：${idpError}${typeof q.error_description === 'string' ? `（${q.error_description}）` : ''}`
    return
  }
  const code = typeof q.code === 'string' ? q.code : ''
  const state = typeof q.state === 'string' ? q.state : ''
  if (!code) {
    error.value = '回调缺少授权码（code），请重新登录'
    return
  }

  const timer = setTimeout(() => {
    slow.value = true
  }, 3000)

  try {
    const returnTo = await auth.handleCallback(code, state)
    clearTimeout(timer)
    await router.replace(returnTo || '/')
  } catch (e) {
    clearTimeout(timer)
    error.value = (e as Error).message || '登录失败，请重新登录'
  }
}

async function retry(): Promise<void> {
  error.value = null
  await auth.login('/')
}

onMounted(run)
</script>

<template>
  <div class="callback">
    <div v-if="!error" class="callback__box">
      <div class="callback__spinner" />
      <div class="callback__text">正在完成登录…</div>
      <div v-if="slow" class="callback__hint">
        比平时慢一些，如果长时间无响应请返回登录页重试（可能是 IdP 不可达）
      </div>
    </div>

    <div v-else class="callback__box">
      <div class="callback__title">登录失败</div>
      <div class="callback__desc">{{ error }}</div>
      <el-button type="primary" size="small" @click="retry">重新登录</el-button>
    </div>
  </div>
</template>

<style scoped lang="scss">
.callback {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 100vh;
  background: #f8fafc;
}

.callback__box {
  width: 380px;
  padding: 32px;
  text-align: center;
  background: #fff;
  border-radius: 12px;
  box-shadow: 0 8px 30px rgba(15, 23, 42, 0.06);
}

.callback__spinner {
  width: 28px;
  height: 28px;
  margin: 0 auto 16px;
  border: 3px solid #dbeafe;
  border-top-color: #2563eb;
  border-radius: 50%;
  animation: callback-spin 0.9s linear infinite;
}

@keyframes callback-spin {
  to {
    transform: rotate(360deg);
  }
}

.callback__text {
  font-size: 14px;
  color: #374151;
}

.callback__hint {
  margin-top: 10px;
  font-size: 12px;
  color: #9ca3af;
  line-height: 1.6;
}

.callback__title {
  font-size: 16px;
  font-weight: 600;
  color: #b91c1c;
  margin-bottom: 8px;
}

.callback__desc {
  font-size: 13px;
  color: #6b7280;
  line-height: 1.7;
  margin-bottom: 18px;
}
</style>
