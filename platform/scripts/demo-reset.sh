#!/usr/bin/env bash
# =============================================================================
# OrgAuth · 一键把演示库重置为模板库状态（Linux / macOS）
#
# 背景：D9 门禁已回收业务表 DELETE/TRUNCATE 权限，不能“清空再灌 seed”。
# 本脚本用模板库重建演示库：
#   1. 安全闸：必须 --confirm；库名 orgauth*，拒绝 prod/prd/生产
#   2. 停三个后端服务（按 jar 进程名 / pid）
#   3. DROP DATABASE <演示库> WITH (FORCE)
#      CREATE DATABASE <演示库> TEMPLATE <模板库>
#   4. 起服务（java -jar，日志写 platform/.demo/logs/）
#   5. 冒烟：登录 + 一次 /check，断言 decision；失败打印日志路径并 exit 2
#   6. 追加一行 platform/.demo/reset.log（时间、耗时、结果、表数、演示环境声明）
#
# 用法：
#   export ORGAUTH_PG_PASSWORD='******'
#   bash platform/scripts/demo-reset.sh --confirm
# =============================================================================
set -uo pipefail

DB_NAME="orgauth"
TEMPLATE_DB="orgauth_demo_template"
DB_HOST="127.0.0.1"
DB_PORT="5432"
PG_USER="orgauth_migrator"
MAINTENANCE_DB="postgres"
PSQL="${PSQL_PATH:-psql}"
ORG_PORT="${ORGAUTH_ORG_PORT:-18081}"
ASSIGN_PORT="${ORGAUTH_ASSIGN_PORT:-18083}"
AUTHZ_PORT="${ORGAUTH_AUTHZ_PORT:-18084}"
ADMIN_USER="${ORGAUTH_LOCAL_ADMIN_USERNAME:-admin}"
ADMIN_PASSWORD="${ORGAUTH_LOCAL_ADMIN_PASSWORD:-admin}"
DEMO_TENANT="T-DEMO"
DEMO_PARTY="P-DEMO-001"
DEMO_ASSIGNMENT_ID=""
DEMO_ORG_CODE="OC-GROUP"
CONFIRM=0
SKIP_SERVICES=0

usage() {
  sed -n '2,22p' "$0" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
  case "$1" in
    --confirm) CONFIRM=1 ;;
    --db-name) DB_NAME="$2"; shift ;;
    --template) TEMPLATE_DB="$2"; shift ;;
    --host) DB_HOST="$2"; shift ;;
    --port) DB_PORT="$2"; shift ;;
    --pg-user) PG_USER="$2"; shift ;;
    --password) PGPASSWORD="$2"; shift ;;
    --psql) PSQL="$2"; shift ;;
    --skip-services) SKIP_SERVICES=1 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "[FAIL] 未知参数：$1（--help 查看用法）" >&2; exit 1 ;;
  esac
  shift
done

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PLATFORM_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
BACKEND_DIR="$PLATFORM_DIR/backend"
DEMO_DIR="$PLATFORM_DIR/.demo"
LOG_DIR="$DEMO_DIR/logs"
RESET_LOG="$DEMO_DIR/reset.log"
mkdir -p "$LOG_DIR" "$DEMO_DIR"

START_EPOCH=$(date +%s)
FAIL_MSG=""
TABLE_COUNT="n/a"
FINALIZED=0
TARGET_LOCKED=0

log_line() {
  local result="$1"
  local elapsed=$(( $(date +%s) - START_EPOCH ))
  local line
  line="$(date '+%Y-%m-%dT%H:%M:%S%z') | result=$result | duration=${elapsed}s | tables=$TABLE_COUNT | db=$DB_NAME | template=$TEMPLATE_DB | note=本环境为演示环境，数据已被重置（重置前不归档） | message=$(printf '%s' "$FAIL_MSG" | tr '\n' ' ')"
  printf '%s\n' "$line" >> "$RESET_LOG" 2>/dev/null || true
}

finalize() {
  local code=$?
  if [ "$TARGET_LOCKED" -eq 1 ]; then
    run_psql "$MAINTENANCE_DB" -c "ALTER DATABASE \"$DB_NAME\" WITH ALLOW_CONNECTIONS true" >/dev/null 2>&1 || true
  fi
  if [ "$FINALIZED" -eq 0 ]; then
    TABLE_COUNT="$(table_count 2>/dev/null || echo 'n/a')"
    if [ "$code" -eq 0 ]; then log_line OK; else log_line FAIL; fi
  fi
  exit "$code"
}
trap finalize EXIT

