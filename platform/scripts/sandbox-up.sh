#!/usr/bin/env bash
# =============================================================================
# OrgAuth· 一键沙箱（Linux / macOS）
#
# 一条命令完成：前置检查（PG / JDK）→ 建或复用库 → 跑迁移 → 灌演示数据
# → 起三个服务 → 调用快照回填 → 跑一次 /check 并打印结果。
#
# 幂等：重复执行不重复建库、不重复灌数据；服务已就绪则复用。
# 演示租户 T-DEMO / 主体 P-DEMO-001 / 组织根 376908495238336512。
# 脚本内不含任何真实密钥：API Key 与管理员口令都是沙箱占位值。
#
# 用法：
#   ORGAUTH_PG_PASSWORD='******' ./sandbox-up.sh --pg-user postgres
#   ./sandbox-up.sh --pg-user orgauth_migrator --pg-password '******'
#   ./sandbox-up.sh --stop
#
# 退出码：0 成功 / 2 前置 / 3 建库 / 4 迁移 / 5 演示数据 / 6 服务 / 7 回填 / 8 判定
# =============================================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PLATFORM_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
BACKEND_DIR="$PLATFORM_DIR/backend"
SQL_DIR="$PLATFORM_DIR/sql"
SANDBOX_DIR="$PLATFORM_DIR/.sandbox"
LOG_DIR="$SANDBOX_DIR/logs"
STATE_FILE="$SANDBOX_DIR/state.env"

TENANT="T-DEMO"
PARTY="P-DEMO-001"
ORG_ID="376908495238336512"
SANDBOX_API_KEY="orgauth-sandbox-demo-key"

DB_HOST="127.0.0.1"
DB_PORT="5432"
DB_NAME="orgauth_sandbox"
PG_USER="postgres"
PG_PASSWORD="${ORGAUTH_PG_PASSWORD:-${PGPASSWORD:-}}"
PSQL_PATH=""
ORG_PORT="18081"
ASSIGN_PORT="18083"
AUTHZ_PORT="18084"
ADMIN_USER="admin"
ADMIN_PASSWORD="admin"
SKIP_BUILD=0
STOP=0

say()  { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }
ok()   { printf '  \033[1;32m[OK]\033[0m   %s\n' "$*"; }
info() { printf '  \033[1;30m[INFO]\033[0m %s\n' "$*"; }
warn() { printf '  \033[1;33m[WARN]\033[0m %s\n' "$*"; }

fail() {
    local code="$1" msg="$2" hint="${3:-}"
    printf '\n\033[1;31m============================================================\033[0m\n'
    printf '\033[1;31m [FAIL] %s\033[0m\n' "$msg"
    [ -n "$hint" ] && printf '\033[1;33m 下一步：%s\033[0m\n' "$hint"
    printf '\033[1;33m 日志目录：%s\033[0m\n' "$LOG_DIR"
    printf '\033[1;31m============================================================\033[0m\n'
    exit "$code"
}

show_log_tail() {
    local path="$1" lines="${2:-20}"
    if [ -f "$path" ]; then
        printf '  ---- %s（末 %s 行）----\n' "$path" "$lines"
        tail -n "$lines" "$path" | sed 's/^/  /'
    fi
}

need() {
    command -v "$1" >/dev/null 2>&1 || fail 2 "缺少命令：$1" "安装 $1 后重试"
}

usage() {
    cat <<'EOF'
用法: ./sandbox-up.sh [选项]

  --db-host <host>        数据库主机，默认 127.0.0.1
  --db-port <port>        数据库端口，默认 5432
  --db <name>             沙箱库名，默认 orgauth_sandbox
  --pg-user <user>        建库/迁移账号，默认 postgres
  --pg-password <pwd>     数据库口令；也可用 ORGAUTH_PG_PASSWORD / PGPASSWORD
  --psql <path>           psql 可执行文件；默认从 PATH 与常见目录探测
  --org-port <port>       默认 18081
  --assign-port <port>    默认 18083
  --authz-port <port>     默认 18084
  --admin-user <name>     沙箱管理员，默认 admin
  --admin-password <pwd>  沙箱管理员口令，默认 admin（占位值）
  --skip-build            缺 jar 时不自动 mvn package
  --stop                  停止本脚本启动的三个服务（不删库）
  -h, --help              显示本帮助
EOF
}

