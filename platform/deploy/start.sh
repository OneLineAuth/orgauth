#!/usr/bin/env bash
# =============================================================================
# OrgAuth平台 · 三服务启动 + 健康检查轮询（Linux 裸机/虚机，不依赖 docker）
#
# 用法：
#   sudo -u orgauth ./start.sh [/etc/orgauth/orgauth.env]
#
# 行为：
#   1) 读取 env 文件（默认 /etc/orgauth/orgauth.env，可由第 1 个参数覆盖）
#   2) 启动前自检：一次性列出全部缺失/冲突变量（DB_*、内部 token、gateway/token
#      secret、check-require-api-key=true 但 key 为空、prod+dev 等），并校验 Java 17
#   3) 检查端口是否被占用（占用即失败，不会静默起不来）
#   4) 按 assign -> org -> authz 顺序启动三个 jar，日志写 $ORGAUTH_HOME/logs/
#   5) 轮询 /health 直到三个都 UP 或超时（默认 120s）
#   6) 打印状态表；任一服务未就绪 → 非 0 退出
#
# 前端（可选）：START_FRONTEND=1 时用 NODE_BIN 指定的 node 直接跑
#   $ORGAUTH_FRONTEND_DIR/node_modules/vite/bin/vite.js（不依赖 npm），
#   端口 ORGAUTH_FRONTEND_PORT（默认 15173）。
#   ⚠️ Vite 5 需要 Node ≥ 18；Node 16 会报
#      TypeError: crypto$2.getRandomValues is not a function。
#   本机默认 node 太旧时：nvm use 20 后重跑，或 NODE_BIN=<node路径> 指定
#   不设 START_FRONTEND 时完全不检查 node（生产机通常由 Nginx 托管前端）。
# =============================================================================
set -euo pipefail

APP_HOME="${ORGAUTH_HOME:-/opt/orgauth}"
ENV_FILE="${1:-/etc/orgauth/orgauth.env}"
JAR_DIR="$APP_HOME/app"
LOG_DIR="$APP_HOME/logs"
RUN_DIR="$APP_HOME/run"
START_TIMEOUT="${START_TIMEOUT:-120}"
NODE_BIN="${NODE_BIN:-node}"
START_FRONTEND="${START_FRONTEND:-0}"
FRONTEND_PORT="${ORGAUTH_FRONTEND_PORT:-15173}"
MIN_NODE_MAJOR=18

log()  { printf '[start] %s\n' "$*"; }
die()  { printf '[FAIL]  %s\n' "$*" >&2; exit 1; }

# 启动前自检：一次性收集全部缺失/冲突项，避免“起不来才翻日志”。
ERRS=0
ERRORS=""
add_error() {
    ERRS=$((ERRS + 1))
    ERRORS="${ERRORS}  - $*"$'\n'
}
require_var() { # require_var <变量名> <说明>
    local name="$1" desc="$2" val=""
    eval "val=\${$name:-}"
    [ -n "$val" ] || add_error "缺少必填变量 $name（$desc）"
}

[ -r "$ENV_FILE" ] || die "读不到 env 文件：$ENV_FILE（先 cp env.example 过去，chown root:orgauth + chmod 640）"
set -a
# shellcheck disable=SC1090
. "$ENV_FILE"
set +a
APP_HOME="${ORGAUTH_HOME:-$APP_HOME}"
JAR_DIR="$APP_HOME/app"; LOG_DIR="$APP_HOME/logs"; RUN_DIR="$APP_HOME/run"

# java 探测：JAVA_BIN → JAVA_HOME/bin/java → PATH → 常见安装路径（现场 JDK 常在 /opt）。
java_usable() {
    [ -n "${1:-}" ] || return 1
    if [ -x "$1" ] 2>/dev/null; then
        return 0
    fi
    command -v "$1" >/dev/null 2>&1
}

JAVA_BIN="${JAVA_BIN:-}"
if ! java_usable "$JAVA_BIN"; then
    JAVA_BIN=""
    if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
        JAVA_BIN="$JAVA_HOME/bin/java"
    elif command -v java >/dev/null 2>&1; then
        JAVA_BIN="$(command -v java)"
    else
        for cand in /opt/jdk*/bin/java /usr/lib/jvm/*/bin/java /opt/jre*/bin/java; do
            if [ -x "$cand" ]; then
                JAVA_BIN="$cand"
                break
            fi
        done
    fi
fi
[ -n "$JAVA_BIN" ] || die "找不到 java：设置 JAVA_BIN=/opt/jdk17/bin/java 或 JAVA_HOME=/opt/jdk17（脚本也会找 /usr/lib/jvm/*/bin/java）"
JVER="$("$JAVA_BIN" -version 2>&1 | awk -F'[".]' '/version/ {print $2; exit}')"
[ "${JVER:-0}" -ge 17 ] 2>/dev/null || die "JDK 版本为 ${JVER:-未知}（$JAVA_BIN），必须 17（本包不兼容 8/11）"
log "使用 java ${JVER}（$JAVA_BIN）"

