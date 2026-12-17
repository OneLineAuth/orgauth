-- =============================================================================
-- OrgAuth· 授权与运维指标 SQL（v1.0）
--
-- 用途：不依赖 Prometheus/Grafana，直接用 psql 执行得到可核对的数字与阈值。
-- 数据源：orgauth_authz.authz_decision_log（V5 + V22）、
--         orgauth_org.org_change_event（V3 + V10 + V12）、
--         orgauth_authz.scope_policy / role_scope_policy（V5）。
--
-- 【执行身份与 RLS】
--   · 跨租户汇总：必须用 orgauth_audit 或 orgauth_sys（二者 BYPASSRLS），否则
--     FORCE RLS 只会返回当前 app.current_tenant 的行，结果“看起来正常”但严重偏小。
--   · 单租户核对：可用 orgauth_app，但必须先执行
--       SET app.current_tenant = '<tenant_id>';
--     且同一会话只查一个租户。
--   · 先跑下面的身份自检；rolbypassrls=f 且要跨租户时，结果不可用于报表。
--   · 时间口径统一按东八区自然小时/自然日（与分区边界一致）。
--
-- 【执行方式】
--   psql -X -v ON_ERROR_STOP=1 -d "host=... dbname=orgauth user=orgauth_audit" -f metrics.sql
--   每条查询都可单独复制执行；输出为原始行，采集侧再落 TSDB/CSV。
-- =============================================================================

-- ---------------------------------------------------------------------------
-- 0. 身份自检（不参与指标计算，但必须先看）
-- 返回：当前角色、是否 BYPASSRLS、当前 app.current_tenant。
-- 异常：跨租户报表而 rolbypassrls=false → 立即停止，换 orgauth_audit。
-- ---------------------------------------------------------------------------
SELECT current_user AS role,
       (SELECT rolbypassrls FROM pg_roles WHERE rolname = current_user) AS bypassrls,
       current_setting('app.current_tenant', true) AS current_tenant;

-- =============================================================================
-- 指标 1 · 判定量（按小时 / 按天聚合，排除 SANDBOX，NULL 单独成组）
--
-- 执行 schema：orgauth_authz（表全限定，无需 SET search_path）
-- 需要角色  ：orgauth_audit / orgauth_sys（BYPASSRLS）；单租户可用 orgauth_app + SET
-- 返回      ：tenant_id、时间桶、client_id（NULL 原样保留）、is_null_client、判定数
-- 异常判据  ：某租户某小时判定量为 0（且该租户平时有流量），或较过去 7 天同一
--             “星期几+小时”均值下降 > 50%；持续 2 个桶即告警。
--
-- 关键口径：client_id 是三态（NULL=未登记调用方 / SANDBOX=控制台沙箱 / 其他=凭据名）。
--   过滤必须写 client_id IS DISTINCT FROM 'SANDBOX'；
--   写成 client_id <> 'SANDBOX' 会把 NULL 行一起丢掉（三值逻辑），历史行被静默少算。
-- =============================================================================

-- 1A. 按小时（最近 24 小时；小时为东八区自然小时）
SELECT
    tenant_id,
    date_trunc('hour', created_at AT TIME ZONE 'Asia/Shanghai') AS bucket_hour,
    client_id,
    (client_id IS NULL) AS is_null_client,
    count(*) AS decision_cnt
FROM orgauth_authz.authz_decision_log
WHERE created_at >= now() - interval '24 hours'
  AND client_id IS DISTINCT FROM 'SANDBOX'
GROUP BY tenant_id,
         date_trunc('hour', created_at AT TIME ZONE 'Asia/Shanghai'),
         client_id
ORDER BY bucket_hour DESC, tenant_id, client_id NULLS FIRST;

-- 1B. 按天（最近 30 天；天为东八区自然日）
SELECT
    tenant_id,
    date_trunc('day', created_at AT TIME ZONE 'Asia/Shanghai') AS bucket_day,
    client_id,
    (client_id IS NULL) AS is_null_client,
    count(*) AS decision_cnt
FROM orgauth_authz.authz_decision_log
WHERE created_at >= now() - interval '30 days'
  AND client_id IS DISTINCT FROM 'SANDBOX'
GROUP BY tenant_id,
         date_trunc('day', created_at AT TIME ZONE 'Asia/Shanghai'),
         client_id
ORDER BY bucket_day DESC, tenant_id, client_id NULLS FIRST;