# ---------------------------------------------------------------------------
# 参数
# ---------------------------------------------------------------------------
while [ "$#" -gt 0 ]; do
    case "$1" in
        --db-host)       DB_HOST="${2:?}"; shift 2 ;;
        --db-port)       DB_PORT="${2:?}"; shift 2 ;;
        --db)            DB_NAME="${2:?}"; shift 2 ;;
        --pg-user)       PG_USER="${2:?}"; shift 2 ;;
        --pg-password)   PG_PASSWORD="${2:?}"; shift 2 ;;
        --psql)          PSQL_PATH="${2:?}"; shift 2 ;;
        --org-port)      ORG_PORT="${2:?}"; shift 2 ;;
        --assign-port)   ASSIGN_PORT="${2:?}"; shift 2 ;;
        --authz-port)    AUTHZ_PORT="${2:?}"; shift 2 ;;
        --admin-user)    ADMIN_USER="${2:?}"; shift 2 ;;
        --admin-password) ADMIN_PASSWORD="${2:?}"; shift 2 ;;
        --skip-build)    SKIP_BUILD=1; shift ;;
        --stop)          STOP=1; shift ;;
        -h|--help)       usage; exit 0 ;;
        *)               usage >&2; fail 2 "未知参数：$1" ;;
    esac
done

mkdir -p "$SANDBOX_DIR" "$LOG_DIR"

# ---------------------------------------------------------------------------
# 停止模式
# ---------------------------------------------------------------------------
if [ "$STOP" -eq 1 ]; then
    stopped=0
    for name in orgauth-org orgauth-assign orgauth-authz; do
        pid_file="$SANDBOX_DIR/$name.pid"
        [ -f "$pid_file" ] || continue
        pid="$(cat "$pid_file" 2>/dev/null || true)"
        if [[ "$pid" =~ ^[0-9]+$ ]] && kill -0 "$pid" 2>/dev/null; then
            kill "$pid" 2>/dev/null || true
            sleep 1
            kill -9 "$pid" 2>/dev/null || true
            ok "已停止 $name（PID $pid）"
            stopped=$((stopped + 1))
        fi
        rm -f "$pid_file"
    done
    rm -f "$STATE_FILE"
    [ "$stopped" -eq 0 ] && info "没有由本脚本记录的服务在运行。"
    exit 0
fi

# ---------------------------------------------------------------------------
# 1. 前置检查
# ---------------------------------------------------------------------------
say "1/7 前置检查（PostgreSQL 客户端 / JDK 17+ / curl / openssl）"

if [ -n "$PSQL_PATH" ]; then
    [ -x "$PSQL_PATH" ] || fail 2 "psql 不存在或不可执行：$PSQL_PATH" "用 --psql 指向 psql" 2
