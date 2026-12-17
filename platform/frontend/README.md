# OrgAuth控制台 · 前端工程（v0.2）

> 由 `OrgAuth平台交互原型.html`（5 页、交互全为 `alert()`）升级而来的可开工工程。
> 接口以 **`platform/docs/契约/P0接口契约_v1.0.md`** 为唯一依据（2026-11-05 冻结 6 组 P0 接口）。
> 缺口与工作量：见 [`docs/原型差距与设计补齐清单.md`](./docs/原型差距与设计补齐清单.md)、
> [`docs/前端工作量重估_v1.0.md`](./docs/前端工作量重估_v1.0.md)。

> ⚠️ **本代码未经 `npm install` / 构建 / 类型检查验证**（执行环境无法运行命令）。
> 首次启动请预留半天处理依赖与类型问题。

---

## 1. 技术栈与关键决策

| 项 | 选择 | 说明 |
| :-- | :-- | :-- |
| 框架 | Vue 3.4 + `<script setup>` + TS | 工程规范 §6 |
| 构建 | Vite 5（普通 SPA，**不用 qiankun**） | 决策①：2 人 1 部署单元，微前端成本 > 收益；路由级懒加载分包替代 |
| UI | Element Plus 2.7（全量 + zh-cn locale） | — |
| 状态 | Pinia（setup store） | — |
| 路由 | Vue Router 4（history + 守卫） | 鉴权守卫链见 `router/index.ts` |
| 认证 | **OIDC 授权码 + PKCE**，`IdpAdapter` 隔离厂商差异 | 客户 IdP 未定，见 `src/auth/idp.ts` |
| HTTP | axios（信封解包、401 静默刷新、403 跳转） | 契约 §0.1 / §0.3 |

---

## 2. 快速启动

```bash
pnpm install          # Node >= 18.18
cp .env.example .env.development.local

# A. 无后端、只看前端：打开 mock 数据 + 开发用假 IdP
#   VITE_ENABLE_MOCK=true
#   VITE_DEV_MOCK_AUTH=true   # 仅 DEV 生效，生产构建强制忽略
pnpm dev              # http://localhost:15173（ORGAUTH_FRONTEND_PORT / VITE_PORT 可改）

# B. 接真实后端：填 VITE_PROXY_ORG / VITE_PROXY_ASSIGN / VITE_PROXY_AUTHZ；
#    认证模式与 OIDC 参数由后端 ORGAUTH_ADMIN_AUTH_MODE / ORGAUTH_OIDC_* 运行时下发
pnpm typecheck
pnpm build
```

**Mock 说明**：`VITE_ENABLE_MOCK=true` 时只 mock **已冻结**的 §1–§7（`src/api/mock`）。
未冻结接口（契约 §8）**不造假数据**，一律返回 `PendingContract` 占位，页面显示"契约未冻结"。

**认证链路**：登录页先读 `GET /api/v1/system/auth-config`（免鉴权）再渲染：
local → `POST /api/v1/auth/login` 拿后端 Token；oidc → IdP → `/auth/callback?code=&state=` → 换令牌 → `GET /auth/me` → 回跳原地址。
开发用 `VITE_DEV_MOCK_AUTH=true` 以本地假 IdP 跑通同一条链路，不联网。
**`VITE_AUTH_MODE` 已废弃**：同一个发布包按部署切换认证模式，不再重新构建。

---

## 3. 目录职责

```
src/
├─ main.ts                 # SPA 入口；注入 401/403 跳转处理器
├─ App.vue                 # 外壳：公开页极简 / 业务页含导航+时间轴+用户
├─ api/
│  ├─ endpoints.ts         # ⭐ 接口登记表，FROZEN / PENDING 一目了然
│  ├─ http.ts              # axios：信封解包、401 刷新重放、403 跳转、错误归一化
│  ├─ pending.ts           # PendingContract 工厂（契约 §8 专用）
│  ├─ auth.ts              # /auth/me
│  ├─ org.ts               # /org-tree、/org-units
│  ├─ change.ts            # preview / submit / execute（submit≠execute）
│  ├─ role.ts              # /roles/{id}/permissions
│  └─ check.ts             # /check（仅调试与沙箱，非前端权限来源）
├─ auth/
│  ├─ idp.ts               # IdpAdapter + OidcAdapter + MockIdpAdapter（PKCE）
│  └─ permissions.ts       # 权限点常量（待与后端码表核对）
├─ stores/
│  ├─ auth.ts              # 令牌 + 当前用户 + 登录/回调/登出
│  ├─ timeMachine.ts       # ⭐ 全局时间源（防抖/取消/骨架/只读）
│  ├─ changeWizard.ts      # 向导状态机（提交只到 PENDING）
│  ├─ orgTree.ts           # 扁平节点索引 + 懒加载 + 请求合并
│  └─ permission.ts        # UI 闸门（读 /auth/me 的 permissions）
├─ components/
│  ├─ OrgTree/index.vue    # ⭐ 万级虚拟滚动树（扁平节点 + 懒加载）
│  ├─ TimeMachine/index.vue# ⭐ 时间轴 + 只读警告条
│  └─ ChangeWizard/index.vue # ⭐ 四步向导 + 影响预览（契约 §4 五段）
├─ views/                  # Login / AuthCallback / Forbidden / Org / Person / Role / Resource / Change / NotFound
├─ types/                  # 与契约一一对应（common/check/org/change/role/auth）
├─ utils/                  # token（刷新）/ error / debounce / date / export
├─ styles/                 # variables（令牌）/ states（五态）/ index
└─ router/index.ts         # 路由 + 鉴权守卫
```

