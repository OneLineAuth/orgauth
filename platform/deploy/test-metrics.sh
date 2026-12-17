#!/usr/bin/env bash
set -uo pipefail
AUTHZ=18084; DB_PASS="${DB_PASS:?请显式传入 DB_PASS（不要使用示例口令）}"; CT=orgauth-pg; DB=orgauth

echo "=== 重启 authz ==="
pkill -f 'jars/orgauth-authz' 2>/dev/null; sleep 2
set -a; . /opt/orgauth/orgauth.env; set +a
nohup /opt/jre17/bin/java -jar /root/jars/orgauth-authz-1.0.0-SNAPSHOT.jar \
  --spring.profiles.active=local \
  --spring.datasource.url="jdbc:postgresql://127.0.0.1:15432/$DB" \
  --spring.datasource.username=postgres --spring.datasource.password="$DB_PASS" \
  --server.port=$AUTHZ > /opt/orgauth/logs/orgauth-authz.log 2>&1 &
echo "  pid=$!"
for i in $(seq 1 40); do (echo > /dev/tcp/127.0.0.1/$AUTHZ) >/dev/null 2>&1 && break; sleep 2; done
(echo > /dev/tcp/127.0.0.1/$AUTHZ) >/dev/null 2>&1 && echo "  UP" || { echo "  DOWN"; tail -20 /opt/orgauth/logs/orgauth-authz.log; exit 1; }

echo "=== 登录 ==="
LOGIN=$(curl -s -X POST "http://127.0.0.1:$AUTHZ/api/v1/auth/login" -H 'Content-Type: application/json' -d "{\"username\":\"admin\",\"password\":\"$DB_PASS\"}")
AT=$(echo "$LOGIN" | sed -n 's/.*"access_token":"\([^"]*\)".*/\1/p')
[ -n "$AT" ] && echo "  token ok" || { echo "  登录失败"; exit 1; }

echo "=== 制造 3 次判定（1 ALLOW + 2 DENY）==="
for act in org:read org:read org:delete; do
  curl -s -X POST "http://127.0.0.1:$AUTHZ/api/v1/check" -H "Authorization: Bearer $AT" -H 'Content-Type: application/json' \
    -d "{\"subject\":{\"party_id\":\"P-DEMO-001\"},\"action\":\"$act\",\"resource\":{\"type\":\"org\",\"id\":\"376908495238336512\",\"context_attributes\":{\"org_id\":\"376908495238336512\"}}}" >/dev/null
done
echo "  done"

echo "=== 指标接口 ==="
curl -s "http://127.0.0.1:$AUTHZ/api/v1/insights/metrics?window=24h" -H "Authorization: Bearer $AT" | head -c 800
echo
echo "=== 决策日志总条数 ==="
docker exec $CT psql -U postgres -d $DB -tAc "select count(1) from orgauth_authz.authz_decision_log"
