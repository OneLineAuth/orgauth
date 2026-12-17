/// <reference types="vite/client" />

// 说明：不在这里声明 `*.vue` 通配模块——项目用 vue-tsc 做类型检查，
// 通配声明会把 SFC 的 props 类型退化成 unknown，丢失组件契约校验。

interface ImportMetaEnv {
  readonly VITE_APP_ENV: string
  readonly VITE_API_BASE_URL: string
  readonly VITE_PROXY_ORG: string
  readonly VITE_PROXY_ASSIGN: string
  readonly VITE_PROXY_AUTHZ: string
  readonly VITE_PORT: string
  /** 部署子路径（普通 SPA，不再是 qiankun 前缀） */
  readonly VITE_PUBLIC_PATH: string
  readonly VITE_DEFAULT_TIMEZONE: string
  readonly VITE_ENABLE_MOCK: string
  /**
   * 演示用示例扩展（src/extensions/demo）开关。
   * 默认关闭：客户演示环境不应出现「扩展入口」；仅 ISV 二开演示时设为 true。
   */
  readonly VITE_ENABLE_DEMO_EXTENSION: string

  /**
   * 仅开发/演示：启用前端假 IdP（无后端时做 UI 演示）。
   *
   * **生产构建里不可用**：代码同时要求 `import.meta.env.DEV === true`。
   * 认证模式本身（local / oidc）与 OIDC 参数一律来自后端
   * `GET /api/v1/system/auth-config`，不再有 VITE_AUTH_MODE / VITE_OIDC_*。
   */
  readonly VITE_DEV_MOCK_AUTH: string
}

interface ImportMeta {
  readonly env: ImportMetaEnv
}

declare global {
  interface Window {
    /** 仅调试用；不再有 qiankun 注入 */
    __ORGAUTH_DEBUG__?: boolean
  }
}

export {}
