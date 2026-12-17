# OrgAuth可观测指标口径 v1.0（授权域 + 运维）

**适用范围**：`orgauth_authz.authz_decision_log`、`orgauth_org.org_change_event`、`orgauth_authz.scope_policy / role_scope_policy`。  
**配套 SQL**：[metrics.sql](./metrics.sql)。每条 SQL 上方都注明「执行 schema / 需要角色 / 返回什么 / 多少算异常」，本文只解释口径与坑。  
**不引入** Prometheus / Grafana / Exporter：先用 `psql` 取数 + 阈值人工/脚本判断，后续再接采集。

---

## 0. 执行约定（先看，否则数字会假）

| 项 | 约定 |
|:--|:--|
| 跨租户汇总 | 必须用 `orgauth_audit` 或 `orgauth_sys`。二者 `BYPASSRLS`；用 `orgauth_app` 只会看到当前租户 |
| 单租户核对 | 可用 `orgauth_app`，但同一会话必须先 `SET app.current_tenant = '<tenant_id>'` |
| 时区 | 时间桶统一按东八区：`created_at AT TIME ZONE 'Asia/Shanghai'`，与月分区边界一致 |
| 时间窗口 | 判定量表默认 24h/30d/7d；延迟默认 24h；都靠 `created_at` 分区裁剪 |
| 身份自检 | `metrics.sql` 第 0 段：`rolbypassrls=false` 且要跨租户 → 停止取数，换角色 |

> RLS 是 `ENABLE + FORCE`：缺失 `app.current_tenant` 时策略求值为 UNKNOWN，返回 **0 行**。  
> “查出来是 0”不等于“真的没有”，先确认身份与租户上下文。

---

## 1. 指标总览

| # | 指标 | 一句话口径 | SQL 段 | 异常阈值（建议初值） |
|:--|:--|:--|:--|:--|
| 1 | 判定量 | 按东八区小时/天统计 `authz_decision_log` 行数，`client_id` 排除 `SANDBOX`，NULL 单独成组 | 1A/1B/1C | 有流量租户某小时为 0，或较过去 7 天同“星期几+小时”均值下降 > 50% |
| 2 | 延迟 P95 | 对真实调用（排除 SANDBOX）的 `latency_ms` 取 `percentile_cont(0.95)` | 2A/2B | P95 > 50ms 预警，> 200ms 严重；样本 < 20/小时不看 |
| 3 | DENY 占比 | `DENY / 总判定`，按小时；DENY 是业务拒绝，不是 5xx | 3A/3B | 较 7 天同时段翻倍，或单小时 > 10%；> 30% 异常 |
| 4 | 待物化变更 | `status='EFFECTIVE' AND materialized_at IS NULL` 且 `effect_date` 已过完整自然日 | 4A/4B | > 0 即异常；> 10 或最大超期 > 72h 严重 |
| 5 | 孤儿策略 | 启用中的 `scope_policy` 无当前态 `role_scope_policy` 引用；另报悬空组织引用 | 5A/5B | 孤儿 > 10 或占比 > 20%；悬空组织引用 > 0 必须处理 |

---

## 2. 指标 1：判定量

**口径**：`authz_decision_log` 在时间桶内的行数，一个 `log_id` 算一次判定；按 `tenant_id + 时间桶 + client_id` 分组。

- **排除沙箱**：`client_id IS DISTINCT FROM 'SANDBOX'`。  
  `client_id` 是三态（V22 注释）：`NULL`=未登记调用方（历史行/未配 Key）、`SANDBOX`=控制台沙箱、其他=凭据名。
- **NULL 单列**：不过滤、不 `COALESCE` 成 `'UNKNOWN'` 并入其他调用方，而是让 `client_id IS NULL` 自己成一组；结果里同时给 `is_null_client` 便于采集侧识别。
- **不要用 `count(DISTINCT client_id)` 当判定量**：它统计的是调用方个数，不是判定次数。
- **不要用 `client_id <> 'SANDBOX'`**：SQL 三值逻辑会把 `NULL` 行一起排除，历史流量被静默少算。这是本指标最容易算错的地方。
- **按天/按小时都按东八区**：直接 `date_trunc` 一个 `timestamptz` 会跟随会话 TimeZone，跨时区部署会错位。

**异常判断**：判定量本身没有绝对值，重点看“断流”和“突变”。建议先积累 7 天，按“租户 × 星期几 × 小时”算均值，低于均值 50% 或为 0 且该租户前一周同桶 > 0，即告警。

---

## 3. 指标 2：延迟 P95

**口径**：`percentile_cont(0.95) WITHIN GROUP (ORDER BY latency_ms)`，按租户 + 小时分组；只统计 `SANDBOX` 之外的真实调用，保留 `NULL client_id`（它同样是真实流量）。

- `percentile_cont` 是**连续插值**，不是“排序后取第 95% 个”；与 `percentile_disc` 的差异在小样本时明显。
- 必须 `GROUP BY` 到有意义的桶，并加 `HAVING count(*) >= 20`；样本太少的 P95 没有解释力。
- 不要先算每小时平均延迟再对这些平均取 P95：那会抹掉长尾。P95 只能从原始 `latency_ms` 算。
- 延迟单位是毫秒（`latency_ms INT`）；`/check` 的 SLA 基线是 50ms。

**异常判断**：P95 > 50ms 预警，> 200ms 严重；同时看 `max_latency_ms` 是否出现毛刺。若 P95 与 5xx 同涨，优先查数据库/依赖，不要先怀疑策略。

---

## 4. 指标 3：DENY 占比与 5xx（必须分开讲）