# --- Node 版本前置检查（仅前端）：Vite 5 需要 Node ≥ 18 ----------------------
node_major() { # node_major <node可执行文件> → 主版本号；失败输出空
    "$1" -v 2>/dev/null | sed -n 's/^v\([0-9][0-9]*\)\..*/\1/p' | head -n 1 || true
}

require_node18() { # 返回 0 = 可用；否则打印明确错误并返回 1
    local ver maj
    if ! command -v "$NODE_BIN" >/dev/null 2>&1; then
        printf '[FAIL] 前端需要 Node ≥ %s，当前找不到 %s；请安装或用 NODE_BIN 指定\n' \
            "$MIN_NODE_MAJOR" "$NODE_BIN" >&2
        return 1
    fi
    ver="$("$NODE_BIN" -v 2>/dev/null || true)"
    maj="$(node_major "$NODE_BIN")"
    if [ "${maj:-0}" -lt "$MIN_NODE_MAJOR" ]; then
        printf '[FAIL] 前端需要 Node ≥ %s，当前 %s；请安装或通过 NODE_BIN 指定\n' \
            "$MIN_NODE_MAJOR" "${ver:-未知}" >&2
        printf '       例：nvm use 20 后重试，或 NODE_BIN=<node路径> START_FRONTEND=1 %s\n' "$0" >&2
        printf '       （Vite 报 crypto.getRandomValues is not a function 就是 Node 太旧）\n' >&2
        return 1
    fi
    return 0
}

# 前置检查：要求起前端就先卡版本，避免"服务都起来了才发现 vite 起不来"
FRONTEND_DIR="${ORGAUTH_FRONTEND_DIR:-${APP_HOME}/frontend}"
if [ "$START_FRONTEND" = "1" ]; then
    require_node18 || die "前端未启动：Node 版本不满足要求（Vite 报 crypto.getRandomValues is not a function 就是 Node 太旧）"
    log "前端将使用 node $("$NODE_BIN" -v 2>/dev/null)（$NODE_BIN）"
fi

require_var DB_HOST "数据库地址"
require_var DB_PORT "数据库端口"
require_var DB_NAME "数据库名"
require_var DB_USER "应用连接角色，建议 orgauth_app"
require_var DB_PASSWORD "应用连接口令"
require_var ORGAUTH_INTERNAL_TOKEN "内部接口 HMAC 密钥，用 openssl rand -base64 48 生成"

MODE="$(printf '%s' "${ORGAUTH_ADMIN_AUTH_MODE:-}" | tr '[:upper:]' '[:lower:]')"
case "$MODE" in
    gateway)
        require_var ORGAUTH_GATEWAY_SECRET "gateway 模式共享密钥，用 openssl rand -base64 32 生成"
        ;;
    local)
        require_var ORGAUTH_ADMIN_TOKEN_SECRET "local 模式 HMAC 密钥，用 openssl rand -base64 48 生成"
        require_var ORGAUTH_LOCAL_ADMIN_USERNAME "本地管理员账号"
        require_var ORGAUTH_LOCAL_ADMIN_PASSWORD "本地管理员口令"
        require_var ORGAUTH_LOCAL_ADMIN_TENANT "本地管理员租户"
        require_var ORGAUTH_LOCAL_ADMIN_PARTY "本地管理员人员"
        ;;
    dev|"")
        log "警告：ORGAUTH_ADMIN_AUTH_MODE 为空或 dev，仅可用于本机验证；prod profile 下会被启动闸门拒绝"
        ;;
    *)
        add_error "ORGAUTH_ADMIN_AUTH_MODE=$MODE 不合法，只允许 gateway | local | dev"
        ;;
esac

CHECK_REQUIRE="$(printf '%s' "${ORGAUTH_CHECK_REQUIRE_API_KEY:-false}" | tr '[:upper:]' '[:lower:]')"
case "$CHECK_REQUIRE" in
    true)
        if [ -z "${ORGAUTH_CHECK_API_KEY:-}" ]; then
            add_error "ORGAUTH_CHECK_REQUIRE_API_KEY=true 但 ORGAUTH_CHECK_API_KEY 为空：启动闸门会拒绝。修复：openssl rand -hex 24 生成后填入；或显式设 ORGAUTH_CHECK_REQUIRE_API_KEY=false（仅限内网/演示，生产禁止）"
        fi
        ;;
    false|"") ;;
    *)
        add_error "ORGAUTH_CHECK_REQUIRE_API_KEY=$CHECK_REQUIRE 不合法，只允许 true | false"
        ;;
