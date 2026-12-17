import { fileURLToPath, URL } from 'node:url'
import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'

/**
 * OrgAuth控制台构建配置（普通 SPA）
 *
 * 决策（2026-11-05）：V1.0 **不做微前端**，不引入 qiankun / vite-plugin-qiankun。
 * 理由：只有 2 名前端、1 个部署单元；沙箱、样式隔离、通信、调试的成本远大于收益。
 * 替代方案：路由级懒加载分包（见 router/index.ts 的 () => import()）+ manualChunks。
 * G-24（微前端）关闭，移入 v1.1 评估。
 */
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), 'VITE_')

  // 端口/代理支持三层覆盖：shell 环境变量 > .env（VITE_*）> 不常用默认端口
  const frontendPort = Number(process.env.ORGAUTH_FRONTEND_PORT || env.VITE_PORT || 15173)
  const orgTarget = process.env.ORGAUTH_ORG_URL || env.VITE_PROXY_ORG || 'http://127.0.0.1:18081'
  const assignTarget = process.env.ORGAUTH_ASSIGN_URL || env.VITE_PROXY_ASSIGN || 'http://127.0.0.1:18083'
  const authzTarget = process.env.ORGAUTH_AUTHZ_URL || env.VITE_PROXY_AUTHZ || 'http://127.0.0.1:18084'

  return {
    // 部署子路径。大多数情况是 '/'，若部署到 https://host/console/ 则设 VITE_PUBLIC_PATH=/console/
    base: env.VITE_PUBLIC_PATH || '/', 

    plugins: [vue()],

    resolve: {
      alias: {
        '@': fileURLToPath(new URL('./src', import.meta.url))
      }
    },

    server: {
      host: '0.0.0.0',
      port: frontendPort,
      /**
       * 本地联调：三个后端默认监听 18081(org) / 18083(assign) / 18084(authz)。
       * 生产环境由网关统一入口，这里按路径前缀分发，模拟网关的路由行为。
       *
       * ⚠️ 顺序敏感：Vite（http-proxy-middleware）按声明顺序取第一个匹配项，
       *    更具体的路径必须写在 '/api' 之前，否则全被兜底规则吃掉。
       */
      proxy: {
        '/api/v1/check': {
          target: authzTarget,
          changeOrigin: true
        },
        '/api/v1/roles': {
          target: authzTarget,
          changeOrigin: true
        },
        // 以下三个是 authz 域的接口：漏配会被 '/api' 兜底到 org，表现为 500（不是 404）。
        '/api/v1/identity-links': {
          target: authzTarget,
          changeOrigin: true
        },
        '/api/v1/deny-rules': {
          target: authzTarget,
          changeOrigin: true
        },
        // ADR-016 集合型授权对象（列表/详情/创建/成员展开）也在 authz 域
        '/api/v1/collections': {
          target: authzTarget,
          changeOrigin: true
        },
        '/api/v1/insights': {
          target: authzTarget,
          changeOrigin: true
        },
        '/api/v1/resources': {
          target: authzTarget,
          changeOrigin: true
        },
        // 工具网关（契约 §9.1）：漏配会被 '/api' 兜底到 org，执行按钮表现为 404
        '/api/v1/ai/tools': {
          target: authzTarget,
          changeOrigin: true
        },
        // 身份视图也在 authz：漏了这条会被 '/api' 兜底到 org，表现为 500（不是 404）
        '/api/v1/auth': {
          target: authzTarget,
          changeOrigin: true
        },
        // v1.5 P2/P3：白标含插件 manifest 的 branding，插件宿主只在 authz，
        // 因此系统外观配置统一路由到 authz；漏配会被 '/api' 兜底到 org（无插件白标）
        '/api/v1/system': {
          target: authzTarget,
          changeOrigin: true
        },
        // 可见组织与"某人任职"：也在 authz，漏配会被 '/api' 兜底到 org（表现为 500）
        '/api/v1/visible-orgs': {
          target: authzTarget,
          changeOrigin: true
        },
        '/api/v1/parties': {
          target: authzTarget,
          changeOrigin: true
        },
        // org 域：组织树 / 组织单元 / 变更。注意顺序——'/api/v1/imports' 已有更具体的
        // '/api/v1/imports/persons' 排在它前面，这里新增的都不与其构成前缀关系。
        '/api/v1/org-tree': {
          target: orgTarget,
          changeOrigin: true
        },
        '/api/v1/org-views': {
          target: orgTarget,
          changeOrigin: true
        },
        '/api/v1/org-units': {
          target: orgTarget,
          changeOrigin: true
        },
        '/api/v1/org-changes': {
          target: orgTarget,
          changeOrigin: true
        },
        // ADR-019 v1.6：岗位主数据在 org 域；漏配会被 '/api' 兜底到 org（恰好也是 org，
        // 但显式声明可防止将来把 '/api' 默认目标改到别的服务时静默失配）。
        '/api/v1/positions': {
          target: orgTarget,
          changeOrigin: true
        },
        // 组织下当前任职与在职人数（GET /api/v1/org-assignments[...]）由 authz 提供：
        // 任职快照属于 authz 域，org 服务不跨 schema 直读。
        // ⚠️ 前缀必须是 /org-assignments，不能复用 /assignments —— 后者是 assign 服务的写接口
        //    （POST 建任职 / PUT / POST {id}/end），共用前缀会把写请求整体劫持到 authz。
        '/api/v1/org-assignments': {
          target: authzTarget,
          changeOrigin: true
        },
        // 刻意不为 /api/v1/assignments 配代理：该前缀属于 assign 的写接口，控制台不调用；
        // 若在这里指向 authz 就是本 bug，指向 assign 则 GET 会得到 405（掩盖"前缀已被占用"），
        // 落回 '/api' → org 得到 404，与"未实现/不属本服务"的语义一致。生产由网关按服务路由。
        '/api/v1/persons': {
          target: assignTarget,
          changeOrigin: true
        },
        '/api/v1/imports/persons': {
          target: assignTarget,
          changeOrigin: true
        },
        '/api/v1/imports': {
          target: orgTarget,
          changeOrigin: true
        },
        '/api': {
          target: orgTarget,
          changeOrigin: true
        }
      }
    },

    build: {
      // 受限环境（CI 沙箱）下 platform/ 可能不可写：用 ORGAUTH_DIST_DIR 把产物重定向到可写盘，
      // 不设置时仍是 dist，行为不变（与后端 -Dorgauth.build.root 同一思路）。
      outDir: process.env.ORGAUTH_DIST_DIR || 'dist',
      sourcemap: mode !== 'production',
      chunkSizeWarningLimit: 1200,
      rollupOptions: {
        output: {
          // 依赖分包：Element Plus 体积大，单独切出去，避免业务改动导致整包缓存失效
          manualChunks: {
            'vendor-vue': ['vue', 'vue-router', 'pinia'],
            'vendor-element': ['element-plus'],
            'vendor-axios': ['axios']
          }
        }
      }
    },

    css: {
      devSourcemap: true
    }
  }
})