-- 1C. 按调用方汇总（最近 7 天；用于发现某 API Key 突然消失或暴增）
SELECT
    tenant_id,
    client_id,
    (client_id IS NULL) AS is_null_client,
    count(*) AS decision_cnt,
    min(created_at) AS first_seen_at,
    max(created_at) AS last_seen_at
FROM orgauth_authz.authz_decision_log
WHERE created_at >= now() - interval '7 days'
  AND client_id IS DISTINCT FROM 'SANDBOX'
GROUP BY tenant_id, client_id
ORDER BY decision_cnt DESC, tenant_id;

-- =============================================================================
-- 指标 2 · 判定延迟 P95（percentile_cont 0.95）
--
-- 执行 schema：orgauth_authz
-- 需要角色  ：orgauth_audit / orgauth_sys（BYPASSRLS）；单租户可用 orgauth_app + SET
-- 返回      ：tenant_id、小时桶、样本数、P95(ms)、最大值(ms)
-- 异常判据  ：P95 > 50ms 预警（/check 的 SLA 是 50ms），> 200ms 严重；
--             样本数 < 20/小时 时不看 P95（样本太少，抖动无意义）。
--
-- 口径说明：延迟只在“SANDBOX 之外”的真实调用上统计；NULL client_id 的历史行保留，
--   因为它们同样是真实流量。若要看沙箱延迟，去掉 client_id 过滤并加 client_id 维度。
-- =============================================================================

-- 2A. 按小时看 P95（最近 24 小时）
SELECT
    tenant_id,
    date_trunc('hour', created_at AT TIME ZONE 'Asia/Shanghai') AS bucket_hour,
    count(*) AS sample_cnt,
    round((percentile_cont(0.95) WITHIN GROUP (ORDER BY latency_ms))::numeric, 1) AS p95_latency_ms,
    max(latency_ms) AS max_latency_ms
FROM orgauth_authz.authz_decision_log
WHERE created_at >= now() - interval '24 hours'
  AND client_id IS DISTINCT FROM 'SANDBOX'
GROUP BY tenant_id,
         date_trunc('hour', created_at AT TIME ZONE 'Asia/Shanghai')
HAVING count(*) >= 20
ORDER BY bucket_hour DESC, tenant_id;

-- 2B. 最近 1 小时整体 P95（值班大屏/告警用，单行）
SELECT
    count(*) AS sample_cnt,
    round((percentile_cont(0.95) WITHIN GROUP (ORDER BY latency_ms))::numeric, 1) AS p95_latency_ms,
    round((percentile_cont(0.50) WITHIN GROUP (ORDER BY latency_ms))::numeric, 1) AS p50_latency_ms,
    max(latency_ms) AS max_latency_ms
FROM orgauth_authz.authz_decision_log
WHERE created_at >= now() - interval '1 hour'
  AND client_id IS DISTINCT FROM 'SANDBOX';

-- =============================================================================
-- 指标 3 · DENY 占比（注意：DENY 是业务判定，不是系统错误；5xx 必须另取）
--
-- 执行 schema：orgauth_authz
-- 需要角色  ：orgauth_audit / orgauth_sys（BYPASSRLS）；单租户可用 orgauth_app + SET
-- 返回      ：tenant_id、小时桶、总量、DENY 数、DENY 占比(%)；3B 额外返回 SANDBOX 量
-- 异常判据  ：DENY 占比没有绝对好坏，要看突变——较过去 7 天同一时段翻倍，或单小时
--             > 10% 时排查；> 30% 视为异常（可能是批量越权探测或策略误配）。
--             5xx 不在此表：authz_decision_log 只记 ALLOW/DENY，无法区分“业务拒绝”
--             与“服务端错误”；5xx 要从网关/服务访问日志按 trace_id 关联。
--
-- 为什么分开讲：DENY 是 Fail-closed 的正确结果（无权限、策略未命中、时点不匹配），
--   它说明“拦截生效”；5xx 才说明“服务坏了”。把 DENY 当错误率会掩盖真实故障，
--   把 5xx 当 DENY 会误判为策略问题。
-- =============================================================================

-- 3A. 生产流量 DENY 占比（排除 SANDBOX）
SELECT
    tenant_id,
    date_trunc('hour', created_at AT TIME ZONE 'Asia/Shanghai') AS bucket_hour,
    count(*) AS total_cnt,
    count(*) FILTER (WHERE decision = 'DENY') AS deny_cnt,
    round(100.0 * count(*) FILTER (WHERE decision = 'DENY') / nullif(count(*), 0), 2) AS deny_pct
FROM orgauth_authz.authz_decision_log
WHERE created_at >= now() - interval '24 hours'
  AND client_id IS DISTINCT FROM 'SANDBOX'
