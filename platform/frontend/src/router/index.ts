/**
 * 路由
 *
 * V1.0 为普通 SPA（不做微前端）：history 模式 + 路由级懒加载分包。
 * 鉴权守卫顺序：public → 令牌 → 当前用户(/auth/me) → 页面权限 → 放行。
 */
import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '@/stores/auth'
import { useBrandingStore } from '@/stores/branding'
import { useUiConfigStore } from '@/stores/uiConfig'
import { useActAsStore } from '@/stores/actAs'
import { pageTitle } from '@/utils/branding'

export const routes: RouteRecordRaw[] = [
  {
    path: '/login',
    name: 'login',
    component: () => import('@/views/LoginView.vue'),
    meta: { public: true, title: '登录' }
  },
  {
    path: '/auth/callback',
    name: 'auth-callback',
    component: () => import('@/views/AuthCallbackView.vue'),
    meta: { public: true, title: '登录中' }
  },
  {
    path: '/403',
    name: 'forbidden',
    component: () => import('@/views/ForbiddenView.vue'),
    meta: { public: true, title: '无权限' }
  },
  { path: '/', redirect: '/org' },
  {
    path: '/workspace',
    name: 'workspace',
    component: () => import('@/views/WorkspaceView.vue'),
    meta: { title: '业务只读视图', workspace: true }
  },
  {
    path: '/org',
    name: 'org',
    component: () => import('@/views/OrgView.vue'),
    meta: { title: '组织架构', permission: 'org:read' }
  },
  {
    path: '/person',
    name: 'person',
    component: () => import('@/views/PersonView.vue'),
    meta: { title: '人员管理', permission: 'org:read' }
  },
  {
    path: '/role',
    name: 'role',
    component: () => import('@/views/RoleView.vue'),
    meta: { title: '角色权限', permission: 'role:update' }
  },
  {
    // ADR-019 v1.6：岗位是组织主数据，入口放在人员管理之后；
    // 与角色管理共用 role:update（岗位的增改停会改变"谁能自动获得权限"）。
    path: '/positions',
    name: 'positions',
    component: () => import('@/views/PositionView.vue'),
    meta: { title: '岗位管理', permission: 'role:update', navGroup: '系统管理' }
  },
  {
    path: '/import',
    name: 'import',
    component: () => import('@/views/ImportView.vue'),
    // B-11：批量导入稳定性未验证，入口由部署级功能开关控制（默认关闭）。
    // 前端隐藏菜单 + 拦截直达路由；后端同开关返回 403（双保险）。
    meta: { title: '批量导入', permission: 'org:update', feature: 'bulk_import_enabled' }
  },
  {
    path: '/identity-links',
    name: 'identity-links',
    component: () => import('@/views/IdentityLinkView.vue'),
    meta: { title: '账号绑定', permission: 'role:update' }
  },
  {
    path: '/deny-rules',
    name: 'deny-rules',
    component: () => import('@/views/DenyRuleView.vue'),
    meta: { title: '禁止事项', permission: 'role:update' }
  },
  {
    // ADR-016：集合是范围来源，不是组织层级；入口归在管理侧配置
    path: '/collections',
    name: 'collections',
    component: () => import('@/views/CollectionList.vue'),
    meta: { title: '集合管理', permission: 'role:update' }
  },
  {
    path: '/resource',
    name: 'resource',
    component: () => import('@/views/ResourceView.vue'),
    meta: { title: '资源目录' }
  },
  {
    path: '/change',
    name: 'change',
    component: () => import('@/views/ChangeView.vue'),
    meta: { title: '组织变更' }
  },
  {
    // 权限沙箱：唯一会调用 /check 的页面（联调 / 演示 / 排障三合一）
    path: '/sandbox',
    name: 'sandbox',
    component: () => import('@/views/SandboxView.vue'),
    meta: { title: 'AI 沙箱试算', permission: 'audit:read', navGroup: '系统管理' }
  },
  {
    path: '/insights',
    name: 'insights',
    component: () => import('@/views/InsightsView.vue'),
    meta: { title: '权限概览', permission: 'audit:read', navGroup: '系统管理' }
  },
  {
    // 运维指标：只读可视化 /api/v1/insights/metrics；与权限概览/权限检查同属系统管理
    path: '/ops-metrics',
    name: 'ops-metrics',
    component: () => import('@/views/OpsMetricsView.vue'),
    meta: { title: '运维指标', permission: 'audit:read', navGroup: '系统管理' }
  },
  {
    path: '/:pathMatch(.*)*',
    name: 'not-found',
    component: () => import('@/views/NotFound.vue'),
    meta: { title: '页面不存在' }
  }
]

