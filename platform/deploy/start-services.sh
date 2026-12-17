#!/usr/bin/env bash
# OrgAuth · 启动三服务并冒烟（PG16 已在 docker 容器 orgauth-pg:15432）
set -uo pipefail
HERE=/root
DB_NAME=orgauth
DB_PASS="${DB_PASS:?请显式传入 DB_PASS（不要使用示例口令）}"
JRE_DIR=/opt/jre17
RUN_DIR=/opt/orgauth; LOG_DIR=$RUN_DIR/logs
ORG_PORT=18081; ASSIGN_PORT=18083; AUTHZ_PORT=18084

say(){ printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }
die(){ printf '\n\033[1;31m[FAIL] %s\033[0m\n' "$*" >&2; exit 1; }

say "写入配置"
mkdir -p "$RUN_DIR" "$LOG_DIR"
TOKEN=$(head -c 24 /dev/urandom | base64 | tr -d '=+/')
cat > "$RUN_DIR/orgauth.env" <<EOF
ORGAUTH_ADMIN_AUTH_MODE=local
ORGAUTH_LOCAL_ADMIN_USERNAME=admin
ORGAUTH_LOCAL_ADMIN_PASSWORD=$DB_PASS
ORGAUTH_ADMIN_TOKEN_SECRET=$TOKEN
ORGAUTH_LOCAL_ADMIN_TENANT=T-DEMO
ORGAUTH_LOCAL_ADMIN_PARTY=P-DEMO-001
ORGAUTH_INTERNAL_TOKEN=$TOKEN
ORGAUTH_CHECK_REQUIRE_API_KEY=false
EOF
chmod 600 "$RUN_DIR/orgauth.env"
set -a; . "$RUN_DIR/orgauth.env"; set +a

say "启动服务"
start_svc(){
  local name=$1 port=$2 jar=$3
  pkill -f "jars/$jar" 2>/dev/null; sleep 1
  nohup "$JRE_DIR/bin/java" -jar "$HERE/jars/$jar" \
    --spring.profiles.active=local \
    --spring.datasource.url="jdbc:postgresql://127.0.0.1:15432/$DB_NAME" \
    --spring.datasource.username=postgres \
    --spring.datasource.password="$DB_PASS" \
    --server.port="$port" \
    > "$LOG_DIR/$name.log" 2>&1 &
  echo $! > "$RUN_DIR/$name.pid"
  echo "  $name pid=$(cat "$RUN_DIR/$name.pid") port=$port"
}
start_svc orgauth-org    $ORG_PORT    orgauth-org-1.0.0-SNAPSHOT.jar
start_svc orgauth-assign $ASSIGN_PORT orgauth-assign-1.0.0-SNAPSHOT.jar
start_svc orgauth-authz  $AUTHZ_PORT  orgauth-authz-1.0.0-SNAPSHOT.jar

say "等待端口（最多 120s）"
for i in $(seq 1 60); do
  up=0
  for p in $ORG_PORT $ASSIGN_PORT $AUTHZ_PORT; do
    (echo > /dev/tcp/127.0.0.1/$p) >/dev/null 2>&1 && up=$((up+1))
  done
  [ "$up" -eq 3 ] && break
  sleep 2
done
for p in $ORG_PORT $ASSIGN_PORT $AUTHZ_PORT; do
  if (echo > /dev/tcp/127.0.0.1/$p) >/dev/null 2>&1; then echo "  [UP]   $p"; else echo "  [DOWN] $p"; fi
done

say "冒烟"
for p in $ORG_PORT $ASSIGN_PORT $AUTHZ_PORT; do
  code=$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$p/health" || echo 000)
  echo "  /health@$p -> $code"
done
LOGIN=$(curl -s -X POST "http://127.0.0.1:$AUTHZ_PORT/api/v1/auth/login" -H 'Content-Type: application/json' -d "{\"username\":\"admin\",\"password\":\"$DB_PASS\"}")
echo "  login -> $(echo "$LOGIN" | head -c 100)"
AT=$(echo "$LOGIN" | sed -n 's/.*"access_token":"\([^"]*\)".*/\1/p')
if [ -n "$AT" ]; then
  CHK=$(curl -s -X POST "http://127.0.0.1:$AUTHZ_PORT/api/v1/check" -H "Authorization: Bearer $AT" -H 'Content-Type: application/json' -d '{"subject":{"party_id":"P-DEMO-001"},"action":"org:read","resource":{"type":"org","id":"376908495238336512","context_attributes":{"org_id":"376908495238336512"}}}')
  echo "  check -> $(echo "$CHK" | head -c 220)"
else
  echo "  [WARN] 未取到 token"
fi
# ---------------------------------------------------------------------------
# G2：初始化权限快照。
#
# authz 的 /check 只读 orgauth_authz.authz_assignment_snapshot 等派生表，
# 这些表不会因为 init-demo.sql 写了源表就自动有数据，必须显式回填一次。
# 接口：POST /internal/v1/authz/snapshot/backfill?tenant_id=T-DEMO
# 鉴权：X-Internal-Token = Base64(HMAC-SHA256(ORGAUTH_INTERNAL_TOKEN,
#        "<unix秒>\n<TENANT>\n<request_path>"))，时间窗 ±5 分钟；
#        同时带 X-Internal-Timestamp 与 X-Tenant-Id。
# path 不含查询串。失败只告警，不中断启动。
# ---------------------------------------------------------------------------
say "初始化权限快照（authz 回填 T-DEMO）"
TENANT=T-DEMO
BF_PATH=/internal/v1/authz/snapshot/backfill
if [ -z "${ORGAUTH_INTERNAL_TOKEN:-}" ]; then
  echo "  [WARN] ORGAUTH_INTERNAL_TOKEN 为空，跳过回填（/check 会因无快照返回 1005）"
else
  TS=$(date +%s)
  SIG=$(printf '%s\n%s\n%s' "$TS" "$TENANT" "$BF_PATH" \
        | openssl dgst -sha256 -hmac "$ORGAUTH_INTERNAL_TOKEN" -binary \
        | base64 | tr -d '\n')
  BF=$(curl -sS --max-time 120 -X POST \
        "http://127.0.0.1:$AUTHZ_PORT$BF_PATH?tenant_id=$TENANT" \
        -H "X-Internal-Timestamp: $TS" \
        -H "X-Internal-Token: $SIG" \
        -H "X-Tenant-Id: $TENANT" 2>&1 || true)
  echo "  backfill -> $(echo "$BF" | head -c 300)"
  if echo "$BF" | grep -Eq '"code"[[:space:]]*:[[:space:]]*"OK"'; then
    echo "  [OK] 快照回填成功"
    if [ -n "${AT:-}" ]; then
      CHK2=$(curl -s -X POST "http://127.0.0.1:$AUTHZ_PORT/api/v1/check" \
        -H "Authorization: Bearer $AT" -H 'Content-Type: application/json' \
        -d '{"subject":{"party_id":"P-DEMO-001"},"action":"org:read","resource":{"type":"org","id":"376908495238336512","context_attributes":{"org_id":"376908495238336512"}}}')
      echo "  check(after backfill) -> $(echo "$CHK2" | head -c 220)"
    fi
  else
    echo "  [WARN] 快照回填失败（不影响服务启动；可手工重跑本段或检查内部令牌）"
  fi
fi

echo
echo "日志：$LOG_DIR"