else
    if command -v psql >/dev/null 2>&1; then
        PSQL_PATH="$(command -v psql)"
    else
        for candidate in /usr/pgsql-*/bin/psql /usr/lib/postgresql/*/bin/psql /opt/homebrew/bin/psql; do
            [ -x "$candidate" ] && PSQL_PATH="$candidate" && break
        done
    fi
fi
[ -n "$PSQL_PATH" ] || fail 2 "找不到 psql（PostgreSQL 客户端）" "安装 PostgreSQL 14+，或传 --psql /usr/pgsql-16/bin/psql" 2
ok "psql: $PSQL_PATH"

need java
JAVA_BIN="$(command -v java)"
JAVA_VERSION="$(java -version 2>&1 | head -n 1)"
if [[ "$JAVA_VERSION" =~ version\ \"([0-9]+) ]]; then
    JAVA_MAJOR="${BASH_REMATCH[1]}"
else
    fail 2 "无法识别 Java 版本：$JAVA_VERSION" "确认 java -version 可执行且为 JDK 17+" 2
fi
[ "$JAVA_MAJOR" -ge 17 ] || fail 2 "JDK 版本过低：$JAVA_MAJOR（需要 17+）" "安装 JDK 17 并调整 JAVA_HOME/PATH" 2
ok "java: $JAVA_BIN（$JAVA_MAJOR）"

need curl
need openssl

if [[ ! "$DB_NAME" =~ ^[A-Za-z0-9_]+$ ]]; then
    fail 2 "库名不合法：$DB_NAME" "库名只能包含字母、数字、下划线" 2
fi

if [ -z "$PG_PASSWORD" ]; then
    if [ -t 0 ]; then
        read -r -s -p "  请输入 $PG_USER@$DB_HOST:$DB_PORT 的口令: " PG_PASSWORD
        printf '\n'
    else
        fail 2 "未提供数据库口令且当前环境不可交互" "传 --pg-password，或设置环境变量 ORGAUTH_PG_PASSWORD" 2
    fi
fi
[ -n "$PG_PASSWORD" ] || fail 2 "数据库口令为空" "设置 ORGAUTH_PG_PASSWORD，或传 --pg-password" 2
export PGPASSWORD="$PG_PASSWORD"
export PGCLIENTENCODING="UTF8"

VERSION_TEXT="$("$PSQL_PATH" -h "$DB_HOST" -p "$DB_PORT" -U "$PG_USER" -d postgres -tAc 'SHOW server_version;' 2>&1)"
if [ $? -ne 0 ]; then
    fail 2 "连不上 PostgreSQL（$DB_HOST:$DB_PORT，用户 $PG_USER）" "确认 PG 已启动、端口/账号/口令正确；先试 psql -h 127.0.0.1 -U $PG_USER -c 'select 1'" 2
fi
VERSION_TEXT="$(printf '%s' "$VERSION_TEXT" | tr -d '[:space:]')"
PG_MAJOR="${VERSION_TEXT%%.*}"
if [[ "$PG_MAJOR" =~ ^[0-9]+$ ]] && [ "$PG_MAJOR" -lt 13 ]; then
    fail 2 "PostgreSQL 版本过低：$VERSION_TEXT（需要 13+，生产基线 16）" "升级到 PostgreSQL 14+（生产 16）" 2
fi
if [[ "$PG_MAJOR" =~ ^[0-9]+$ ]] && [ "$PG_MAJOR" -eq 13 ]; then
    warn "PostgreSQL 13 仅用于本地沙箱；生产/CI 必须 14+（基线 16）"
fi
ok "PostgreSQL: $VERSION_TEXT"

# ---------------------------------------------------------------------------
# 2. 建库 / 复用
# ---------------------------------------------------------------------------
say "2/7 数据库 $DB_NAME"
DB_EXISTS="$("$PSQL_PATH" -h "$DB_HOST" -p "$DB_PORT" -U "$PG_USER" -d postgres -tAc "SELECT 1 FROM pg_database WHERE datname = '$DB_NAME';" 2>/dev/null | tr -d '[:space:]')"
if [ "$DB_EXISTS" = "1" ]; then
    ok "已存在，复用：$DB_NAME（不会重复建库）"
else
    info "创建数据库 $DB_NAME ..."
    "$PSQL_PATH" -h "$DB_HOST" -p "$DB_PORT" -U "$PG_USER" -d postgres -v ON_ERROR_STOP=1 \
        -c "CREATE DATABASE \"$DB_NAME\";" >/dev/null 2>&1
    if [ $? -ne 0 ]; then
        fail 3 "建库失败：$DB_NAME" "确认 $PG_USER 有 CREATEDB 权限，或让 DBA 先执行 CREATE DATABASE $DB_NAME" 3
    fi
    ok "已创建：$DB_NAME"
fi

# ---------------------------------------------------------------------------
# 3. 迁移（Linux 用 run-all.sh）
# ---------------------------------------------------------------------------
say "3/7 执行数据库迁移（V1..V34，幂等）"
RUN_ALL="$SQL_DIR/run-all.sh"
[ -f "$RUN_ALL" ] || fail 4 "缺少迁移运行器：$RUN_ALL" "检查仓库完整性（platform/sql/run-all.sh）" 4
MIG_LOG="$LOG_DIR/migrate.log"
info "运行器日志：$MIG_LOG"
bash "$RUN_ALL" --host "$DB_HOST" --port "$DB_PORT" --db "$DB_NAME" --user "$PG_USER" \
    --psql "$PSQL_PATH" 2>&1 | tee "$MIG_LOG"
MIG_CODE="${PIPESTATUS[0]}"
if [ "$MIG_CODE" -ne 0 ]; then
    show_log_tail "$MIG_LOG" 30
    fail 4 "迁移失败（exit=$MIG_CODE）" "看 $MIG_LOG 中 FAIL 前一屏；修复后重跑本脚本（迁移幂等）" 4
fi
ok "迁移完成且台账齐平"

# ---------------------------------------------------------------------------
# 4. 演示数据
# ---------------------------------------------------------------------------
say "4/7 灌演示数据（T-DEMO）"
SEED="$SQL_DIR/init-demo.sql"
[ -f "$SEED" ] || fail 5 "缺少演示数据脚本：$SEED" "检查 platform/sql/init-demo.sql" 5
SEED_LOG="$LOG_DIR/seed.log"
"$PSQL_PATH" -h "$DB_HOST" -p "$DB_PORT" -U "$PG_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 -f "$SEED" 2>&1 | tee "$SEED_LOG"
SEED_CODE="${PIPESTATUS[0]}"
if [ "$SEED_CODE" -ne 0 ]; then
    show_log_tail "$SEED_LOG" 25
    fail 5 "演示数据写入失败（exit=$SEED_CODE）" "看 $SEED_LOG；常见原因：迁移没跑完、库被其他数据污染" 5
fi
ok "演示数据就绪（重复执行不会重复插入）"

# ---------------------------------------------------------------------------
# 5. 构建（仅缺 jar）与启动
# ---------------------------------------------------------------------------
say "5/7 启动三个服务"
JARS=(
    "$BACKEND_DIR/orgauth-org/target/orgauth-org-1.0.0-SNAPSHOT.jar"
    "$BACKEND_DIR/orgauth-assign/target/orgauth-assign-1.0.0-SNAPSHOT.jar"
    "$BACKEND_DIR/orgauth-authz/target/orgauth-authz-1.0.0-SNAPSHOT.jar"
)
MISSING=0
for jar in "${JARS[@]}"; do [ -f "$jar" ] || MISSING=1; done

if [ "$MISSING" -eq 1 ]; then
    if [ "$SKIP_BUILD" -eq 1 ]; then
        fail 6 "缺少服务 jar 且指定了 --skip-build" "去掉 --skip-build，或先执行 cd platform/backend && mvn -Dmaven.test.skip=true -pl orgauth-org,orgauth-assign,orgauth-authz -am package" 6
    fi
    if ! command -v mvn >/dev/null 2>&1; then
        fail 6 "缺少服务 jar，且找不到 Maven" "安装 Maven 3.9+，或先构建：cd platform/backend && mvn -Dmaven.test.skip=true -pl orgauth-org,orgauth-assign,orgauth-authz -am package" 6
    fi
    BUILD_LOG="$LOG_DIR/build.log"
    info "首次构建（日志：$BUILD_LOG）..."
    ( cd "$BACKEND_DIR" && mvn -q -Dmaven.test.skip=true -pl orgauth-org,orgauth-assign,orgauth-authz -am package ) >"$BUILD_LOG" 2>&1
    BUILD_CODE=$?
    if [ "$BUILD_CODE" -ne 0 ]; then
        show_log_tail "$BUILD_LOG" 30
        fail 6 "构建失败（exit=$BUILD_CODE）" "看 $BUILD_LOG；也可手工 mvn package" 6
    fi
    ok "构建完成"
fi

health() {
    curl -fsS --max-time 3 "http://127.0.0.1:$1/health" >/dev/null 2>&1
}

port_open() {
    (exec 3<>"/dev/tcp/127.0.0.1/$1") >/dev/null 2>&1 && exec 3>&- && return 0
    return 1
}

STATE_MATCH=0
if [ -f "$STATE_FILE" ]; then
    # shellcheck disable=SC1090
    source "$STATE_FILE"
    if [ "${ST_DB_NAME:-}" = "$DB_NAME" ] && [ "${ST_DB_HOST:-}" = "$DB_HOST" ] \
        && [ "${ST_DB_PORT:-}" = "$DB_PORT" ] && [ "${ST_ORG_PORT:-}" = "$ORG_PORT" ] \
        && [ "${ST_ASSIGN_PORT:-}" = "$ASSIGN_PORT" ] && [ "${ST_AUTHZ_PORT:-}" = "$AUTHZ_PORT" ]; then
        STATE_MATCH=1
        INTERNAL_TOKEN="${ST_INTERNAL_TOKEN:-}"
        ADMIN_SECRET="${ST_ADMIN_SECRET:-}"
    fi
fi

if [ "$STATE_MATCH" -eq 1 ] && health "$ORG_PORT" && health "$ASSIGN_PORT" && health "$AUTHZ_PORT"; then
    ok "三个服务已在运行，复用（不会重复启动）"
else
    if [ "$STATE_MATCH" -eq 0 ]; then
        OCCUPIED=""
        for pair in "orgauth-org:$ORG_PORT" "orgauth-assign:$ASSIGN_PORT" "orgauth-authz:$AUTHZ_PORT"; do
            p="${pair##*:}"
            port_open "$p" && OCCUPIED="$OCCUPIED ${pair}"
        done
        [ -n "$OCCUPIED" ] && fail 6 "端口已被其他进程占用：$OCCUPIED" "换端口重试，例如 --org-port 28081 --assign-port 28083 --authz-port 28084" 6
        INTERNAL_TOKEN="$(openssl rand -base64 32 | tr -d '=+/')"
        ADMIN_SECRET="$(openssl rand -base64 32 | tr -d '=+/')"
        cat > "$STATE_FILE" <<EOF
ST_DB_NAME=$(printf '%q' "$DB_NAME")
ST_DB_HOST=$(printf '%q' "$DB_HOST")
ST_DB_PORT=$(printf '%q' "$DB_PORT")
ST_ORG_PORT=$(printf '%q' "$ORG_PORT")
ST_ASSIGN_PORT=$(printf '%q' "$ASSIGN_PORT")
ST_AUTHZ_PORT=$(printf '%q' "$AUTHZ_PORT")
ST_INTERNAL_TOKEN=$(printf '%q' "$INTERNAL_TOKEN")
ST_ADMIN_SECRET=$(printf '%q' "$ADMIN_SECRET")
ST_API_KEY=$(printf '%q' "$SANDBOX_API_KEY")
EOF
        chmod 600 "$STATE_FILE" 2>/dev/null || true
    fi
fi

[ -n "${INTERNAL_TOKEN:-}" ] || INTERNAL_TOKEN="$(openssl rand -base64 32 | tr -d '=+/')"
[ -n "${ADMIN_SECRET:-}" ] || ADMIN_SECRET="$(openssl rand -base64 32 | tr -d '=+/')"

export DB_HOST DB_PORT DB_NAME DB_USER="$PG_USER" DB_PASSWORD="$PG_PASSWORD"
export ORGAUTH_INTERNAL_TOKEN="$INTERNAL_TOKEN"
export ORGAUTH_ADMIN_AUTH_MODE="local"
export ORGAUTH_ADMIN_TOKEN_SECRET="$ADMIN_SECRET"
export ORGAUTH_LOCAL_ADMIN_USERNAME="$ADMIN_USER"
export ORGAUTH_LOCAL_ADMIN_PASSWORD="$ADMIN_PASSWORD"
export ORGAUTH_LOCAL_ADMIN_TENANT="$TENANT"
export ORGAUTH_LOCAL_ADMIN_PARTY="$PARTY"
export ORGAUTH_LOCAL_ADMIN_ROLE="platform_admin"
export ORGAUTH_CHECK_REQUIRE_API_KEY="true"
export ORGAUTH_CHECK_API_KEY="$SANDBOX_API_KEY"
export ORGAUTH_CHECK_API_KEY_NAME="SANDBOX-DEMO"
export ORGAUTH_RATE_LIMIT_ENABLED="false"
export ORGAUTH_ORG_PORT="$ORG_PORT"
export ORGAUTH_ASSIGN_PORT="$ASSIGN_PORT"
export ORGAUTH_AUTHZ_PORT="$AUTHZ_PORT"
export ORGAUTH_ORG_BASE_URL="http://127.0.0.1:$ORG_PORT"
export ORGAUTH_ASSIGN_BASE_URL="http://127.0.0.1:$ASSIGN_PORT"
export JAVA_TOOL_OPTIONS="-Dfile.encoding=UTF-8"

start_service() {
    local name="$1" port="$2" jar="$3"
    if health "$port"; then return 0; fi
    nohup java -jar "$jar" \
        --spring.profiles.active=sandbox \
        --spring.flyway.enabled=false \
        --server.port="$port" \
        >"$LOG_DIR/$name.log" 2>&1 &
    echo $! > "$SANDBOX_DIR/$name.pid"
    info "启动 $name（PID $!，端口 $port）"
}

start_service "orgauth-org"    "$ORG_PORT"    "${JARS[0]}"
start_service "orgauth-assign" "$ASSIGN_PORT" "${JARS[1]}"
start_service "orgauth-authz"  "$AUTHZ_PORT"  "${JARS[2]}"

DOWN=""
for pair in "orgauth-org:$ORG_PORT" "orgauth-assign:$ASSIGN_PORT" "orgauth-authz:$AUTHZ_PORT"; do
    name="${pair%%:*}"
    port="${pair##*:}"
    ready=0
    for _ in $(seq 1 120); do
        if health "$port"; then ready=1; break; fi
        sleep 1
    done
    [ "$ready" -eq 1 ] || DOWN="$DOWN $name"
done
if [ -n "$DOWN" ]; then
    for name in $DOWN; do
        show_log_tail "$LOG_DIR/$name.log" 25
    done
    fail 6 "服务未就绪：$DOWN" "看上面日志；常见原因：端口占用、数据库连接失败（DB_*）、Flyway 未关闭" 6
fi
ok "三个服务就绪：org=$ORG_PORT assign=$ASSIGN_PORT authz=$AUTHZ_PORT"

# ---------------------------------------------------------------------------
# 6. 快照回填
# ---------------------------------------------------------------------------
say "6/7 回填权限快照（/check 依赖快照表）"
BF_PATH="/internal/v1/authz/snapshot/backfill"
TS="$(date +%s)"
SIG="$(printf '%s\n%s\n%s' "$TS" "$TENANT" "$BF_PATH" | openssl dgst -sha256 -hmac "$INTERNAL_TOKEN" -binary | base64 | tr -d '\n')"
BF_BODY="$(curl -sS --max-time 120 -X POST \
    "http://127.0.0.1:$AUTHZ_PORT$BF_PATH?tenant_id=$TENANT" \
    -H "X-Internal-Timestamp: $TS" \
    -H "X-Internal-Token: $SIG" \
    -H "X-Tenant-Id: $TENANT" 2>&1)"
if ! printf '%s' "$BF_BODY" | grep -q '"code"[[:space:]]*:[[:space:]]*"OK"'; then
    show_log_tail "$LOG_DIR/orgauth-authz.log" 25
    show_log_tail "$LOG_DIR/orgauth-assign.log" 15
    fail 7 "快照回填失败：$BF_BODY" "确认三个服务连同一个库、ORGAUTH_INTERNAL_TOKEN 一致；空快照时 /check 会返回 1005" 7
fi
ok "快照回填成功：$BF_BODY"

# ---------------------------------------------------------------------------
# 7. 登录 + 第一次判定
# ---------------------------------------------------------------------------
say "7/7 登录并跑第一次判定"
LOGIN="$(curl -sS --max-time 20 -X POST "http://127.0.0.1:$AUTHZ_PORT/api/v1/auth/login" \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}" 2>&1)"
TOKEN="$(printf '%s' "$LOGIN" | sed -n 's/.*"access_token":"\([^"]*\)".*/\1/p')"
if [ -z "$TOKEN" ]; then
    fail 8 "登录失败：$LOGIN" "确认服务以 ORGAUTH_ADMIN_AUTH_MODE=local 启动（本脚本已设置）；看 $LOG_DIR/orgauth-authz.log" 8