**口径**：`count(*) FILTER (WHERE decision='DENY') / count(*)`，按租户 + 小时。3A 排除 SANDBOX，3B 含 SANDBOX 作对照。

### 4.1 DENY 不是错误

`decision` 只有 `ALLOW` / `DENY` 两个值（V5 CHECK）。DENY 表示“按当前策略和时点，这次请求不应通过”，包括：

- 无权限、策略未命中；
- 显式拒绝规则（V21 `explicit_deny_rule`）命中；
- 时态查询的 `as_of / as_known_at` 不匹配；
- Fail-closed（依赖不可用、上下文缺失）——这一类才是“异常 DENY”。

**DENY 占比说明拦截生效，不等于服务失败。** 把 DENY 当错误率，会掩盖真正的 5xx；把 5xx 当 DENY，会误判为策略误配。

### 4.2 5xx 不在本表

`authz_decision_log` 没有 HTTP 状态码、没有错误类型字段。5xx 必须从**网关/服务访问日志**取，按 `trace_id` 与判定日志关联（`authz_decision_log.trace_id`）。`metrics.sql` 3C 是关联骨架，需替换 `<gateway_log_table>`。

**异常判断**：

| 信号 | 含义 | 阈值 |
|:--|:--|:--|
| DENY 占比突变 | 批量越权探测 / 策略误配 / 某调用方凭据失效 | 较 7 天同时段翻倍，或 > 10% |
| DENY 且延迟高 | 可能是 Fail-closed（依赖超时后拒绝） | 与 P95/5xx 联合看 |
| 5xx 率 | 服务端错误 | > 0.1% 预警，> 1% 严重 |

> 建议把 DENY 拆成“正常拒绝”和“Fail-closed 拒绝”两类，但当前表没有 reason 字段；短期只能靠 `latency_ms` 偏高 + 5xx 关联做近似，中期应补拒绝原因枚举（走 DDL 变更单）。

---

## 5. 指标 4：待物化变更数

**口径**：`org_change_event` 中 `status='EFFECTIVE' AND materialized_at IS NULL`，且 `effect_date <= 东八区今天 - 1`（已过一个完整自然日）。

- `materialized_at` 由 V10 增加：NULL = 工单已定稿但数据尚未落库。
- 不能用 `created_at/updated_at` 算“超 24h”：工单可以提前执行，生效日却在未来；未来生效的 EFFECTIVE 不算超期。
- 用 `effect_date` 而不是 `executed_at`，因为物化驱动器按生效日扫描（V10 的 `idx_oce_due_materialize`）。
- 同时看 `materializing_at`：V12 的租约超过 10 分钟未收尾，说明物化进程崩溃，`stale_lease_cnt > 0` 要处理。

**异常判断**：超期数 > 0 即异常；> 10 或最大超期 > 72h 严重。先查物化 Job 是否在跑、租约是否卡住、`effect_date` 是否被错误写成过去。

---

## 6. 指标 5：孤儿策略数

**口径**（本文件定义，避免各人各算）：

- **A. 未挂载孤儿**：`scope_policy.is_active = true`，但没有任何“当前态”`role_scope_policy` 引用它。  
  当前态 = `transaction_to = 'infinity'` 且 `record_status IN ('ACTIVE','PLANNED')`。
- **B. 悬空组织引用**：`scope_rule_type='ORG_TREE'`，但 `scope_rule_value->>'org_unit_id'` 在 `org_unit` 当前认知行中不存在，或该节点 `lifecycle_status='DISSOLVED'`。

为什么这样定义：

- `role_scope_policy.policy_id` 有物理外键（V5），所以“指向不存在的策略”根本插不进去，查不到；
- 真正的孤儿只能从“没人引用”和“引用的组织已失效”两个方向找；
- 已停用（`is_active=false`）的策略不计入，它们是正常下线，不是孤儿。

**异常判断**：未挂载孤儿 > 0 先登记（可能是预配置）；> 10 或占启用策略 > 20% 异常。悬空组织引用 > 0 **必须立即处理**：ORG_TREE 指向被撤节点会让范围规则静默失效或误判（B3 R08）。

---

## 7. 采集落地（无 Prometheus 阶段）

1. **手工/值班**：`psql -X -f metrics.sql`，看 2B/3A/4A/5A 四个汇总结果。
2. **定时落 CSV**：用 Windows 计划任务或现有调度器，每小时执行一次：
   `psql -X -A -F',' -c "<单条汇总 SQL>" -o D:\metrics\authz_$(date).csv`
   建议只采汇总行（2B、3A 按小时、4A、5A），不要每小时拉全量明细。
3. **告警**：脚本解析 CSV，对照第 1 节阈值；连续 2 个周期越线才升级，避免单点抖动。
4. **后续接采集**：保持 SQL 口径不变，把同一段 SQL 包成 Exporter 的查询即可；届时再接 Prometheus/Grafana。

---

## 8. 已知限制

- `authz_decision_log` 按 `created_at` 月分区；跨月查询会扫多个分区，属预期。冷分区 DROP 后历史指标不可回溯，报表侧要先归档。
- 表内没有拒绝原因、没有 HTTP 状态码；DENY 与 5xx 的区分只能靠外部日志关联。
- `client_id` 在 V22 之前的历史行为 NULL；这部分流量保留在分母里，但无法归因到调用方。
- 延迟是应用侧记录的判定耗时，不含网络与网关排队；对外 SLA 需另加网关指标。
- 逻辑备份无 WAL 归档，RPO 受备份间隔限制（见 [backup-drill.md](./backup-drill.md)）。
