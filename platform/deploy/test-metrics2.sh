#!/usr/bin/env bash
set -uo pipefail
CT=orgauth-pg; DB=orgauth; AUTHZ=18084; DB_PASS="${DB_PASS:?请显式传入 DB_PASS（不要使用示例口令）}"

echo "=== 造 12 条非沙箱判定日志（延迟 5..60ms，含 3 条 DENY）==="
docker exec $CT psql -U postgres -d $DB -v ON_ERROR_STOP=1 -c "
INSERT INTO orgauth_authz.authz_decision_log
 (log_id, tenant_id, party_id, request_payload, decision, latency_ms, policy_version, client_id, decision_path, action_code, created_by, created_at, updated_by, updated_at)
SELECT 'MET-'||g, 'T-DEMO', 'P-DEMO-001', '{}'::jsonb,
       CASE WHEN g % 4 = 0 THEN 'DENY' ELSE 'ALLOW' END,
       g*5, 1, 'smoke-client', CASE WHEN g % 3 = 0 THEN 'TEMPORAL' ELSE 'FAST' END,
       'org:read', 'SMOKE', now() - (g || ' minutes')::interval, 'SMOKE', now()
FROM generate_series(1,12) g;" 2>&1 | tail -1

echo "=== 查指标 ==="
LOGIN=$(curl -s -X POST "http://127.0.0.1:$AUTHZ/api/v1/auth/login" -H 'Content-Type: application/json' -d "{\"username\":\"admin\",\"password\":\"$DB_PASS\"}")
AT=$(echo "$LOGIN" | sed -n 's/.*"access_token":"\([^"]*\)".*/\1/p')
curl -s "http://127.0.0.1:$AUTHZ/api/v1/insights/metrics?window=1h" -H "Authorization: Bearer $AT" | head -c 700
echo
echo
echo "=== 独立核算（不经过接口）==="
docker exec $CT psql -U postgres -d $DB -tAc "
select 'total=' || count(1)
  || ' deny=' || count(1) filter (where decision='DENY')
  || ' p95=' || round(percentile_cont(0.95) within group (order by latency_ms)::numeric,2)
from orgauth_authz.authz_decision_log
where tenant_id='T-DEMO' and (client_id is distinct from 'SANDBOX') and created_at > now() - interval '1 hour';"