/** 顶部导航：只取有 title 且非 public 的一级页面 */
export const navItems = routes
  // catch-all（not-found）不是业务页面，不能进顶部导航；
  // “业务只读视图”已在右上角固定入口，不重复占导航位。
  .filter(
    (r) =>
      r.meta?.title &&
      !r.meta?.public &&
      r.name !== 'not-found' &&
      r.name !== 'workspace'
  )
  .map((r) => ({
    path: r.path,
    label: String(r.meta?.title),
    permission: r.meta?.permission as string | undefined,
    navGroup: r.meta?.navGroup as string | undefined,
    /** 功能开关名（来自 /system/ui-config 的 features）；未配置按关闭处理 */
    feature: r.meta?.feature as string | undefined
  }))

export function createAppRouter() {
  const router = createRouter({
    history: createWebHistory(import.meta.env.VITE_PUBLIC_PATH || '/'),
    routes
  })

  router.beforeEach(async (to) => {
    const auth = useAuthStore()

    // 1) 公开页：已登录再访问 /login 直接回首页，避免死循环
    if (to.meta.public) {
      if (to.name === 'login' && auth.isAuthenticated) return { path: '/' }
      return true
    }

    // 2) 无令牌 → 去登录，带回跳地址
    if (!auth.tokenPresent) {
      return { name: 'login', query: { redirect: to.fullPath } }
    }

    // 3) 有令牌但还没有用户 → 拉 /auth/me（失败会被清令牌）
    if (!auth.me) {
      const ok = await auth.fetchMe()
      if (!ok) return { name: 'login', query: { redirect: to.fullPath } }
    }

    // 3.5) 代看态 = 只开放业务只读视图 + 判定试算；其余管理面统一回 /workspace
    const actAs = useActAsStore()
    if (actAs.isActing && to.name !== 'workspace' && to.name !== 'forbidden') {
      // 只提示一次：会话内首次被重定向时弹，避免每次路由跳转刷屏。
      if (!actAs.redirectToastShown) {
        ElMessage.warning('代看态仅可查看业务只读视图')
        actAs.redirectToastShown = true
      }
      return { name: 'workspace' }
    }

    // 4) 页面级权限（按钮级由各页面自行用 auth.can 判断）
    // 4) 业务用户默认落地：没有管理写权限时，不把 /org 当首页
    const admin =
      auth.can('role:update') || auth.can('org:update') || auth.can('change:execute')
    if (to.name === 'org' && !admin) {
      return { name: 'workspace' }
    }

    // 5) 页面级权限（按钮级由各页面自行用 auth.can 判断）
    const need = to.meta.permission as string | undefined
    if (need && !auth.can(need)) {
      return { name: 'forbidden', query: { perm: need, from: to.fullPath } }
    }

    // 6) 功能开关：关闭的功能等同于页面不存在（不泄露入口/表单结构）。
    //    先加载配置再判断，避免"刷新后直达 /import 仍能打开"。
    const feature = to.meta.feature as string | undefined
    if (feature) {
      const ui = useUiConfigStore()
      if (!ui.loaded) await ui.load()
      if (!ui.featureEnabled(feature)) {
        return {
          name: 'not-found',
          params: { pathMatch: to.path.split('/').filter(Boolean) },
          replace: true
        }
      }
    }

    return true
  })

  router.afterEach((to) => {
    // v1.5 P2：标题后缀由白标 product_name 决定，不再硬编码「OrgAuth」
    const productName = useBrandingStore().productName
    document.title = pageTitle(to.meta?.title ? String(to.meta.title) : undefined, productName)
  })

  return router
}
