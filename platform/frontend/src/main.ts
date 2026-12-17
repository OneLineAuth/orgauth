import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus, { ElMessage } from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
import './styles/index.scss'

import App from './App.vue'
import { createAppRouter } from './router'
import { setAuthEventHandlers } from './api/http'
import { useAuthConfigStore } from './stores/authConfig'
import { useBrandingStore } from './stores/branding'
import { useUiConfigStore } from './stores/uiConfig'
import { clearActAsPartyId, clearTokens } from './utils/token'
import { pageTitle } from './utils/branding'

/**
 * 普通 SPA 入口（V1.0 不做微前端）。
 * 401/403 的跳转在这里注入 router —— http 层不 import router，避免循环依赖。
 */
// 不写显式泛型：createApp 的返回类型是 App<Element>，写成 App<HTMLElement> 会类型不兼容。
// 由 TS 自动推导即可，挂载目标类型由 app.mount('#app') 决定。
const app = createApp(App)
const pinia = createPinia()
const router = createAppRouter()

app.use(pinia)
app.use(router)
app.use(ElementPlus, { locale: zhCn })

/** 同一批并发 401 只提示一次（页面往往同时发好几个请求） */
let sessionExpiredNotifiedAt = 0

setAuthEventHandlers({
  onUnauthorized: () => {
    const current = router.currentRoute.value
    if (current.name === 'login' || current.name === 'auth-callback') return

    // ⚠️ 401 **必须**先清本地会话，再跳登录页。
    // 只跳不清的话，登录路由的守卫看到 tokenPresent + me 都还在，会认定"仍然已登录"
    // 并把用户弹回原页面 —— 表现为"点了没反应、也不跳登录页"，请求则一直 401。
    // 本地账号模式尤其容易触发：没有 refresh_token，刷新直接返回 null 但不会清令牌。
    clearTokens()
    clearActAsPartyId()

    const now = Date.now()
    if (now - sessionExpiredNotifiedAt > 3000) {
      sessionExpiredNotifiedAt = now
      ElMessage.warning('登录已过期，请重新登录')
    }
    void router.replace({ name: 'login', query: { redirect: current.fullPath } })
  },
  onForbidden: (path) => {
    const current = router.currentRoute.value
    if (current.name === 'forbidden') return
    void router.replace({ name: 'forbidden', query: { from: current.fullPath, path } })
  }
})

/**
 * v1.5 P2/P3：**挂载前**拉取白标与前端配置包。
 *
 * 白标决定标题/Logo/主色/登录页文案；配置包决定字段标签与列显隐；
 * 认证配置决定登录页渲染"账号密码"还是"企业 IdP"——三者都必须在挂载前就绪，
 * 否则登录页会先按默认分支闪一版错误表单。
 * 任一请求失败时各自回落内置默认值（认证配置回落 local），不会阻塞登录页。
 * 用 async IIFE 而不是顶层 await：构建 target 不支持 TLA。
 */
async function bootstrap(): Promise<void> {
  await Promise.allSettled([
    useBrandingStore(pinia).load(),
    useUiConfigStore(pinia).load(),
    useAuthConfigStore(pinia).load()
  ])
  // 首屏导航早于白标返回时，afterEach 已经用默认产品名写过一次标题；
  // 白标到货后按当前路由重写，避免"标题要等下一次路由切换才变"。
  const branding = useBrandingStore(pinia)
  const title = router.currentRoute.value.meta?.title
  document.title = pageTitle(title ? String(title) : undefined, branding.productName)
  app.mount('#app')
}

void bootstrap()