fi
ok "登录成功（Bearer）"

CHECK_BODY="{\"subject\":{\"party_id\":\"$PARTY\"},\"action\":\"org:read\",\"resource\":{\"type\":\"org\",\"id\":\"$ORG_ID\",\"context_attributes\":{\"org_id\":\"$ORG_ID\"}}}"
CHECK="$(curl -sS --max-time 20 -w '\n%{http_code}' -X POST "http://127.0.0.1:$AUTHZ_PORT/api/v1/check" \
    -H "Authorization: Bearer $TOKEN" \
    -H 'Content-Type: application/json' \
    -d "$CHECK_BODY" 2>&1)"
CHECK_CODE="$(printf '%s' "$CHECK" | tail -n 1)"
CHECK_JSON="$(printf '%s' "$CHECK" | sed '$d')"
DECISION="$(printf '%s' "$CHECK_JSON" | sed -n 's/.*"decision":"\([^"]*\)".*/\1/p')"
REASON="$(printf '%s' "$CHECK_JSON" | sed -n 's/.*"reason":"\([^"]*\)".*/\1/p')"

printf '\n\033[1;32m------------------------------------------------------------\033[0m\n'
printf '\033[1;32m [check] HTTP %s  decision = %s\033[0m\n' "$CHECK_CODE" "${DECISION:-?}"
printf '\033[1;32m reason  = %s\033[0m\n' "${REASON:-?}"
printf '\033[1;32m------------------------------------------------------------\033[0m\n'
printf '%s\n' "$CHECK_JSON"
[ "$CHECK_CODE" = "200" ] || fail 8 "判定返回 HTTP $CHECK_CODE（期望 200）" "看响应 code/data，按错误码修请求；DENY 也是 200" 8

say "沙箱就绪"
printf '  authz      http://127.0.0.1:%s\n' "$AUTHZ_PORT"
printf '  org        http://127.0.0.1:%s\n' "$ORG_PORT"
printf '  assign     http://127.0.0.1:%s\n' "$ASSIGN_PORT"
printf '  登录       %s / %s（沙箱占位口令）\n' "$ADMIN_USER" "$ADMIN_PASSWORD"
printf '  API Key    %s（沙箱占位值，非真实密钥）\n' "$SANDBOX_API_KEY"
printf '  Postman    baseUrl=http://127.0.0.1:%s tenantId=%s partyId=%s orgId=%s\n' "$AUTHZ_PORT" "$TENANT" "$PARTY" "$ORG_ID"
printf '  日志       %s\n' "$LOG_DIR"
printf '\n  重复执行本脚本：不会重复建库/灌数据，服务已运行则直接复用。\n'
printf '  停止服务：bash %s --stop\n' "$0"
exit 0
