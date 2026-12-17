#!/usr/bin/env bash
# 冒烟补完 + PG16 备份恢复演练
set -uo pipefail
AUTHZ=18084; DB_PASS="${DB_PASS:?请显式传入 DB_PASS（不要使用示例口令）}"; CT=orgauth-pg; DB=orgauth

echo "=== 1) /check（带 subject）==="
LOGIN=$(curl -s -X POST "http://127.0.0.1:$AUTHZ/api/v1/auth/login" -H 'Content-Type: application/json' -d "{\"username\":\"admin\",\"password\":\"$DB_PASS\"}")
AT=$(echo "$LOGIN" | sed -n 's/.*"access_token":"\([^"]*\)".*/\1/p')
CHK=$(curl -s -X POST "http://127.0.0.1:$AUTHZ/api/v1/check" -H "Authorization: Bearer $AT" -H 'Content-Type: application/json' \
  -d '{"subject":{"party_id":"P-DEMO-001"},"action":"org:read","resource":{"type":"org","id":"OU-DEMO-1","context_attributes":{"org_id":"OU-DEMO-1"}}}')
echo "  $CHK" | head -c 400; echo

echo
echo "=== 2) 决策日志落库（含新字段）==="
docker exec $CT psql -U postgres -d $DB -tAc \
 "select count(1), coalesce(max(decision_path),'-'), count(client_id) from orgauth_authz.authz_decision_log" 2>&1

echo
echo "=== 3) PG16 备份 ==="
T0=$(date +%s)
docker exec $CT pg_dump -U postgres -Fc -d $DB > /root/orgauth-pg16.dump 2>/tmp/dump.err
T1=$(date +%s)
ls -lh /root/orgauth-pg16.dump | awk '{print "  备份大小:", $5}'
echo "  pg_dump 耗时: $((T1-T0))s"
tail -2 /tmp/dump.err 2>/dev/null

echo
echo "=== 4) PG16 恢复（新库 orgauth_restore）==="
T2=$(date +%s)
docker exec $CT psql -U postgres -c "DROP DATABASE IF EXISTS orgauth_restore" >/dev/null 2>&1
docker exec $CT createdb -U postgres orgauth_restore
docker exec -i $CT pg_restore -U postgres -d orgauth_restore --no-owner --exit-on-error < /root/orgauth-pg16.dump 2>/tmp/restore.err
T3=$(date +%s)
echo "  恢复耗时: $((T3-T2))s"
tail -2 /tmp/restore.err 2>/dev/null

echo
echo "=== 5) 恢复库结构校验 ==="
docker exec -i $CT psql -U postgres -d orgauth_restore < /root/sql/checks/verify.sql > /tmp/verify2.out 2>&1 || true
pass=$(grep -c "| PASS" /tmp/verify2.out || true)
fail=$(grep -c "| FAIL" /tmp/verify2.out || true)
echo "  PASS=$pass FAIL=$fail"
grep "| FAIL" /tmp/verify2.out || true

echo
echo "=== 6) 数据一致性抽检 ==="
docker exec $CT psql -U postgres -tAc "select 'src tables=' || count(1) from pg_class c join pg_namespace n on n.oid=c.relnamespace where n.nspname like 'orgauth_%' and c.relkind in ('r','p') and not c.relispartition" 2>&1
docker exec $CT psql -U postgres -d orgauth_restore -tAc "select 'restored tables=' || count(1) from pg_class c join pg_namespace n on n.oid=c.relnamespace where n.nspname like 'orgauth_%' and c.relkind in ('r','p') and not c.relispartition" 2>&1