esac

PROFILE="$(printf '%s' "${SPRING_PROFILES_ACTIVE:-}" | tr '[:upper:]' '[:lower:]')"
if [ "$PROFILE" = "prod" ]; then
    case "$MODE" in
        dev|"") add_error "SPRING_PROFILES_ACTIVE=prod 但 ORGAUTH_ADMIN_AUTH_MODE=${MODE:-空}：prod 启动闸门会拒绝，必须设为 gateway 或 local" ;;
    esac
    if [ "$CHECK_REQUIRE" != "true" ]; then
        add_error "SPRING_PROFILES_ACTIVE=prod 要求 ORGAUTH_CHECK_REQUIRE_API_KEY=true（当前 ${CHECK_REQUIRE:-未设}），否则启动闸门拒绝"
    fi
fi

if [ "$ERRS" -gt 0 ]; then
    printf '\n[FAIL] 启动前自检发现 %d 项缺失/冲突：\n%s' "$ERRS" "$ERRORS" >&2
    printf '       完整变量模板见 deploy/env.example；密钥一律用 openssl rand 生成。\n' >&2
    exit 1
fi

# DB_* → Spring 标准属性（显式导出，避免只配 DB_USER/DB_PASSWORD 却仍走配置默认值）。
SPRING_DATASOURCE_URL="${SPRING_DATASOURCE_URL:-jdbc:postgresql://${DB_HOST}:${DB_PORT}/${DB_NAME}}"
SPRING_DATASOURCE_USERNAME="${SPRING_DATASOURCE_USERNAME:-$DB_USER}"
SPRING_DATASOURCE_PASSWORD="${SPRING_DATASOURCE_PASSWORD:-$DB_PASSWORD}"
export SPRING_DATASOURCE_URL SPRING_DATASOURCE_USERNAME SPRING_DATASOURCE_PASSWORD

# 后端默认只监听本机，对外只经 nginx；需要跨机时显式覆盖 SERVER_ADDRESS。
SERVER_ADDRESS="${SERVER_ADDRESS:-127.0.0.1}"
export SERVER_ADDRESS

case "$DB_USER" in
    orgauth_migrator|postgres)
        log "警告：DB_USER=$DB_USER 会绕过/拥有 RLS 权限，生产运行期应使用 orgauth_app" ;;
esac

ORGAUTH_ORG_PORT="${ORGAUTH_ORG_PORT:-18081}"
ORGAUTH_ASSIGN_PORT="${ORGAUTH_ASSIGN_PORT:-18083}"
ORGAUTH_AUTHZ_PORT="${ORGAUTH_AUTHZ_PORT:-18084}"
ORGAUTH_ASSIGN_BASE_URL="${ORGAUTH_ASSIGN_BASE_URL:-http://127.0.0.1:$ORGAUTH_ASSIGN_PORT}"
ORGAUTH_ORG_BASE_URL="${ORGAUTH_ORG_BASE_URL:-http://127.0.0.1:$ORGAUTH_ORG_PORT}"
export ORGAUTH_ORG_PORT ORGAUTH_ASSIGN_PORT ORGAUTH_AUTHZ_PORT
export ORGAUTH_ASSIGN_BASE_URL ORGAUTH_ORG_BASE_URL
export JAVA_TOOL_OPTIONS="-Dfile.encoding=UTF-8"
mkdir -p "$LOG_DIR" "$RUN_DIR"

ports_busy() { # ports_busy <port>...
    local p
    for p in "$@"; do
        if (exec 3<>"/dev/tcp/127.0.0.1/$p") 2>/dev/null; then
            exec 3>&- 2>/dev/null || true
            printf '%s ' "$p"
        fi
    done
}

alive() { [ -f "$RUN_DIR/$1.pid" ] && kill -0 "$(cat "$RUN_DIR/$1.pid")" 2>/dev/null; }

launch() { # launch <name> <jar> <port>
    local name="$1" jar="$JAR_DIR/$2" port="$3"
    [ -f "$jar" ] || die "缺少 jar：$jar（把 orgauth-$name 的构建产物放到 $JAR_DIR）"
    if alive "$name"; then
        log "$name 已在运行（pid $(cat "$RUN_DIR/$name.pid")），跳过"
        return 0
    fi
    log "启动 $name → 端口 $port，监听 $SERVER_ADDRESS，日志 $LOG_DIR/$name.log"
    # shellcheck disable=SC2086
    nohup "$JAVA_BIN" ${JAVA_OPTS:--Xms512m -Xmx1024m -Dfile.encoding=UTF-8} \
        -jar "$jar" >>"$LOG_DIR/$name.log" 2>&1 &
    echo $! >"$RUN_DIR/$name.pid"
}