依赖方向：`views → components → stores → api → types/utils`；`api` 不 import `stores`；`types` 无运行时依赖。

---

## 4. 三个核心组件的实现决策

| 组件 | 决策 | 理由 |
| :-- | :-- | :-- |
| **OrgTree** | 固定行高 32px + 摊平数组 + `translateY` 切片 | 展开/收起不跳滚动位置；DOM 行数恒为视口行数+16；动态测量在万级树下会大量 reflow |
| | 懒加载按 `parent_id` + `depth=1`，判断用 `has_children` | 契约 §2 明确禁止用 `child_count`/`position_count` 猜 |
| | 树数据放 store（请求合并 + 索引） | 左树/列表/向导三处共用，一次时点切换只打一次请求 |
| **TimeMachine** | **防抖放 store**（300ms），组件只发事件 | 全局时间源；放组件会出现"两个组件各自防抖 → 两次请求" |
| | draft / committed 双状态：只读用 draft，请求用 committed | 拖进历史要**立即**锁定 UI，不能留 300ms 可写窗口 |
| | `AbortController` + epoch 双保险 | 只 abort 不够：旧响应可能晚到并覆盖新数据 |
| | 骨架延迟 120ms / 最短 200ms | 避免拖动时骨架闪烁 |
| **ChangeWizard** | 状态机在 Pinia（步骤守卫 + maxVisited + 草稿续跑） | 守卫可单测；跳步等于绕过校验 |
| | BLOCK 行**没有 checkbox**，只给 `fix_hint` | 有 checkbox 就会有人以为"勾掉就能执行" |
| | 只提交到 PENDING，执行在列表（`/execute`） | 契约 §5 / 裁决 Q7：两个动作，避免"算完即生效" |
| | 导出 CSV+BOM 兜底 | 不新增依赖；正式 Excel 见 G-09 |

---

## 5. 当前完成度

| 模块 | 状态 |
| :-- | :-- |
| 工程配置 / 类型 / API 层 | ✅ 完整（按契约 v1.0） |
| 时间轴 store（防抖/取消/骨架/只读） | ✅ 完整 |
| 虚拟滚动树（扁平节点 + 懒加载 + 三态样式） | ✅ 完整 |
| 变更向导 + 影响预览（五段 + 三级 + 勾选 + 导出） | ✅ 结构完整，未联调 |
| 登录 / OIDC 回调 / 403 / 401 刷新 | ✅ 结构完整，待客户 IdP 参数 |
| 组织/角色页 | 🟡 已接契约接口，缺联调 |
| 人员 / 资源页 | 🟡 骨架（接口未冻结 §8） |
| 变更列表 | 🟡 仅会话内单据（列表契约未冻结 B-08） |
| 权限沙箱 / 审计日志 | ❌ 未实现（P0，W5–W6） |
| 单元测试 | ❌ 无（建议引入 Vitest，未列入本次范围） |

---

## 6. 编码约定（只列会出事的）

1. **时间**：只传 `as_of` / `as_known_at`，取 `timeMachine.context`；禁止用 `new Date()` 推业务时点。
2. **租户**：请求体**禁止**出现 `tenant_id`（契约 §0.2，后端从 token 解析）。
3. **权限**：UI 用 `/auth/me` 的 `permissions`（`auth.can`）；`/check` 只用于沙箱/调试。
4. **只读**：写操作同时判 `tm.readOnly` 与 `auth.can(...)`；`disabled` 而非隐藏；禁止 `pointer-events`。
5. **接口**：路径只能取自 `api/endpoints.ts`；新增 PENDING 必须同步更新差距清单 §4。
6. **未冻结接口**：返回 `PendingContract<T>`，调用方先判 `__pending`，**禁止用 any 绕过**。
7. **409**：读 `ApiException.conflictChangeNo` 并给跳转，不要只弹"操作失败"。
8. **旁路请求**：详情抽屉/弹窗自建 `AbortController`；`timeMachine.load` 是单通道，共用会互相取消。
9. **样式**：颜色/间距只用 `styles/variables.scss`；状态块只用 `states.scss`。

---

## 7. 已知待办（不在本次改动内）

- `src/public-path.ts` 已废弃（原 qiankun 用），无引用，合并时删除即可（本环境无法执行删除命令）。
- 权限点码表、错误码总表需后端下发后替换占位。
- Excel 正式导出（G-09）、变更详情/回滚（G-18，v1.1）。
