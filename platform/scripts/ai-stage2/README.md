# AI 适配阶段 2 · 验收脚本（工具授权 + 参数约束）

> 用途：验收阶段 2 的参数约束 —— 真库上跑「两侧约束相同 / 约束冲突 / 普通请求不含该键」三条 HTTP。
> 只依赖 `param-fixture.sql`；租户与委托沿用阶段 0 / 阶段 1 的夹具。

## 前置

按顺序跑三个夹具（同一个租户 `T-ASOF-DEMO`）：

```powershell
$bin = 'D:\SoftWare\install\PostGreSQL13\bin'
$env:PGPASSWORD = '<口令>'
$psql = "$bin\psql.exe"

& $psql -h 127.0.0.1 -p 5432 -U postgres -d orgauth -v ON_ERROR_STOP=1 `
        -v split_at=2026-11-04T02:00:00Z -f ..\ai-stage0\fixture.sql
& $psql -h 127.0.0.1 -p 5432 -U postgres -d orgauth -v ON_ERROR_STOP=1 `
        -f ..\ai-stage1\agent-fixture.sql
& $psql -h 127.0.0.1 -p 5432 -U postgres -d orgauth -v ON_ERROR_STOP=1 `
        -f .\param-fixture.sql
```

`param-fixture.sql` 会同时补齐 `tool:call` 的授权链（资源类型 / 权限 / 两条 role_permission），
否则任何 `tool:call` 都会是 `NO_GRANT_IN_DIMENSION`——判定是按 `permission_code` JOIN 的。

## 三条请求

```powershell
$h = @('-H','Content-Type: application/json','-H','X-Tenant-Id: T-ASOF-DEMO')

# ① 两侧约束相同（PREFIX "alice@"）→ ALLOW，带 param_constraints
curl.exe -s @h -d '{\"subject\":{\"party_id\":\"P-AGENT1\",\"agent_id\":\"P-AGENT1\",\"on_behalf_of\":\"P-ASOF2\"},\"action\":\"tool:call\",\"resource\":{\"type\":\"tool\",\"id\":\"mail.send\",\"context_attributes\":{\"org_id\":\"OU_ASOF_DEPT1\",\"to\":\"alice@company.com\"}}}' `
  http://127.0.0.1:18084/api/v1/check

# ② 普通请求（无 agent）→ ALLOW，**不含** param_constraints 键
curl.exe -s @h -d '{\"subject\":{\"party_id\":\"P-ASOF2\"},\"action\":\"tool:call\",\"resource\":{\"type\":\"tool\",\"id\":\"mail.send\",\"context_attributes\":{\"org_id\":\"OU_ASOF_DEPT1\",\"to\":\"alice@company.com\"}}}' `
  http://127.0.0.1:18084/api/v1/check
```

冲突（③）需要在两次调用之间切换一条约束：

```sql
-- Agent 侧改成 bob@，与委托人侧 alice@ 不可交
UPDATE orgauth_authz.param_constraint SET value_json = '"bob@"'
 WHERE tenant_id = 'T-ASOF-DEMO' AND constraint_id = 'PC-AGENT-TO';
```

再打一次 ① 的请求 → 期望 `DENY` + `reason` 以 `PARAM_CONSTRAINT_CONFLICT: to` 开头 +
响应 `param_constraints: []`。跑完用下面的语句恢复：

```sql
UPDATE orgauth_authz.param_constraint SET value_json = '"alice@"'
 WHERE tenant_id = 'T-ASOF-DEMO' AND constraint_id = 'PC-AGENT-TO';
```

## 期望结果（本机实跑，2026-12-07）

| 场景 | 结论 | `param_constraints` |
|:--|:--|:--|
| ① 两侧 PREFIX `alice@` | `ALLOW` | `[{"param":"to","op":"PREFIX","value":"alice@"}]` |
| ② 普通请求 | `ALLOW` | **键不存在** |
| ③ 冲突（`bob@` vs `alice@`） | `DENY` + `PARAM_CONSTRAINT_CONFLICT: to` | `[]` |

③ 的审计证据（响应回 `[]`，但日志必须留两侧原始约束）：

```
param_constraints_result = CONFLICT
param_constraints_agent     = [{"op":"PREFIX","param":"to","value":"bob@"}]
param_constraints_delegator = [{"op":"PREFIX","param":"to","value":"alice@"}]
param_constraints_conflict  = {"param":"to", ...}
param_constraints           = []
```

## 注意（PREFIX / SUFFIX 的语义边界，v2.2）

两个算子都是**字节精确、大小写敏感**，且互不替代：

| op | 匹配 | 典型用法 | 用错的表现 |
|:--|:--|:--|:--|
| `PREFIX` | `value.startsWith(x)` | `db.`（按名字前缀） | 拿它写 `@company.com` → 永远不匹配（邮箱以本地部分开头） |
| `SUFFIX` | `value.endsWith(x)` | `@company.com`（域名限定） | 拿它写 `db.` → 永远不匹配 |

**域名边界要特别注意**：`"@sub.company.com"` **不是** `"@company.com"` 的后缀
（前者结尾是 `.company.com`）。所以：

- 只想放行**本公司域名**：`SUFFIX "@company.com"`（不含子域）；
- 想放行**子域**：`SUFFIX ".company.com"`；
- 想同时放行"本公司域名 + 其子域"：本版**表达不了**——同 `param` 的多条规则是**求交（AND）**，
  两条 SUFFIX 会不可满足。需要 OR 语义时应先扩展契约（例如给 `IN` 支持通配，或新增 `SUFFIX_ANY`）。

