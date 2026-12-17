#!/usr/bin/env bash
set -uo pipefail
CT=orgauth-pg; DB=orgauth; AUTHZ=18084; DB_PASS="${DB_PASS:?请显式传入 DB_PASS（不要使用示例口令）}"

echo "=== 灌入演示数据 ==="
docker exec -i $CT psql -U postgres -d $DB -v ON_ERROR_STOP=1 -q < /root/sql/demo-reset.sql 2>&1 | tail -3
docker exec $CT psql -U postgres -d $DB -tAc "select 'org=' || count(1) from orgauth_org.org_unit where tenant_id='T-DEMO'"

echo "=== 登录 ==="
LOGIN=$(curl -s -X POST "http://127.0.0.1:$AUTHZ/api/v1/auth/login" -H 'Content-Type: application/json' -d "{\"username\":\"admin\",\"password\":\"$DB_PASS\"}")
AT=$(echo "$LOGIN" | sed -n 's/.*"access_token":"\([^"]*\)".*/\1/p')
[ -n "$AT" ] && echo "  token ok" || { echo "  登录失败"; exit 1; }

echo "=== /check（带 subject）==="
RESP=$(curl -s -X POST "http://127.0.0.1:$AUTHZ/api/v1/check" \
  -H "Authorization: Bearer $AT" -H 'Content-Type: application/json' \
  -d '{"subject":{"party_id":"P-DEMO-001"},"action":"org:read","resource":{"type":"org","id":"OU-DEMO-1","context_attributes":{"org_id":"OU-DEMO-1"}}}')
echo "  $(echo "$RESP" | head -c 420)"

echo
echo "=== 决策日志（新字段是否落库）==="
docker exec $CT psql -U postgres -d $DB -tAc \
 "select count(1) || ' rows; path=' || coalesce(max(decision_path),'null') || '; dim=' || coalesce(max(subject_context),'n/a') from orgauth_authz.authz_decision_log" 2>&1 | head -2
docker exec $CT psql -U postgres -d $DB -tAc \
 "select 'decision=' || decision || ' client_id=' || coalesce(client_id,'NULL') || ' policy_version=' || policy_version from orgauth_authz.authz_decision_log order by created_at desc limit 1" 2>&1
