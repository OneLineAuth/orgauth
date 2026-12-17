# AI 能力与治理：给 AI 代理的权限闸门

> 版本：v1.1 ｜ 更新日期：2026-12-16 ｜ 状态：已发布

OrgAuth 把 AI 代理（Agent）当成一种**受管主体**：AI 调工具、查数据、代你操作时，每一次动作都要过一道可解释、可审计的判定。**"AI 能帮你干活，但不能替你做主。"**

## 这篇讲什么（三行）

- 适合谁看：要把 AI 接进业务系统的人、评估 AI 安全边界的架构师、做 Agent/工具网关的开发者
- 读完能做什么：知道哪些 AI 能力已经在开源核心可用、怎么在线体验、怎么调用
- 预计耗时：10 分钟

## 九项能力（开源核心已提供）

| 能力 | 做什么 | 入口 / 说明 |
|:--|:--|:--|
| **工具调用闸门** | AI 调工具（如发邮件）先判定，再扣配额、再执行、再落账；四步写死在网关里 | `POST /api/v1/ai/tools/{tool}/invoke` |
| **参数约束** | 工具入参按范围策略校验（如收件人必须以 `alice@` 开头）；判定与执行用同一份参数 | `param_constraint`（挂在 `scope_policy` 上） |
| **配额** | 按人/工具/时间窗（DAY/MONTH）限次；扣减幂等，`request_id` 重放不重复扣 | `POST /api/v1/quotas/consume` |
| **审批闸门** | 高风险动作生成工单；批准后重新判定才放行；同参数复用同一工单 | `POST /api/v1/approvals/{id}/decide` |
| **检索网关** | RAG 检索先按权限过滤再排序；越权文档连分数都不出现 | `POST /api/v1/ai/retrieve` |
| **字段级掩码** | 同一份数据对不同人返回不同字段粒度：FULL / MASKED / HIDDEN | `field_policy` |
| **Agent 委托** | AI 代你办事时权限 = **Agent 角色 ∩ 你的角色**，不超过你；委托有起止时间 | `agent_delegation` |
| **问数 SDK** | 自然语言 → SQL 之前先注入行/字段权限；SDK 形态嵌入宿主进程使用 | `orgauth-ai-query`（无 HTTP 入口） |
| **MCP** | MCP 工具调用接入同一套判定 | `orgauth-mcp` |

另：**管理员代看（Act as）**——管理员可临时以某人身份查看业务只读视图，代看态下一次管理面写入/管理接口统一 `403 TS-ACTAS-1001`，只放行判定类只读接口；退出即恢复。

## 在线体验（5 分钟）

体验站：**<https://orgauth.cn>**（文档站：<https://orgauth.cn/docs/>）

1. 打开体验站，登录页点 **「一键登录（演示）」**（演示环境不注册、不需要口令）；
2. 顶部进入 **系统管理 → AI 沙箱试算**；
3. 选人：默认是演示管理员本人，也可以选「张伟（电厂A · 厂长）」做判定；
4. 动作选 `tool:call` → 对象类型选「工具」→ 工具选 `mail.send`；
5. 工具参数填 `to`（如 `alice@company.com`）与 `subject` → 点「开始检查」看判定；点「执行」走完整四步（判定 → 配额 → 执行 → 落账）。

演示数据里 `mail.send` 是 **MEDIUM** 风险、演示处理器**不发真邮件**（只回显参数 + 递增 `seq`）；配额有两条（AI 助手 5 次/日；默认 20 次/日）。把同一个 `request_id` 再执行一次，会看到 `replayed=true`、不再扣减、`seq` 不变——副作用只发生一次。

演示数据每天 **03:00（Asia/Shanghai）自动重置**；重置会清掉演示期间的执行记录与额度消耗。

> 注意：**执行工具**请用当前登录的管理员本人身份。若用「切换查看身份」或沙箱里以他人身份执行，会按代看边界返回 `403 TS-ACTAS-1001`（这是有意的只读边界，见 `KNOWN-LIMITATIONS.md`）。判定（试算）可以选任意人。

### 一个可讲的故事

同一次登录，在 AI 沙箱试算里选「张伟（电厂A-厂长）」、动作 `org:read`、对象 `OC-PLANTA`：**ALLOW**，`row_filters = [org_path UNDER OU_GROUP.OU_PLANTA]`，来源 `Role:PLANT_MANAGER;Sources:POSITION`；把对象换成 `OC-PLANTB`：**DENY**，原因 `ISOLATION_CROSS_UNIT`。同一套判定，AI 调工具与业务系统调 `/check` 用的是同一个引擎。

## 接口速览

```bash
# 1) 登录拿 token（演示环境可用一键登录接口，默认关闭、仅演示站开启）
curl -sS -X POST https://orgauth.cn/api/v1/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"〈演示站管理员口令〉"}'

# 2) 判定：张伟对 org:read 能不能看电厂A
curl -sS -X POST https://orgauth.cn/api/v1/check \
  -H "Authorization: Bearer $TOKEN" -H "X-Act-As: P-ZHANGWEI" \
  -H 'Content-Type: application/json' \
  -d '{"subject":{"party_id":"P-ZHANGWEI","acting_assignment_id":"ASG-ZW-PLANTA-MANAGER"},"action":"org:read","resource":{"type":"org","id":"OC-PLANTA","context_attributes":{"org_id":"OU-PLANTA"}}}'

# 3) 工具调用（四步编排；DENY/REQUIRE_APPROVAL 也是 HTTP 200，结论在 data.decision）
curl -sS -X POST https://orgauth.cn/api/v1/ai/tools/mail.send/invoke \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"request_id":"demo-mail-1","subject":{"party_id":"P-DEMO-001"},"action_code":"tool:call","input":{"org_id":"OU-GROUP","to":"alice@company.com","subject":"demo"}}'
```

响应字段：`decision`（ALLOW / DENY / REQUIRE_APPROVAL）、`reason`、`row_filters`、`field_policy`、`quota`（配额快照）、`approval_ticket_id`、`replayed`。完整字段见《API参考》。

## 边界与后续

- **开源核心已有**：判定引擎、工具网关、配额、审批闸门、委托、检索网关、问数 SDK、MCP、插件扩展点（见 `OPEN_CORE.md`）；商业版提供多租户运营面、审计与合规报告、可视化配置中心、行业连接器（见 `COMMERCIAL.md`）。
- **v1.1 规划**：AI 治理控制台（工具目录、配额策略、委托关系、检索试算、审计回放等 6 屏）；当前这些能力通过接口与「AI 沙箱试算」页面使用。
- **演示处理器** `mail.send` 只在 `demo` profile 注册；客户生产环境不启用 `demo`，需要自行实现 `ToolHandler`（见《二开指南》与 `platform/backend` 源码）。
- 已知限制见仓库根 `KNOWN-LIMITATIONS.md`。

## 相关文档

- 快速体验（在线体验地址与动线）
- 功能清单
- API 参考
- 二开指南
- 开源核心与商业版（OPEN_CORE.md）