BUSY=""
for pair in "assign:$ORGAUTH_ASSIGN_PORT" "org:$ORGAUTH_ORG_PORT" "authz:$ORGAUTH_AUTHZ_PORT"; do
    name="${pair%%:*}"; port="${pair##*:}"
    if alive "$name"; then
        log "$name 已在运行（pid $(cat "$RUN_DIR/$name.pid")），沿用"
        continue
    fi
    [ -z "$(ports_busy "$port")" ] || BUSY="$BUSY $port($name)"
done
[ -z "$BUSY" ] || die "端口已被占用：$BUSY。用 'ss -ltnp' 查占用者；或改 ORGAUTH_*_PORT 与 ORGAUTH_ASSIGN_BASE_URL 后重试（只改一个会让 org 打到旧 assign）"

# 先 assign（org 的变更执行依赖它），再 org，最后 authz
launch assign orgauth-assign.jar "$ORGAUTH_ASSIGN_PORT"
launch org    orgauth-org.jar    "$ORGAUTH_ORG_PORT"
launch authz  orgauth-authz.jar  "$ORGAUTH_AUTHZ_PORT"

health_up() {
    local url="$1/health"
    if command -v curl >/dev/null 2>&1; then
        curl -fsS --max-time 2 "$url" 2>/dev/null | grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"'
    else
        wget -qO- --timeout=2 "$url" 2>/dev/null | grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"'
    fi
}

deadline=$((SECONDS + START_TIMEOUT))
log "等待三服务 /health（最长 ${START_TIMEOUT}s）..."
while :; do
    up=0
    health_up "http://127.0.0.1:$ORGAUTH_ORG_PORT"    && up=$((up + 1))
    health_up "http://127.0.0.1:$ORGAUTH_ASSIGN_PORT" && up=$((up + 1))
    health_up "http://127.0.0.1:$ORGAUTH_AUTHZ_PORT"  && up=$((up + 1))
    [ "$up" -eq 3 ] && break
    if [ "$SECONDS" -ge "$deadline" ]; then
        for s in org assign authz; do
            printf '\n---- %s 日志尾部 ----\n' "$s"
            tail -n 30 "$LOG_DIR/orgauth-$s.log" 2>/dev/null || true
        done
        die "超时：3 个服务中仅 $up 个 /health=UP。按上面的日志排障（常见：DB 连不上、密钥缺失被启动闸门拒绝、jar 版本旧）"
    fi
    sleep 2
done

printf '\n%s\n' '============================================================'
for s in org assign authz; do
    p="ORGAUTH_${s^^}_PORT"
    printf '  UP    orgauth-%-7s : %s   pid %s\n' "$s" "${!p}" "$(cat "$RUN_DIR/orgauth-$s.pid" 2>/dev/null || echo -)"
done
printf '%s\n\n' '============================================================'

# 前端（vite）：不依赖 npm，直接用指定 node 跑 vite.js
if [ "$START_FRONTEND" = "1" ]; then
    VITE_JS="$FRONTEND_DIR/node_modules/vite/bin/vite.js"
    [ -f "$VITE_JS" ] || die "前端依赖未安装：$VITE_JS 不存在。先 cd $FRONTEND_DIR && npm ci"
    if [ -n "$(ports_busy "$FRONTEND_PORT")" ]; then
        log "frontend(vite) 已在 :$FRONTEND_PORT 运行，跳过"
    else
        log "启动 frontend(vite) → 端口 $FRONTEND_PORT，日志 $LOG_DIR/frontend.log"
        export ORGAUTH_FRONTEND_PORT="$FRONTEND_PORT"
        (
            cd "$FRONTEND_DIR" || exit 1
            nohup "$NODE_BIN" "$VITE_JS" >>"$LOG_DIR/frontend.log" 2>&1 &
            echo $! >"$RUN_DIR/frontend.pid"
        )
        fe_deadline=$((SECONDS + 60))
        while [ -z "$(ports_busy "$FRONTEND_PORT")" ]; do
            if [ "$SECONDS" -ge "$fe_deadline" ]; then
                tail -n 20 "$LOG_DIR/frontend.log" 2>/dev/null || true
                die "前端 60s 内未监听 :$FRONTEND_PORT（看上面的 frontend.log；Node < 18 会报 crypto.getRandomValues）"
            fi
            sleep 2
        done
        log "frontend(vite) 就绪：http://127.0.0.1:$FRONTEND_PORT（pid $(cat "$RUN_DIR/frontend.pid" 2>/dev/null || echo -)）"
    fi
fi

log "三服务就绪。下一步：sudo -u orgauth ./smoke.sh"
