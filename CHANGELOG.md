# CHANGELOG

## v1.0.0-rc14（2026-12-16）

开源发布前的脱敏与清理（不改运行代码）：

- 公开文档与脚本中移除历史默认口令与内网地址；部署验证类文档改为「旧默认口令」表述；
- 7 个 Docker 演示脚本与 `install-v2.sh` 不再内置默认 `DB_PASS`，改为必须显式传入；
- `preflight-public.sh` 不再内置旧默认口令；探测口令改由 `ORGAUTH_PROBE_PASSWORD` 显式提供；
- 引流文章与文档站生成器中的旧公网 IP 统一改为 `https://www.orgauth.cn`；
- 内部部署证据与截图工作稿移出公开导出路径。

## v1.0.0-rc13（2026-12-16）

腾讯云首次部署收尾（文档/模板修正，不改运行代码）：

- `platform/deploy/nginx/orgauth.conf` 模板补 `/api/v1/ai/tools` → authz 路由
  （vite 代理表已有该前缀，nginx 模板漏配，导致 AI 工具网关经 nginx 落到 org 返回 404）；
- `platform/deploy/README.md` 补演示站说明：AI 工具网关需 `SPRING_PROFILES_ACTIVE="prod,demo"` 才注册 `mail.send` 演示处理器；
- 演示站部署同时开启 `ORGAUTH_ADMIN_AUTH_DEMO_LOGIN_ENABLED=true`。

## v1.0.0-rc12（2026-12-16）

部署后实测发现：AI 工具网关在 FORCE RLS 真库上调用返回 `404 TOOL_NOT_REGISTERED`（工具已在库中）。

### 修复

- `ToolExecutionStore` 的读/写方法补 `@Transactional`（`toolIsActive` / `find` 只读，`reserve` / `markSucceeded` / `markFailed` 读写）：
  此前这些方法在无事务上下文中调用 mapper，租户 GUC 未设置，`tool_registry` 被 RLS 过滤成 0 行 →
  `toolIsActive=false` → 误报 `TOOL_NOT_REGISTERED`。

### 说明

- 部署机同时启用 `SPRING_PROFILES_ACTIVE="prod,demo"` 以使演示处理器 `DemoMailSendToolHandler` 生效
  （演示站需要；客户生产不要加 `demo`）。

## v1.0.0-rc11（2026-12-16）

部署腾讯云时发现并修复：一键登录接口被管理端鉴权过滤器拦住返回 401。

### 修复

- `AdminAuthFilter.shouldNotFilter` 放行 `POST /api/v1/auth/demo-login`（与 `/auth/login` 同级）；
  此前未放行，导致登录页点「一键登录（演示）」返回 `TS-COM-9010 未认证或登录已过期`。
- `RateLimitFilter`：把 `/auth/demo-login` 归入登录限流桶（与 `/auth/login` 共用每 IP 每分钟次数），
  防止公开体验站被刷。

### 不变

- 一键登录仍默认关闭（`ORGAUTH_ADMIN_AUTH_DEMO_LOGIN_ENABLED=false`），仅演示站开启；
- 其余接口、权限、白名单行为不变。

## v1.0.0-rc10（2026-12-16）

部署前界面与登录体验调整（功能与接口行为不变）：

### 新增

- 登录页「一键登录（演示）」：仅当 `ORGAUTH_ADMIN_AUTH_DEMO_LOGIN_ENABLED=true` 且本地管理员凭据齐备时显示；后端新增 `POST /api/v1/auth/demo-login`（默认关闭，客户生产必须关闭）；审计记录带 `demo=true`；非构建期开关（符合 G2），口令不落仓库。
- 顶栏新增「开源」菜单：GitHub / Gitee 两个仓库入口（新窗口打开）。

### 变更

- 移除顶栏独立的「文档」按钮（「帮助」菜单里已有「打开文档站」）。

### 不变

- 认证模式、权限、白名单、`/api/v1/auth/login` 行为不变；一键登录未开启时登录页与 rc9 一致。

## v1.0.0-rc8（2026-12-15）

仅文案与页面标题调整，不改任何接口与行为：把「权限检查」页显式命名为 AI 入口。

### 变更

- 菜单与页面标题：`权限检查` → **`AI 沙箱试算`**（路由仍为 `/sandbox`，权限仍 `audit:read`，位于「系统管理」组）；
- 页面说明补充：AI 要调用某个工具（如发邮件）时也在此试算——会不会被拦、要不要审批、配额够不够；
- 工具参数区标题改为「AI 工具参数（判定与执行共用同一份）」（组件真正显示该区块时才会出现）；
- 集合页、角色页、引导页里指向该页的文案同步改名。

### 不变