fail() {
  local code="${2:-1}"
  FAIL_MSG="$1"
  echo "  [FAIL] $1" >&2
  exit "$code"
}

# ---------------------------------------------------------------------------
# 安全闸
# ---------------------------------------------------------------------------
assert_safe_name() {
  local name="$1" role="$2"
  [ -n "$name" ] || fail "$role 库名不能为空"
  case "$name" in orgauth*) ;; *) fail "拒绝：$role 库名『$name』不在白名单（只允许 orgauth*）" ;; esac
  if printf '%s' "$name" | grep -Eqi 'prod|prd|生产'; then
    fail "拒绝：$role 库名『$name』含生产字样（prod/prd/生产）——本工具绝不用于生产"
  fi
  if ! printf '%s' "$name" | grep -Eq '^[A-Za-z0-9_]+$'; then
    fail "拒绝：$role 库名『$name』含非法字符（只允许字母/数字/下划线）"
  fi
}
assert_safe_name "$DB_NAME" "演示"
assert_safe_name "$TEMPLATE_DB" "模板"
[ "$DB_NAME" = "$TEMPLATE_DB" ] && fail '演示库与模板库不能同名'

if [ "$CONFIRM" -ne 1 ]; then
  echo ""
  echo "  [安全闸] 重置会删除演示库并从模板重建，必须显式加 --confirm。" >&2
  echo "  演示库：$DB_NAME    ← TEMPLATE    $TEMPLATE_DB" >&2
  echo "  重新执行：bash platform/scripts/demo-reset.sh --confirm" >&2
  exit 1
fi

command -v "$PSQL" >/dev/null 2>&1 || fail "找不到 psql：$PSQL（用 --psql 指定或安装 PostgreSQL 客户端）"
: "${PGPASSWORD:=${ORGAUTH_PG_PASSWORD:-}}"
[ -n "${PGPASSWORD:-}" ] || fail '未提供数据库口令：设置 ORGAUTH_PG_PASSWORD / PGPASSWORD，或传 --password'
export PGPASSWORD
export PGCLIENTENCODING=UTF8

run_psql() {
  local db="$1"; shift
  "$PSQL" -h "$DB_HOST" -p "$DB_PORT" -U "$PG_USER" -d "$db" -X -v ON_ERROR_STOP=1 "$@"
}
scalar() {
  local db="$1" sql="$2"
  run_psql "$db" -tA -q -c "$sql" 2>/dev/null | tail -n 1 | tr -d '\r'
}
table_count() {
  scalar "$MAINTENANCE_DB" "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int') AND c.relkind IN ('r','p') AND NOT c.relispartition" || echo 'n/a'
}

echo ""
echo "==> 0/6 前置检查"
echo "  [INFO] psql：$PSQL"
echo "  [INFO] 目标：$DB_HOST:$DB_PORT  用户：$PG_USER  演示库：$DB_NAME  模板：$TEMPLATE_DB"
run_psql "$MAINTENANCE_DB" -tAc 'SELECT 1' >/dev/null || fail '数据库连接失败'
[ "$(scalar "$MAINTENANCE_DB" "SELECT 1 FROM pg_database WHERE datname = '$TEMPLATE_DB'")" = "1" ] \
  || fail "模板库不存在：$TEMPLATE_DB。先在 Windows 上执行 demo-snapshot.ps1 -Confirm（或用 psql 建模板）"
echo "  [OK]   数据库连接正常，模板库存在"

# ---------------------------------------------------------------------------
# 进程查找 / 停止 / 启动
# ---------------------------------------------------------------------------
find_pids() {
  local pat="$1"
  if command -v pgrep >/dev/null 2>&1; then
    pgrep -f "$pat" 2>/dev/null || true
  else
    ps -eo pid=,args= 2>/dev/null | awk -v pat="$pat" '$0 ~ pat {print $1}' || true
  fi
}

port_open() {
  curl -fsS --max-time 1 "http://127.0.0.1:$1/health" >/dev/null 2>&1
}

