# OrgAuth · 组织权限底座

**面向企业与 AI 代理的组织权限判定内核**：把"谁、在什么时点、以什么身份、对哪个资源、能做什么"
做成一次**可解释、可回放、可审计**的判定，并与组织、任职、岗位、角色、范围、资源、配额、审批串成一条链路。

> 不是 IGA，也不是网关。判断"能不能"、给出"为什么"、留下"谁批的"，这三件事 OrgAuth 只做一次，所有业务系统共用。

> **在线体验**：<https://www.orgauth.cn>（登录页点「一键登录（演示）」即可；演示数据每天 03:00 自动重置） ｜ **文档站**：<https://www.orgauth.cn/docs/>

---

## 目录

- [为什么需要它](#为什么需要它)
- [AI 时代：给 AI 装上权限闸门](#ai-时代给-ai-装上权限闸门)
- [能力地图](#能力地图)
- [工程保证（这不是形容词，是能检查的事实）](#工程保证这不是形容词是能检查的事实)
- [适用与不适用](#适用与不适用)
- [架构](#架构)
- [仓库结构](#仓库结构)
- [快速开始](#快速开始)
- [生产部署](#生产部署)
- [文档](#文档)
- [开源与商业的边界](#开源与商业的边界)
- [版本状态与路线图](#版本状态与路线图)
- [许可](#许可)

---

## 为什么需要它

| 现实 | 后果 |
|:--|:--|
| 组织一改，权限全乱 | 拆分/合并/调岗靠手工清 3 个系统的权限 |
| 行级权限写死在每个接口里 | 换个组织要改代码；审计问"为什么他能看"答不出 |
| 一人多任职、隔离单元、时点语义 | 用 RBAC 硬拼，越拼越像补丁 |
| AI 要调工具、查数据 | 要么不敢上，要么上了就是裸奔 |
| 合规要回放"当时" | 只能查到今天的权限，查不到当时的 |

OrgAuth 的做法：**组织语义 + 双时态 + 行/字段级 + 可解释判定** 收进一个内核，业务系统只调一次 `/check`。

## AI 时代：给 AI 装上权限闸门

> **"AI 能帮你干活，但不能替你做主。"**

AI 代理（Agent）调工具、查数据、代你操作时，**每一次动作都要过一道判定**，且这道判定不是它自己说"我有权限"。

| AI 能力 | 做什么 | 状态 |
|:--|:--|:--:|
| **工具调用闸门** `POST /api/v1/ai/tools/{tool}/invoke` | AI 调工具（如发邮件）先判定 → ALLOW / DENY / REQUIRE_APPROVAL | ✅ 开源 |
| **参数约束** | 工具入参按范围策略校验（如收件人必须以 `alice@` 开头），判定与执行用同一份参数 | ✅ 开源 |
| **配额** | 按人/工具/时间窗限次，扣减幂等，超限直接拒（重放不重复扣） | ✅ 开源 |
| **审批闸门** | 高风险动作生成工单；批准后重新判定才放行；同参数复用同一工单 | ✅ 开源 |
| **检索先过滤后排序** `POST /api/v1/ai/retrieve` | RAG 检索时先按权限过滤，再排序；越权文档**连分数都不出现** | ✅ 开源 |
| **字段级掩码** | 同一接口对不同人返回不同字段粒度（FULL / MASKED / HIDDEN） | ✅ 开源 |
| **问数 SDK**（`orgauth-ai-query`） | 自然语言 → SQL 之前先注入行/字段权限（由宿主进程嵌入使用） | ✅ 开源 |
| **Agent 代声明（act-as）** | AI 代你办事时，权限 = **Agent 角色 ∩ 你的角色**，不超过你；可审计、可撤销 | ✅ 开源 |
| **MCP 对接**（`orgauth-mcp`） | MCP 工具调用接入同一套判定 | ✅ 开源 |

**当前控制台能看到的 AI 入口**：「系统管理 → **AI 沙箱试算**」——选一个人、一个工具（演示为 `mail.send`），
走四步编排：主体 → 动作 → 资源 → 工具入参 → 判定 → 执行，判定结果里直接显示参数约束、配额快照（Agent 分支）与审批工单。

> 完整的「AI 治理」控制台面板（工具目录、配额策略、委托关系、检索试算、审计回放 6 屏）在 **v1.1** 路线图中；
> 当前的配额/审批/委托/检索以 **API + 沙箱**形式提供，接口已按契约冻结。详见 `KNOWN-LIMITATIONS.md`。

## 能力地图

**一、组织与人事（org / assign）**

- 多视图组织树（行政 / 管理 / 虚拟）、法人实体、组织编码、层级维护
- 人员、任职（主职/兼任/一人多岗）、岗位、任职与岗位时间窗
- 组织变更：拆分 / 合并 / 撤销 / 层级调整；影响预览 → 审批 → 执行 → 回滚；变更锁与幂等物化
- 业务只读视图（给 HR / 内审 / 管理员看的只读页）

**二、授权模型（authz）**

- 角色、权限点、角色范围策略（组织子树 / 集合 / 自定义表达式）、时间窗
- 集合型授权（集合成员按版本物化，引用旧版本的判定不被自动改写）
- 禁止事项（显式 deny，与授权求交时 DENY 优先）
- 隔离单元（非法人机构间默认拒绝，越权需显式穿透授权）
- 双时态：`as_of`（业务时点）+ `as_known_at`（审计举证时点）

**三、判定与数据范围**

- `POST /api/v1/check`：`ALLOW / DENY / REQUIRE_APPROVAL` + `reason` + `grant_sources` + `row_filters` + `field_policy` + `decision_path`
- 行级范围以结构化过滤条件输出（`UNDER` / `ISOLATION` / `COLLECTION` / `SELF`…），由 SDK 或问数层翻译成 SQL
- 批量判定、可解释路径、决策日志（只增）
- 沙箱试算（`/sandbox`，即「AI 沙箱试算」页）：先试算再改权限

**四、集成与扩展**

- `orgauth-spi` 扩展点：ScopeResolver / SubjectResolver / ApproverResolver / ConditionEvaluator
- 插件宿主（`orgauth-plugin-host`）与示例插件（`samples/`、`plugins/`、`solutions/`）
- Java SDK（`platform/sdk-java`）
- 契约与错误码登记制（`reason` 前缀、错误码表、`trace_id` 贯穿）
- MCP（`orgauth-mcp`）

## 工程保证（这不是形容词，是能检查的事实）

| 保证 | 做法 |
|:--|:--|
| **数据层强隔离** | 所有业务表 **FORCE RLS**；应用角色无 `BYPASSRLS`，跨租户只能靠切角色取数；verify 含 105–108 专项 |
| **审计不可篡改** | 审计日志 / 快照 / 导入行等 7 张表**只增**（V36 自检 + 护栏双重卡）；对只增表用 `DO UPDATE` 会被护栏拦下 |
| **判定可解释** | 每次 `/check` 返回 `reason` / `grant_sources` / `decision_path`；可回放"当时按哪版策略、谁批的" |
| **迁移可重复** | `platform/sql` 是 DDL 唯一来源；`run-all` 不跳过版本，靠脚本幂等；自带 108 项结构自检 |
| **"先红"护栏** | ArchUnit 与源码扫描护栏（RLS 回填、事务 GUC、只增表 upsert、代看白名单…）从真实事故长出来，每个都能在注入错误时失败 |
| **失败关闭** | 策略缺视图、缺映射、取不到隔离单元 → 拒绝，不回落租户；不"静默 0 行" |

## 适用与不适用

**适用**

- 中大型集团 / 多法人 / 多隔离单元企业："组织一改，权限全乱"
- 已有系统的行级权限写死在业务代码里，换个组织就要改代码
- 要上 AI 但不敢让它碰数据：需要"AI 调工具/查数据先过判定"的闸门
- ISV / 集成商做行业方案：需要一个可嵌入、可插件扩展、带审计的权限层
- 合规 / 审计驱动：要回答"某年某月某日，谁以什么身份、依据哪条规则、批准了什么"

**不适用（说清楚，避免卖错）**

- **不是 IdP**：不做认证、不发 token、不管密码与 MFA（对接你们的 AD / OIDC）
- **不是 IGA 全家桶**：不做账号生命周期、不做自助申请门户（可接）
- **不是数据脱敏引擎**：字段策略只管"能看/掩码/隐藏"，不做泛化/差分隐私
- **不是网关**：不做流量治理、限流熔断（判定在业务侧调用）

## 架构

```
┌────────────── 控制台 Vue3 + Element Plus ───────────────┐
│ 组织架构 · 人员 · 岗位 · 角色权限 · 集合 · 禁止事项 · 资源  │
│ 组织变更 · 账号绑定 · 导入 · AI 沙箱试算 · 权限概览 · 运维   │
└───────────────────────┬─────────────────────────────────┘
                        │  /api/v1/**
┌───────────────────────▼─────────────────────────────────┐
│ orgauth-org   组织/岗位/组织树/变更/物化      (18081)     │
│ orgauth-assign 人员/任职/导入/身份绑定        (18083)     │
│ orgauth-authz 判定/角色/集合/配额/审批/检索   (18084)     │
│ orgauth-common  RLS 拦截器 · 租户上下文 · 错误码 · 审计    │
└───────────────────────┬─────────────────────────────────┘
                        │ PostgreSQL 13/14/16（FORCE RLS / 双时态 / 只增表）
```
共享 `orgauth-contract`（契约 DTO）、`orgauth-spi`（扩展点）、`orgauth-plugin-host`（插件）、
`orgauth-ai-query`（问数 SDK）、`orgauth-mcp`（MCP）、`orgauth-sdk-java`（Java SDK）。

## 仓库结构

```
platform/backend      Spring Boot 3.2 · JDK 17 多模块后端
                        authz / org / assign / core / contract / spi / common
                        plugin-host / mcp / ai-query / test / archtest
platform/sql          PostgreSQL 迁移脚本（V1..V45）与结构自检（verify 108 项）
platform/frontend     管理控制台（Vue 3 + Vite + TypeScript + Element Plus）
platform/deploy       部署手册、启动脚本、nginx、systemd、env 模板
platform/scripts      运维、演示、导出与发布自检脚本
platform/test         集成测试与夹具
platform/sdk-java     Java SDK
platform/docs         对外文档（产品/功能/接入/使用）
samples               示例插件与合规夹具
solutions             二次开发方案模板
plugins               插件目录
```

## 快速开始

要求：**JDK 17、Maven 3.9+、Node.js 18.18+、pnpm、PostgreSQL 13+**。

```bash
# 1) 建库 + 迁移（幂等；会跑 checks/verify.sql 与 orphan_check.sql）
cd platform/sql
./run-all.sh --host 127.0.0.1 --db orgauth --user <迁移账号>

# 2) 后端（三个服务：org 18081 / assign 18083 / authz 18084）
cd platform/backend
mvn -DskipTests -pl orgauth-org,orgauth-assign,orgauth-authz -am package
# 分别 java -jar 启动三个模块的 target 包（端口见各模块 application.yml）
# Windows 开发可用 ./start-all.ps1；Linux 生产用 platform/deploy/start.sh

# 3) 前端
cd platform/frontend
pnpm install --frozen-lockfile
pnpm run typecheck
pnpm run dev
```

> 需要演示数据？在迁移后执行 `platform/scripts/demo` 下的 seed 脚本（`demo-seed.sql` / `ai-demo-seed.sql`），
> 再做一次快照回填；具体步骤见部署手册 §2.6。

## 生产部署

**权威手册**：[`platform/deploy/README.md`](platform/deploy/README.md) —— 覆盖 CentOS 7 / Ubuntu 22.04+、PostgreSQL 13/14/16、
systemd、nginx、env 矩阵、故障排查与升级。

本仓库**不提供预编译发布包（Binary Release）**，请从源码构建（见上「快速开始」）。

## 文档

| 你想干什么 | 看这个 |
|:--|:--|
| 先看看它长什么样 | [`platform/docs/01-对外/快速体验.md`](platform/docs/01-对外/快速体验.md) |
| 了解定位与价值 | [`platform/docs/01-对外/产品简介.md`](platform/docs/01-对外/产品简介.md) · [`platform/docs/使用文档/平台全貌_v1.0.md`](platform/docs/使用文档/平台全貌_v1.0.md) |
| 搞懂 5 个核心概念 | [`platform/docs/01-对外/五个核心概念.md`](platform/docs/01-对外/五个核心概念.md) |
| 看功能清单 | [`platform/docs/01-对外/功能清单.md`](platform/docs/01-对外/功能清单.md) |
| AI 能力（工具闸门 / 配额 / 审批 / 检索 / 委托） | [`platform/docs/01-对外/AI能力与治理.md`](platform/docs/01-对外/AI能力与治理.md) |
| 30 分钟接入 | [`platform/docs/接入指南_30分钟_v1.0.md`](platform/docs/接入指南_30分钟_v1.0.md) · [`platform/docs/01-对外/接入实战_报表与OA.md`](platform/docs/01-对外/接入实战_报表与OA.md) |
| 调 API | [`platform/docs/01-对外/API参考.md`](platform/docs/01-对外/API参考.md) |
| 做二次开发 | [`platform/docs/01-对外/二开指南.md`](platform/docs/01-对外/二开指南.md) · `platform/backend/README.md` |
| 部署 | [`platform/deploy/README.md`](platform/deploy/README.md) |
| 操作手册 | [`platform/docs/使用说明书_v1.0.md`](platform/docs/使用说明书_v1.0.md) |

## 开源与商业的边界

**Apache-2.0 开源**：判定内核 + 组织/任职/变更 + 行级/字段级 + 审计事实 + 插件框架 + SDK + 控制台。
**商业版**（私有，`-Pcommercial` 构建）：让它在真实企业里**长期合规、接得进现有系统**的能力（许可与试用、离线激活、审计与合规报告、多租户运营面、连接器包等）。

边界原则写死在 [`OPEN_CORE.md`](OPEN_CORE.md) 与 [`COMMERCIAL.md`](COMMERCIAL.md)：
不阉割内核、不靠锁功能收钱、商业价值放在"集成成本与长期运维合规"上。

## 版本状态与路线图

- 当前版本：`1.0.0-rc9`（见 `VERSION` 与 `CHANGELOG.md`）
- 已知限制：见 [`KNOWN-LIMITATIONS.md`](KNOWN-LIMITATIONS.md)（字段策略 / 时间窗 / 自定义表达式暂无配置入口等，计划 v1.1 补）
- v1.1：**AI 治理控制台**（工具目录 / 配额策略 / 委托关系 / 检索试算 / 审计回放）、配置面补齐

## 许可

- 代码：**Apache License 2.0**，全文见 [`LICENSE`](LICENSE)
- 版权与归属：见 [`NOTICE`](NOTICE)
- 名称与 logo：**不随代码授权**，见 [`TRADEMARK.md`](TRADEMARK.md)
- 贡献：提交前读 [`CONTRIBUTING.md`](CONTRIBUTING.md)（含门禁命令、契约先行规则与贡献授权条款）
- 安全：不要开公开 issue，按 [`SECURITY.md`](SECURITY.md) 的渠道报告

---

联系：`contact@orgauth.cn` · 官网（筹备中）：`https://www.orgauth.cn`