- 判定逻辑、接口、权限、白名单（`TS-ACTAS-1001`）全部不变；
- 旧路径 `/sandbox` 不变，书签与链接不失效。

## v1.0.0-rc9（2026-12-15）

BUG-008：重复层级调整工单物化失败（无限重试）。**现场复验通过。**

### 现场复验

- 换 `orgauth-org.jar`、重启 org 后 ≤60 秒，`GET /api/v1/org-changes/stale` 返回 200、`data:[]`；
- 组织变更页 60 秒 13 次采样，告警文案命中 **0/13**，t0 与 t60 截图 md5 相同；
- 3 张逾期工单自动写入 `materialized_at`（未改库、未删单）；
- 报告：`01-OrgAuth\文档\测试\04测试执行\runs\stale-verify\stale告警自愈验证报告.md`。


BUG-008：重复 LEVEL_CHANGE 工单物化失败（无限重试）。

### 修复

- 物化器在 MOVE/LEVEL_CHANGE 前检查当前父；目标父已满足时记录“物化跳过”，继续 `markMaterialized`，不调用 `move`；
- `MoveExecutionService` 的“原地搬迁拒绝”保持不变，仅物化器层幂等；
- `ChangeMaterializer` 失败日志增加 `BizException.detail`。
## v1.0.0-rc7（2026-12-15）

BUG-007：代看态 `/workspace` 被预期 403 打成整页 `/403`。

### 修复

- `listPersonsPage` 支持 `forbiddenRedirect:false`；
- 代看态 `WorkspaceView` 不再请求 `/api/v1/persons`，主组织取 `/auth/me.act_as.primary_org_unit_id`，取不到回退 `visibleNodes[0]`；
- `http.ts` 对 `TS-ACTAS-1001` 只 reject、不触发整页 `/403`；其它 403 行为不变。

### 现场复验（2026-12-15）

rc7 仅更换前端后，测试团队 Playwright 复验 **TC-040 PASS / TC-105 PASS**：
代看态 `/workspace` 停留在 `/workspace`、无 `/403`、无 `NO_VIEW`；
「我的组织」=电厂A、可见组织 13 个、`visible-orgs` `reason=SCOPED`；
代看阶段 `/api/v1/persons` **0 次**（管理员态共 4 次，均 200）；退出代看后 `/person` 恢复 15 人。
## v1.0.0-rc6（2026-12-15）

BUG-005 / BUG-006：代看态 /workspace 仍不可用。

### 修复

- **BUG-005（visible-orgs 漏授权）**：visible-orgs 的按人查询只接 `ASSIGNMENT` 载体，漏掉
  `POSITION` 载体的角色授权；同时缺少 `COLLECTION` 范围分支。改为同时接受两种载体，并支持
  集合范围成员展开。未改 `/check` 的单任职语义。
- **BUG-006（前端视图时序）**：`orgTree.fetchViews` 增加在途 Promise 去重；`WorkspaceView`
  监听 `auth.me`/代看身份变化重新加载；无视图错误区分接口原因与未拿到视图。
## v1.0.0-rc5（2026-12-15）

BUG-003 / BUG-004 收口：代看态只读白名单 + 前端提示。不含其他改动。

### 修复

- **BUG-003（代看态可见组织矛盾）**：切换身份后刷新组织视图缓存；`/workspace` NO_VIEW 文案支持重新加载，
  代看态正确显示主组织与可见组织。
- **BUG-004（代看态可访问管理面）**：`AdminAuthFilter` 代看白名单（403 `TS-ACTAS-1001`）——
  代看态下除业务只读白名单（org-tree / org-views / check / visible-orgs / auth-me 等）外，
  管理面接口（persons / roles / org-changes 等）一律 403；路由守卫同步把代看态管理页重定向回 `/workspace`。

### 前端

- 代看态访问管理页被重定向时，提示一次「代看态仅可查看业务只读视图」（`router/index.ts` 守卫，
  退出代看后复位，不刷屏）。

## v1.0.0-rc4（2026-12-11）

只修一处：多身份切换的 403。不含其他改动。

### 修复

- **切换查看身份报 403「目标人员不存在或已停用」**：`ActAsService.switchAndAudit` 没有 `@Transactional`，
  它内部 `this.requireTarget(...)` 是同类自调用 → 绕过 Spring 代理 → 无事务 → `TenantRlsInterceptor` 不执行
  → 连接上没有 `app.current_tenant` → `orgauth_core.party` 被 FORCE RLS 过滤成 0 行 → 目标被判"不存在或已停用"。
  修法：给 `switchAndAudit` 加 `@Transactional`（非只读，因为它要写 `ACT_AS_SWITCH` 审计）。
  候选列表 `candidates()` 一直正常，因为它由 Controller 直接调用、代理生效。