GROUP BY tenant_id,
         date_trunc('hour', created_at AT TIME ZONE 'Asia/Shanghai')
ORDER BY bucket_hour DESC, tenant_id;

-- 3B. 全量对照（含 SANDBOX，用于确认沙箱没有污染上面的分母）
SELECT
    tenant_id,
    date_trunc('hour', created_at AT TIME ZONE 'Asia/Shanghai') AS bucket_hour,
    count(*) AS total_cnt,
    count(*) FILTER (WHERE client_id = 'SANDBOX') AS sandbox_cnt,
    count(*) FILTER (WHERE decision = 'DENY') AS deny_cnt,
    round(100.0 * count(*) FILTER (WHERE decision = 'DENY') / nullif(count(*), 0), 2) AS deny_pct_all
FROM orgauth_authz.authz_decision_log
WHERE created_at >= now() - interval '24 hours'
GROUP BY tenant_id,
         date_trunc('hour', created_at AT TIME ZONE 'Asia/Shanghai')
ORDER BY bucket_hour DESC, tenant_id;

-- 3C. 5xx 视角（本表查不到，仅给出关联骨架；需把 <gateway_log_table> 换成实际日志表）
--     执行 schema：网关日志所在 schema（不是 orgauth_authz）
--     需要角色  ：日志表只读角色
--     返回      ：按小时的服务端 5xx 数与 5xx 率
--     异常判据  ：5xx 率 > 0.1% 预警，> 1% 严重；与 DENY 同时飙升时优先查 5xx。
--
-- SELECT date_trunc('hour', ts AT TIME ZONE 'Asia/Shanghai') AS bucket_hour,
--        count(*) FILTER (WHERE status >= 500) AS http_5xx,
--        round(100.0 * count(*) FILTER (WHERE status >= 500) / nullif(count(*), 0), 3) AS http_5xx_pct
-- FROM <gateway_log_table>
-- WHERE ts >= now() - interval '24 hours'
-- GROUP BY 1
-- ORDER BY 1 DESC;

-- =============================================================================
-- 指标 4 · 待物化变更数（org_change_event）
--
-- 执行 schema：orgauth_org（表全限定）
-- 需要角色  ：orgauth_sys / orgauth_audit（BYPASSRLS）；单租户可用 orgauth_app + SET
-- 返回      ：超期未物化工单数、最大超期小时数、过期租约数；4B 列出明细
-- 异常判据  ：超期数 > 0 即异常（物化器应按生效日处理）；> 10 或最大超期 > 72h 严重。
--             过期租约（materializing_at 超过 10 分钟）> 0 说明物化进程崩溃未收尾。
--
-- 口径说明：
--   · materialized_at IS NULL + status='EFFECTIVE' = 已定稿但数据未落库；
--   · “超 24h”以 effect_date 为准：effect_date <= 东八区今天-1，即已过一个完整自然日；
--     不能用 created_at/updated_at 代替，因为工单可以提前执行、生效日在未来；
--   · 未来生效的 EFFECTIVE 工单不算超期，不要计入。
-- =============================================================================

-- 4A. 汇总
WITH overdue AS (
    SELECT
        change_id,
        tenant_id,
        change_type,
        effect_date,
        executed_at,
        materializing_at,
        round(
            (extract(epoch FROM (now() - (effect_date::timestamp AT TIME ZONE 'Asia/Shanghai'))) / 3600.0)::numeric,
            1
        ) AS overdue_hours
    FROM orgauth_org.org_change_event
    WHERE status = 'EFFECTIVE'
      AND materialized_at IS NULL
      AND effect_date <= ((now() AT TIME ZONE 'Asia/Shanghai')::date - 1)
)
SELECT
    count(*) AS overdue_materialize_cnt,
    coalesce(max(overdue_hours), 0) AS max_overdue_hours,
    count(*) FILTER (
        WHERE materializing_at IS NOT NULL
          AND materializing_at < now() - interval '10 minutes'
    ) AS stale_lease_cnt
FROM overdue;

-- 4B. 明细（最多 50 条，按超期时长倒序）
WITH overdue AS (
    SELECT
        change_id,
        tenant_id,
        change_type,
        target_org_unit_id,
        effect_date,
        executed_at,
        materializing_at,
        round(
            (extract(epoch FROM (now() - (effect_date::timestamp AT TIME ZONE 'Asia/Shanghai'))) / 3600.0)::numeric,
            1
        ) AS overdue_hours
    FROM orgauth_org.org_change_event
    WHERE status = 'EFFECTIVE'
      AND materialized_at IS NULL
      AND effect_date <= ((now() AT TIME ZONE 'Asia/Shanghai')::date - 1)
)
SELECT *
FROM overdue
ORDER BY overdue_hours DESC, effect_date
LIMIT 50;