stop_services() {
  local pat pids pid
  for pat in 'orgauth-org-.*\.jar' 'orgauth-assign-.*\.jar' 'orgauth-authz-.*\.jar'; do
    pids="$(find_pids "$pat")"
    [ -z "$pids" ] && continue
    for pid in $pids; do
      kill "$pid" 2>/dev/null || true
      echo "  [INFO] 已发送 TERM：$pid（$pat）"
    done
  done
  local deadline=$(( $(date +%s) + 30 ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    if ! port_open "$ORG_PORT" && ! port_open "$ASSIGN_PORT" && ! port_open "$AUTHZ_PORT"; then break; fi
    sleep 0.5
  done
  for pat in 'orgauth-org-.*\.jar' 'orgauth-assign-.*\.jar' 'orgauth-authz-.*\.jar'; do
    pids="$(find_pids "$pat")"
    for pid in $pids; do kill -9 "$pid" 2>/dev/null || true; done
  done
  rm -f "$DEMO_DIR"/pids/*.pid 2>/dev/null || true
}

jar_for() {
  case "$1" in
    orgauth-org) echo "$BACKEND_DIR/orgauth-org/target/orgauth-org-1.0.0-SNAPSHOT.jar" ;;
    orgauth-assign) echo "$BACKEND_DIR/orgauth-assign/target/orgauth-assign-1.0.0-SNAPSHOT.jar" ;;
    orgauth-authz) echo "$BACKEND_DIR/orgauth-authz/target/orgauth-authz-1.0.0-SNAPSHOT.jar" ;;
  esac
}

wait_health() {
  local name="$1" port="$2" deadline=$(( $(date +%s) + 90 ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    if curl -fsS --max-time 2 "http://127.0.0.1:$port/health" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  return 1
}

start_services() {
  export DB_HOST DB_PORT DB_NAME DB_USER="$PG_USER" DB_PASSWORD="$PGPASSWORD"
  export SPRING_DATASOURCE_URL="jdbc:postgresql://${DB_HOST}:${DB_PORT}/${DB_NAME}"
  export SPRING_DATASOURCE_USERNAME="$PG_USER"
  export SPRING_DATASOURCE_PASSWORD="$PGPASSWORD"
  export ORGAUTH_INTERNAL_TOKEN='demo-reset-internal-secret'
  export ORGAUTH_ADMIN_AUTH_MODE='local'
  export ORGAUTH_ADMIN_TOKEN_SECRET='demo-reset-token-secret'
  export ORGAUTH_LOCAL_ADMIN_USERNAME="$ADMIN_USER"
  export ORGAUTH_LOCAL_ADMIN_PASSWORD="$ADMIN_PASSWORD"
  export ORGAUTH_LOCAL_ADMIN_TENANT="$DEMO_TENANT"
  export ORGAUTH_LOCAL_ADMIN_PARTY="$DEMO_PARTY"
  export ORGAUTH_CHECK_REQUIRE_API_KEY='false'
  export ORGAUTH_RATE_LIMIT_ENABLED='false'
  export ORGAUTH_ORG_PORT="$ORG_PORT" ORGAUTH_ASSIGN_PORT="$ASSIGN_PORT" ORGAUTH_AUTHZ_PORT="$AUTHZ_PORT"
  export ORGAUTH_ORG_BASE_URL="http://127.0.0.1:$ORG_PORT"
  export ORGAUTH_ASSIGN_BASE_URL="http://127.0.0.1:$ASSIGN_PORT"
  export JAVA_TOOL_OPTIONS='-Dfile.encoding=UTF-8'
  mkdir -p "$DEMO_DIR/pids"
  local name port jar
  for pair in "orgauth-org:$ORG_PORT" "orgauth-assign:$ASSIGN_PORT" "orgauth-authz:$AUTHZ_PORT"; do
    name="${pair%%:*}"; port="${pair##*:}"
    jar="$(jar_for "$name")"
    [ -f "$jar" ] || fail "缺少服务 jar：$jar（先 mvn package）"
    nohup java -jar "$jar" --spring.profiles.active=local --spring.flyway.enabled=false \
      --server.port="$port" > "$LOG_DIR/$name.log" 2>&1 &
    echo $! > "$DEMO_DIR/pids/$name.pid"
    echo "  [INFO] 启动 $name（PID $!，端口 $port）"
  done
  local down=""
  for pair in "orgauth-org:$ORG_PORT" "orgauth-assign:$ASSIGN_PORT" "orgauth-authz:$AUTHZ_PORT"; do
    name="${pair%%:*}"; port="${pair##*:}"
    wait_health "$name" "$port" || down="$down $name"
  done
  [ -z "$down" ] || fail "服务未就绪：$down（日志：$LOG_DIR/<service>.log）"
}

# ---------------------------------------------------------------------------
# 1. 停服务
# ---------------------------------------------------------------------------
if [ "$SKIP_SERVICES" -eq 0 ]; then
  echo ""
  echo "==> 1/6 停止三个后端服务"
  stop_services
  echo "  [OK]   服务已停止"
else
  echo ""
  echo "==> 1/6 跳过停服务（--skip-services）"
fi

# ---------------------------------------------------------------------------
# 2. 断连接
# ---------------------------------------------------------------------------
echo ""
echo "==> 2/6 断开数据库连接"
if [ "$(scalar "$MAINTENANCE_DB" "SELECT 1 FROM pg_database WHERE datname = '$DB_NAME'")" = "1" ]; then
  run_psql "$MAINTENANCE_DB" -c "ALTER DATABASE \"$DB_NAME\" WITH ALLOW_CONNECTIONS false" >/dev/null \
    || fail "禁止新连接失败：$DB_NAME"
  TARGET_LOCKED=1
fi
conns="$(scalar "$MAINTENANCE_DB" "SELECT count(*) FROM pg_stat_activity WHERE datname IN ('$DB_NAME','$TEMPLATE_DB')")"
if [ "${conns:-0}" -gt 0 ]; then
  echo "  [WARN] 仍有 $conns 个连接，正在终止"
  run_psql "$MAINTENANCE_DB" -c "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname IN ('$DB_NAME','$TEMPLATE_DB') AND pid <> pg_backend_pid()" >/dev/null
  sleep 1
  conns="$(scalar "$MAINTENANCE_DB" "SELECT count(*) FROM pg_stat_activity WHERE datname IN ('$DB_NAME','$TEMPLATE_DB')")"
  [ "${conns:-0}" -eq 0 ] || fail "仍有 $conns 个连接，无法重建演示库"
fi
echo "  [OK]   已无连接"

# ---------------------------------------------------------------------------
# 3. DROP + CREATE TEMPLATE
# ---------------------------------------------------------------------------
echo ""
echo "==> 3/6 从模板重建演示库"
run_psql "$MAINTENANCE_DB" -c "DROP DATABASE IF EXISTS \"$DB_NAME\" WITH (FORCE)" >/dev/null \
  || fail "删除演示库失败：$DB_NAME"
echo "  [OK]   已删除演示库：$DB_NAME"
run_psql "$MAINTENANCE_DB" -c "CREATE DATABASE \"$DB_NAME\" TEMPLATE \"$TEMPLATE_DB\"" >/dev/null \
  || fail "从模板重建失败：$DB_NAME ← $TEMPLATE_DB"
echo "  [OK]   已从模板重建：$DB_NAME ← TEMPLATE $TEMPLATE_DB"
run_psql "$MAINTENANCE_DB" -c "ALTER DATABASE \"$DB_NAME\" WITH ALLOW_CONNECTIONS true" >/dev/null \
  || fail "恢复连接失败：$DB_NAME"
TARGET_LOCKED=0
TABLE_COUNT="$(table_count)"
echo "  [INFO] 当前表数：$TABLE_COUNT"

# ---------------------------------------------------------------------------
# 4. 起服务
# ---------------------------------------------------------------------------
if [ "$SKIP_SERVICES" -eq 0 ]; then
  echo ""
  echo "==> 4/6 启动三个后端服务"
  start_services
  echo "  [OK]   三个服务已启动"
else
  echo ""
  echo "==> 4/6 跳过启动服务（--skip-services）"
fi

if [ "$SKIP_SERVICES" -ne 0 ]; then
  echo ""
  echo "==> 5/6 跳过冒烟（--skip-services）"
  echo "  注意：本环境为演示环境，数据已被重置。"
  log_line OK
  FINALIZED=1
  exit 0
fi

# ---------------------------------------------------------------------------
# 5. 冒烟：登录 + /check
# ---------------------------------------------------------------------------
echo ""
echo "==> 5/6 冒烟（登录 + /check）"
wait_health orgauth-authz "$AUTHZ_PORT" || {
  echo "  --- $LOG_DIR/orgauth-authz.log (tail) ---" >&2
  tail -n 40 "$LOG_DIR/orgauth-authz.log" >&2 2>/dev/null || true
  fail "authz /health 未就绪（日志：$LOG_DIR/orgauth-authz.log）" 2
}

ORG_ID="$(scalar "$DB_NAME" "SELECT set_config('app.current_tenant', '$DEMO_TENANT', false); SELECT org_unit_id FROM orgauth_org.org_unit WHERE tenant_id = '$DEMO_TENANT' AND org_code = '$DEMO_ORG_CODE' AND transaction_to = 'infinity' LIMIT 1")"
[ -n "$ORG_ID" ] || fail "未找到演示组织（tenant=$DEMO_TENANT, org_code=$DEMO_ORG_CODE）"

DECISION=""
LAST_ERR=""
for attempt in 1 2 3; do
  LOGIN_BODY="$(printf '{"username":"%s","password":"%s"}' "$ADMIN_USER" "$ADMIN_PASSWORD")"
  LOGIN_JSON="$(curl -sS --max-time 20 -H 'Content-Type: application/json; charset=utf-8' \
    -d "$LOGIN_BODY" "http://127.0.0.1:$AUTHZ_PORT/api/v1/auth/login" 2>/dev/null || true)"
  TOKEN="$(printf '%s' "$LOGIN_JSON" | sed -n 's/.*"access_token"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')"
  if [ -z "$TOKEN" ]; then
    LAST_ERR="登录响应没有 access_token：$(printf '%s' "$LOGIN_JSON" | head -c 300)"
    sleep 2; continue
  fi
  SUBJECT_EXTRA=""
  [ -n "$DEMO_ASSIGNMENT_ID" ] && SUBJECT_EXTRA=",\"acting_assignment_id\":\"$DEMO_ASSIGNMENT_ID\""
  CHECK_BODY="$(printf '{"subject":{"party_id":"%s"%s},"action":"org:read","resource":{"type":"org","id":"%s","context_attributes":{"org_id":"%s"}}}' "$DEMO_PARTY" "$SUBJECT_EXTRA" "$ORG_ID" "$ORG_ID")"
  CHECK_JSON="$(curl -sS --max-time 20 -H "Authorization: Bearer $TOKEN" \
    -H 'Content-Type: application/json; charset=utf-8' -d "$CHECK_BODY" \
    "http://127.0.0.1:$AUTHZ_PORT/api/v1/check" 2>/dev/null || true)"
  DECISION="$(printf '%s' "$CHECK_JSON" | sed -n 's/.*"decision"[[:space:]]*:[[:space:]]*"\(ALLOW\|DENY\)".*/\1/p' | head -n 1)"
  if [ -n "$DECISION" ]; then LAST_ERR=""; break; fi
  LAST_ERR="响应缺少 decision：$(printf '%s' "$CHECK_JSON" | head -c 300)"
  sleep 2
done

if [ -z "$DECISION" ]; then
  echo ""
  echo "  [FAIL] 冒烟失败：登录或 /check 未返回 decision" >&2
  echo "  reason：$LAST_ERR" >&2
  echo "  日志路径：" >&2
  echo "    - $LOG_DIR/orgauth-authz.log" >&2
  echo "    - $LOG_DIR/orgauth-org.log" >&2
  echo "    - $LOG_DIR/orgauth-assign.log" >&2
  echo "    - $RESET_LOG" >&2
  fail "冒烟失败：登录或 /check 未返回 decision（$LAST_ERR）" 2
fi
echo "  [OK]   冒烟通过：decision = $DECISION（tenant=$DEMO_TENANT, party=$DEMO_PARTY, org=$ORG_ID）"

# ---------------------------------------------------------------------------
# 6. 完成 + 日志
# ---------------------------------------------------------------------------
echo ""
echo "==> 6/6 完成"
echo "  演示库 $DB_NAME 已重置为模板 $TEMPLATE_DB 的初始态（重置前未归档）"
echo "  注意：本环境为演示环境，数据已被重置。"
TABLE_COUNT="$(table_count)"
log_line OK
FINALIZED=1
exit 0