### 新增护栏

- `ActAsTransactionalGuardTest`：`ActAsService` 中凡公开方法直接调 mapper，必须在方法上标 `@Transactional`；
  删掉注解即失败（失败信息直接指向"自调用绕过代理 → RLS 静默 0 行"）。

### 验证（本机真库 / RLS 开启）

- `POST /api/v1/auth/act-as` → 200，`party_id=P-ZHANGWEI`；
- 代看态 `POST /api/v1/check`（张伟 × 电厂B）→ `DENY` / `ISOLATION_CROSS_UNIT`；
- `DELETE /api/v1/auth/act-as` → 200，恢复管理员；
- 说明：`/auth/act-as` 的 `acting_party_id` 恒为 null 是设计（该接口不读 `X-Act-As`，否则切换会递归）；
  代看身份的回显在 `GET /api/v1/auth/me` 的 `act_as` 块。

### 同类问题第 4 次

同一根因（"以为事务/上下文在，其实不在"）已出现四次：V11 回填、配额 `TransactionTemplate`、
本次 act-as 自调用。三次修法相同：让事务真实存在，而不是给角色加 `BYPASSRLS` / 关 RLS。

## v1.0.0-rc3（2026-12-10）

本版只做"部署闭环"相关修复：把 rc2 在 Ubuntu 24.04 + PG16 真机从零重装时暴露的 4 个缺口补掉。
不含新功能。

### 修复

- **`demo-seed.sql` 场景段丢租户上下文**：文件中段 `RESET app.current_tenant` 之后仍对 FORCE RLS 表
  （`role` / `scope_policy` / `role_scope_policy` / `org_change_event`）做 INSERT，真机执行报
  `42501 new row violates row-level security policy for table "role"`，psql 退出码 3。
  改为场景段重新 `SET app.current_tenant = 'T-DEMO'`，文件末尾再 RESET。

- **发布包缺 V37–V45 共 9 个迁移**：`build-release.ps1` 的迁移收集写死 `for ($i = 1; $i -le 36; ...)`，
  自 V37 起新增的迁移从未进包。新库用旧包从零安装会缺表，`verify` 大面积 FAIL。
  改为动态枚举 + 版本号 1..max 连续性校验（缺号即构建失败）。

- **zip 解压后脚本无执行位**：Windows 打的 zip 不保留 unix mode，`./scripts/start.sh` 报
  `command not found`。手册 §2.2 补 `chmod +x` 说明。

- **空库冒烟口径未写清**：空库未回填快照时 `/check` 返回 `TS-AUTHZ-1005`，`smoke.sh` 判 PASS（引擎可用），
  但手册没说，容易被误判为失败。手册 §2.5 补"空库口径"。

### 新增护栏

- `SeedTenantContextGuardTest`：状态机扫描种子脚本，`RESET app.current_tenant` 之后若还有
  `orgauth_*` 的 DML 且中间无新 `SET`，测试失败。红/绿均已验证
  （注入 RESET → Failures: 1；还原 → 0）。

### 打包与发布链

- 发布包改为**从公开仓构建**（`orgauth-public` 内 `mvn package` + `pnpm build` + `build-release.ps1`），
  使"公开源码 → 发布包"可复现；此前只能从私有开发仓构建。
- `VERSION`、`platform/ops/`、`platform/license/` 公钥材料、6 份对外文档纳入 `PUBLIC_PATHS`（包内所需输入）。
- `platform/frontend/pnpm-workspace.yaml` 增加 `strictDepBuilds: false`：pnpm 10+ 默认阻断依赖构建脚本，
  导致 `pnpm install --frozen-lockfile` 非零退出、`verify-public` 的"可构建"项失败（实测 build/typecheck 本身成功）。
- 包内 `docs/deployment-manual_v1.0.md` 改为指针文件；权威手册随包发布为 `docs/deployment-manual_v1.1.md`
  （直接复制 `platform/deploy/README.md`，不手抄）。

### 测试驱动修复（2026-12-11 追加）

- **多身份切换入口不显示（GAP-01，前端时序）**：`App.vue` 原在 `onMounted` 里一次性判断
  `isAdmin` 后调用 `actAs.loadCandidates()`，而 `isAdmin` 依赖异步的 `auth.me`，
  挂载瞬间为 `false` ⇒ 接口从未被调用 ⇒ `actAs.enabled` 恒为 `false` ⇒ 顶栏「切换查看身份」永不渲染
  （测试团队实测：只有 `/auth/me`，没有一次 `/api/v1/auth/act-as`）。
  改为 `watch(isAdmin, …, { immediate: true })`；按钮仍受 `actAs.enabled` 控制，未改成无条件显示。
  同时给 `build-release.ps1` 增加断言：`web/` 入口 chunk 必须含 `auth/act-as`，否则打包失败
  （防止再出现"部署了旧 web"）。

