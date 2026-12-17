#!/usr/bin/env bash
set -uo pipefail
CT=orgauth-pg; DB=orgauth; AUTHZ=18084; DB_PASS="${DB_PASS:?请显式传入 DB_PASS（不要使用示例口令）}"

echo "=== 0) 确保演示租户存在 ==="
docker exec $CT psql -U postgres -d $DB -v ON_ERROR_STOP=1 -c "
INSERT INTO orgauth_core.tenant (tenant_id, tenant_name, policy_version, license_status, created_by, updated_by)
VALUES ('T-DEMO','演示租户',1,'ACTIVE','SYSTEM','SYSTEM')
ON CONFLICT (tenant_id) DO NOTHING;" 2>&1 | tail -1

echo "=== 1) 灌入演示数据 ==="
docker exec -i $CT psql -U postgres -d $DB -v ON_ERROR_STOP=1 -q < /root/demo-reset.sql 2>&1 | tail -3
docker exec $CT psql -U postgres -d $DB -tAc "select 'org=' || count(1) from orgauth_org.org_unit where tenant_id='T-DEMO'" 2>&1

echo "=== 2) 快照是否有任职 ==="
docker exec $CT psql -U postgres -d $DB -tAc "select 'snapshot assignments=' || count(1) from orgauth_authz.authz_assignment_snapshot where tenant_id='T-DEMO'" 2>&1

echo "=== 3) /check ==="
LOGIN=$(curl -s -X POST "http://127.0.0.1:$AUTHZ/api/v1/auth/login" -H 'Content-Type: application/json' -d "{\"username\":\"admin\",\"password\":\"$DB_PASS\"}")
AT=$(echo "$LOGIN" | sed -n 's/.*"access_token":"\([^"]*\)".*/\1/p')
RESP=$(curl -s -X POST "http://127.0.0.1:$AUTHZ/api/v1/check" \
  -H "Authorization: Bearer $AT" -H 'Content-Type: application/json' \
  -d '{"subject":{"party_id":"P-DEMO-001"},"action":"org:read","resource":{"type":"org","id":"OU-DEMO-1","context_attributes":{"org_id":"OU-DEMO-1"}}}')
echo "  $(echo "$RESP" | head -c 420)"

echo
echo "=== 4) 决策日志 ==="
docker exec $CT psql -U postgres -d $DB -tAc \
 "select count(1) || ' rows' from orgauth_authz.authz_decision_log" 2>&1
docker exec $CT psql -U postgres -d $DB -tAc \
 "select 'decision=' || decision || ' path=' || coalesce(decision_path,'null') || ' client=' || coalesce(client_id,'NULL') || ' pv=' || policy_version from orgauth_authz.authz_decision_log order by created_at desc limit 1" 2>&1
