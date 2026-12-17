#!/usr/bin/env bash
set -uo pipefail
CT=orgauth-pg; DB=orgauth; AUTHZ=18084; DB_PASS="${DB_PASS:?请显式传入 DB_PASS（不要使用示例口令）}"

echo "=== 直接调 /check（带 subject）==="
LOGIN=$(curl -s -X POST "http://127.0.0.1:$AUTHZ/api/v1/auth/login" -H 'Content-Type: application/json' -d "{\"username\":\"admin\",\"password\":\"$DB_PASS\"}")
AT=$(echo "$LOGIN" | sed -n 's/.*"access_token":"\([^"]*\)".*/\1/p')

RESP=$(curl -s -X POST "http://127.0.0.1:$AUTHZ/api/v1/check" \
  -H "Authorization: Bearer $AT" -H 'Content-Type: application/json' \
  -d '{"subject":{"party_id":"P-DEMO-001"},"action":"org:read","resource":{"type":"org","id":"376908495238336512","context_attributes":{"org_id":"376908495238336512"}}}')
echo "$RESP" | head -c 500
echo
echo
echo "=== 决策日志条数 ==="
docker exec $CT psql -U postgres -d $DB -tAc "select count(1) from orgauth_authz.authz_decision_log"
echo "=== 最近一条 ==="
docker exec $CT psql -U postgres -d $DB -tAc "select decision, coalesce(decision_path,'null'), coalesce(client_id,'NULL'), policy_version from orgauth_authz.authz_decision_log order by created_at desc limit 1"