- **重复身份映射报 503（BUG-002）**：`identity_link` 唯一约束冲突原被全局兜底成
  `503 TS-COM-9017 / retriable=true`（"数据库暂时不可用"），前端只渲染 message、不显示 code/trace_id。
  新增 `TS-IDL-1001 / 409`，`data.retriable=false`；前端错误区展示 `HTTP 状态 · 错误码 · trace_id`。

### 部署验证

- Ubuntu 24.04.5 / PostgreSQL 16.16 / OpenJDK 17.0.21，**从空库重装**：迁移 45 个、`verify` 108/108、
  `WARN(BYPASSRLS)` 0、三服务仅监听 127.0.0.1、`smoke.sh` 退出码 0。
- 演示数据：`init-demo` → 快照回填（幂等）；`demo-seed` 后组织树 30 节点、张伟 `org:read` ALLOW。

## v1.0.0-rc2（2026-12-10）

### 修复

- **快照 upsert 权限冲突**：`AuthzSnapshotMapper.upsertAssignment` 从 `ON CONFLICT ... DO UPDATE` 改为 `DO NOTHING`。`authz_assignment_snapshot` 是只增表，`orgauth_app` 无 UPDATE（V36 自检），原 SQL 在 Ubuntu/PG16 首次回填即 `permission denied`，导致 `/check` 恒 `TS-AUTHZ-1005`。
- 行为：同 `(tenant_id, assignment_id, version_no)` 重复同步忽略；`synced_at` 不刷新（只用于观测，不参与判定/水位）。

- 移除 `LoginView.vue` 的 `VITE_DEMO_MODE` / `VITE_DEMO_PASSWORD_HINT`：按 G2（禁止构建期行为开关）清理；该开关在历次发布构建中均为未设置状态，分支已被 tree-shake，**删除不产生可观察行为变化**。

- 修复 `smoke.sh` 第 4 步：`verify.sql` 改用 `ADMIN_DB_USER`（`orgauth_migrator`）执行。原用 `DB_USER`(`orgauth_app`) 会在 105–107 的 `SET ROLE` 处 permission denied，导致新环境首次冒烟必失败（rc1 未暴露：`run-all.sh`/`clean-revalidate.sh` 都用 migrator/postgres）。

### 新增护栏

- `AppendOnlyUpsertGuardTest`：从 V36 解析只增清单，禁止 mapper 对只增表使用 `DO UPDATE`。

### 手册

- 7 处修订：§0 作为唯一建角色入口、V1..V45、Ubuntu 22.04/24.04 差异、Nginx 默认站、admin party、§2.6 必做说明。
- 发布包内 `.sh/.sql/.service/.conf` 强制 LF，修复 rc1 包 CRLF 导致 `bash\r` 的问题。

### 已知限制

- rc1 的 D1–D4 是在 CentOS7/PG14 + 已回填快照下验证；未覆盖 local 模式 + 首次快照回填组合，rc2 已补。
## v1.0.0-rc1（2026-12-09）

### 已实现

- 组织/任职/授权判定底座：多租户 + FORCE RLS、双时态组织、判定 v2、集合/范围/字段策略、隔离闸门、审批闸门、配额、工具网关。
- 控制台与公开导出：`verify-public` 7/7（弱凭据/占位/商业模块泄漏均为 0）。

### 本版修复

1. **检索网关资源归属**：`RetrievalGateway` 曾把 `party_id` 当资源 `org_id`，导致 `/api/v1/ai/retrieve` 恒 403；改为从 `resource_ownership` 取归属，未登记 409 `RETRIEVAL_VIEW_UNOWNED`。
2. **V11 历史单号回填**：FORCE RLS 下 migrator 的 UPDATE 静默 0 行；V11 改为 `SET ROLE orgauth_sys`，新增 V45 对已有库回填，verify 新增 105–108。
3. **配额事务 GUC**：`QuotaTransactionConfig` 的 `TransactionTemplate` 不触发 RLS 拦截器，事务内补 `set_config('app.current_tenant', ?, true)`；tool 维度缺 `tool_name` 由 409 改 400。
4. **迁移 DML 护栏**：`MigrationDmlGuardTest` 要求迁移 DML 带租户上下文或 sys 角色。
5. **事务 GUC 护栏**：`TransactionGucGuardTest` 要求 `new TransactionTemplate` 的文件显式设租户 GUC。

### 部署

- 已在虚机（CentOS 7.9 / PG 14.25）完成建库、V1..V45、108 项 verify、D1/D2/D3/D4；腾讯云未接。
- 首推未执行（备案未完成）。