-- =============================================================================
-- 指标 5 · 孤儿策略数（scope_policy）
--
-- 执行 schema：orgauth_authz + orgauth_org（跨 schema 只读，表全限定）
-- 需要角色  ：orgauth_audit / orgauth_sys（BYPASSRLS）；单租户可用 orgauth_app + SET
-- 返回      ：启用策略数、孤儿策略数、孤儿占比(%)、悬空组织引用数；5B 列出孤儿明细
-- 异常判据  ：孤儿策略数 > 0 需登记（可能是预配置未挂角色），> 10 或占比 > 20% 异常；
--             悬空组织引用（ORG_TREE 指向不存在/已撤销节点）> 0 必须立即处理，
--             因为它会让范围规则静默失效或误判（B3 R08）。
--
-- “孤儿”口径（本文件定义，避免各人各算）：
--   A. 未挂载：is_active=true 的 scope_policy，没有任何“当前态”role_scope_policy
--      引用（transaction_to='infinity' 且 record_status 不是 SUPERSEDED）；
--   B. 悬空引用：scope_rule_type='ORG_TREE'，但 scope_rule_value->>'org_unit_id'
--      在当前认知行（transaction_to='infinity'）中不存在，或其 lifecycle_status='DISSOLVED'。
--   注意：role_scope_policy.policy_id 有物理外键，所以“指向不存在的 policy”查不出来；
--   真正的孤儿只能从“无人引用”和“引用的组织已失效”两个方向找。
-- =============================================================================

-- 5A. 汇总
WITH active_policy AS (
    SELECT
        p.policy_id,
        p.tenant_id,
        p.scope_rule_type,
        EXISTS (
            SELECT 1
            FROM orgauth_authz.role_scope_policy rsp
            WHERE rsp.policy_id = p.policy_id
              AND rsp.transaction_to = 'infinity'::timestamptz
              AND rsp.record_status IN ('ACTIVE', 'PLANNED')
        ) AS has_link,
        CASE
            WHEN p.scope_rule_type = 'ORG_TREE' THEN NOT EXISTS (
                SELECT 1
                FROM orgauth_org.org_unit o
                WHERE o.org_unit_id = (p.scope_rule_value ->> 'org_unit_id')
                  AND o.transaction_to = 'infinity'::timestamptz
                  AND o.lifecycle_status <> 'DISSOLVED'
            )
            ELSE FALSE
        END AS dangling_org_ref
    FROM orgauth_authz.scope_policy p
    WHERE p.is_active
)
SELECT
    count(*) AS active_policy_cnt,
    count(*) FILTER (WHERE NOT has_link) AS orphan_policy_cnt,
    round(100.0 * count(*) FILTER (WHERE NOT has_link) / nullif(count(*), 0), 1) AS orphan_pct,
    count(*) FILTER (WHERE dangling_org_ref) AS dangling_org_ref_cnt
FROM active_policy;

-- 5B. 孤儿策略明细（最多 50 条）
WITH active_policy AS (
    SELECT
        p.policy_id,
        p.tenant_id,
        p.policy_name,
        p.scope_rule_type,
        p.scope_rule_value ->> 'org_unit_id' AS org_unit_id,
        p.created_at,
        EXISTS (
            SELECT 1
            FROM orgauth_authz.role_scope_policy rsp
            WHERE rsp.policy_id = p.policy_id
              AND rsp.transaction_to = 'infinity'::timestamptz
              AND rsp.record_status IN ('ACTIVE', 'PLANNED')
        ) AS has_link,
        CASE
            WHEN p.scope_rule_type = 'ORG_TREE' THEN NOT EXISTS (
                SELECT 1
                FROM orgauth_org.org_unit o
                WHERE o.org_unit_id = (p.scope_rule_value ->> 'org_unit_id')
                  AND o.transaction_to = 'infinity'::timestamptz
                  AND o.lifecycle_status <> 'DISSOLVED'
            )
            ELSE FALSE
        END AS dangling_org_ref
    FROM orgauth_authz.scope_policy p
    WHERE p.is_active
)
SELECT *
FROM active_policy
WHERE NOT has_link OR dangling_org_ref
ORDER BY tenant_id, created_at
LIMIT 50;
