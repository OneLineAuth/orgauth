#!/usr/bin/env bash
# =============================================================================
# OrgAuth · 外部存活探活 + 告警（Linux / 无第三方依赖）
#
# 探测：org / assign / authz 的 /health、PostgreSQL SELECT 1，可选 verify 表数快查。
# 每项独立执行并输出一行；任一失败退出码 1。--quiet 仅在异常时输出。
#
# 告警：ORGAUTH_ALERT_WEBHOOK（HTTP POST JSON）或 ORGAUTH_ALERT_CMD（任意命令）。
#       连续失败达到阈值（默认 2）才发；告警失败只记日志，不改探测退出码。
#
# 依赖：bash、curl（HTTP）、psql（DB 探活）；不用 jq / nc / bc。
# =============================================================================
set -uo pipefail

ORG_URL="${ORGAUTH_ORG_URL:-http://127.0.0.1:${ORGAUTH_ORG_PORT:-18081}}"
ASSIGN_URL="${ORGAUTH_ASSIGN_URL:-http://127.0.0.1:${ORGAUTH_ASSIGN_PORT:-18083}}"
AUTHZ_URL="${ORGAUTH_AUTHZ_URL:-http://127.0.0.1:${ORGAUTH_AUTHZ_PORT:-18084}}"

DB_CONN="${ORGAUTH_DB_CONN:-${DATABASE_URL:-}}"
DB_HOST="${DB_HOST:-127.0.0.1}"
DB_PORT="${DB_PORT:-5432}"
DB_NAME="${DB_NAME:-orgauth}"
DB_USER="${DB_USER:-orgauth_app}"
DB_PASSWORD="${DB_PASSWORD:-${PGPASSWORD:-}}"

TIMEOUT="${ORGAUTH_PROBE_TIMEOUT:-5}"
VERIFY=0
QUIET=0
THRESHOLD="${ORGAUTH_ALERT_THRESHOLD:-2}"
STATE_FILE="${ORGAUTH_PROBE_STATE:-}"
ALERT_WEBHOOK="${ORGAUTH_ALERT_WEBHOOK:-}"
ALERT_CMD="${ORGAUTH_ALERT_CMD:-}"
ALERT_FORMAT="${ORGAUTH_ALERT_FORMAT:-auto}"
ALERT_TIMEOUT="${ORGAUTH_ALERT_TIMEOUT:-5}"
ALERT_RETRY="${ORGAUTH_ALERT_RETRY:-300}"
EXPECTED_TABLES="${ORGAUTH_EXPECTED_TABLES:-57}"
CURL_BIN="${ORGAUTH_CURL:-curl}"
PSQL_BIN="${ORGAUTH_PSQL:-psql}"

FAILED=0
FAIL_DETAILS=""
FAIL_COUNT=0
ALERTED=0
LAST_ATTEMPT=0

usage() {
    cat <<'EOF'
用法: health-probe.sh [选项]
  --org-url URL           org /health 地址（默认 http://127.0.0.1:18081）
  --assign-url URL        assign /health 地址
  --authz-url URL         authz /health 地址
  --db-conn CONNINFO      libpq 连接串/URI；给定后忽略 --db-host/--db-port 等
  --db-host HOST          PostgreSQL 主机（默认 127.0.0.1）
  --db-port PORT          PostgreSQL 端口（默认 5432）
  --db-name NAME          数据库（默认 orgauth）
  --db-user USER          用户（默认 orgauth_app）
  --db-password PASS      密码（建议改用 DB_PASSWORD/PGPASSWORD 环境变量）
  --timeout SEC           HTTP/DB 超时秒数（默认 5）
  --verify                额外做表数快查（不跑 checks/verify.sql 全量）
  --expected-tables N     表数下限（默认 57）
  --quiet                 只在异常时输出，便于 cron
  --threshold N           连续失败几次告警（默认 2）
  --state-file PATH       连续失败状态文件
  --alert-webhook URL     告警 webhook
  --alert-cmd CMD         告警命令（消息在 ORGAUTH_ALERT_MESSAGE）
  --alert-format FMT      auto|text|wecom|dingtalk（默认 auto）
  -h, --help              显示帮助
EOF
}

log() { printf '[health] %s\n' "$*" >&2; }

need_arg() {
    if [ "$#" -lt 2 ]; then
        printf '缺少参数值: %s\n' "$1" >&2
        usage >&2
        exit 2
    fi
}

while [ "$#" -gt 0 ]; do
    case "$1" in
        --org-url)      need_arg "$@"; ORG_URL="$2"; shift 2 ;;
        --assign-url)   need_arg "$@"; ASSIGN_URL="$2"; shift 2 ;;
        --authz-url)    need_arg "$@"; AUTHZ_URL="$2"; shift 2 ;;
        --db-conn)      need_arg "$@"; DB_CONN="$2"; shift 2 ;;
        --db-host)      need_arg "$@"; DB_HOST="$2"; shift 2 ;;
        --db-port)      need_arg "$@"; DB_PORT="$2"; shift 2 ;;
        --db-name)      need_arg "$@"; DB_NAME="$2"; shift 2 ;;
        --db-user)      need_arg "$@"; DB_USER="$2"; shift 2 ;;
        --db-password)  need_arg "$@"; DB_PASSWORD="$2"; shift 2 ;;
        --timeout)      need_arg "$@"; TIMEOUT="$2"; shift 2 ;;
        --verify)       VERIFY=1; shift ;;
        --expected-tables) need_arg "$@"; EXPECTED_TABLES="$2"; shift 2 ;;
        --quiet|-q)     QUIET=1; shift ;;
        --threshold)    need_arg "$@"; THRESHOLD="$2"; shift 2 ;;
        --state-file)   need_arg "$@"; STATE_FILE="$2"; shift 2 ;;
        --alert-webhook) need_arg "$@"; ALERT_WEBHOOK="$2"; shift 2 ;;
        --alert-cmd)    need_arg "$@"; ALERT_CMD="$2"; shift 2 ;;
        --alert-format) need_arg "$@"; ALERT_FORMAT="$2"; shift 2 ;;
        -h|--help)      usage; exit 0 ;;
        *) printf '未知参数: %s\n' "$1" >&2; usage >&2; exit 2 ;;
    esac
done

for v in "$TIMEOUT" "$ALERT_TIMEOUT" "$ALERT_RETRY" "$THRESHOLD" "$EXPECTED_TABLES" "$DB_PORT"; do
    case "$v" in
        ''|*[!0-9]*) printf '参数必须是整数: %s\n' "$v" >&2; exit 2 ;;
    esac
done
if [ "$TIMEOUT" -lt 1 ] || [ "$ALERT_TIMEOUT" -lt 1 ] || [ "$ALERT_RETRY" -lt 0 ] \
   || [ "$THRESHOLD" -lt 1 ] || [ "$EXPECTED_TABLES" -lt 1 ]; then
    printf '超时/阈值/表数下限取值不合法\n' >&2
    exit 2
fi

TMP_DIR="$(mktemp -d 2>/dev/null)" || {
    printf '[FAIL] 无法创建临时目录\n' >&2
    exit 1
}
trap 'rm -rf "$TMP_DIR"' EXIT

record_pass() {
    [ "$QUIET" -eq 1 ] || printf '[PASS] %-8s %s\n' "$1" "$2"
}

record_fail() {
    FAILED=$((FAILED + 1))
    printf '[FAIL] %-8s %s\n' "$1" "$2"
    FAIL_DETAILS="${FAIL_DETAILS}${FAIL_DETAILS:+; }${1}: ${2}"
}

one_line() {
    printf '%s' "$1" | tr '\n\r\t' ' ' | head -c 200
}

# ---------------------------------------------------------------------------
# 1) 三个服务 /health
# ---------------------------------------------------------------------------
probe_http() {
    local name="$1" base="$2"
    local body="$TMP_DIR/$name.body" err="$TMP_DIR/$name.err"
    local code rc detail

    if ! command -v "$CURL_BIN" >/dev/null 2>&1; then
        record_fail "$name" "curl not found: $CURL_BIN"
        return
    fi

    code="$("$CURL_BIN" -sS --connect-timeout "$TIMEOUT" --max-time "$TIMEOUT" \
        -o "$body" -w '%{http_code}' "${base%/}/health" 2>"$err")"
    rc=$?
    if [ "$rc" -ne 0 ]; then
        detail="$(one_line "$(cat "$err" 2>/dev/null)")"
        record_fail "$name" "curl exit $rc: $detail"
        return
    fi
    if [ "$code" != "200" ]; then
        record_fail "$name" "HTTP $code: $(one_line "$(cat "$body" 2>/dev/null)")"
        return
    fi
    if ! grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' "$body"; then
        record_fail "$name" "HTTP 200 but status!=UP: $(one_line "$(cat "$body" 2>/dev/null)")"
        return
    fi
    if ! grep -Eq '"db"[[:space:]]*:[[:space:]]*"UP"' "$body"; then
        record_fail "$name" "HTTP 200 but db!=UP: $(one_line "$(cat "$body" 2>/dev/null)")"
        return
    fi
    record_pass "$name" "/health 200 status=UP db=UP"
}

# ---------------------------------------------------------------------------
# 2) PostgreSQL SELECT 1 / 可选 verify 表数快查
# ---------------------------------------------------------------------------
psql_query() {
    local sql="$1"
    local -a cmd=("$PSQL_BIN" -X -q -A -t -w)
    local -a envs=("PGCONNECT_TIMEOUT=$TIMEOUT" "PGOPTIONS=-c statement_timeout=$((TIMEOUT * 1000))")

    if [ -n "$DB_CONN" ]; then
        cmd+=(-d "$DB_CONN")
    else
        cmd+=(-h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME")
    fi
    cmd+=(-c "$sql")
    if [ -n "$DB_PASSWORD" ]; then
        envs+=("PGPASSWORD=$DB_PASSWORD")
    fi

    env "${envs[@]}" "${cmd[@]}" 2>&1
}

psql_available() {
    if [ -x "$PSQL_BIN" ]; then
        return 0
    fi
    command -v "$PSQL_BIN" >/dev/null 2>&1
}

probe_db() {
    local out rc one

    if ! psql_available; then
        record_fail "db" "psql not found: $PSQL_BIN（安装 postgresql-client 或设 ORGAUTH_PSQL）"
        return
    fi
    out="$(psql_query 'SELECT 1;')"
    rc=$?
    if [ "$rc" -ne 0 ]; then
        record_fail "db" "psql exit $rc: $(one_line "$out")"
        return
    fi
    one="$(printf '%s' "$out" | tr -d '[:space:]')"
    if [ "$one" = "1" ]; then
        record_pass "db" "SELECT 1 -> 1"
    else
        record_fail "db" "unexpected SELECT 1 result: $(one_line "$out")"
    fi
}

probe_verify() {
    local sql out rc count
    sql="SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int') AND c.relkind IN ('r','p') AND NOT c.relispartition AND NOT (n.nspname = 'orgauth_core' AND c.relname = 'schema_migration');"

    if ! psql_available; then
        record_fail "verify" "psql not found: $PSQL_BIN"
        return
    fi
    out="$(psql_query "$sql")"
    rc=$?
    if [ "$rc" -ne 0 ]; then
        record_fail "verify" "psql exit $rc: $(one_line "$out")"
        return
    fi
    count="$(printf '%s' "$out" | tr -d '[:space:]')"
    case "$count" in
        ''|*[!0-9]*)
            record_fail "verify" "non-numeric table count: $(one_line "$out")"
            ;;
        *)
            if [ "$count" -ge "$EXPECTED_TABLES" ]; then
                record_pass "verify" "tables=$count (>= $EXPECTED_TABLES)"
            else
                record_fail "verify" "tables=$count (< $EXPECTED_TABLES，迁移可能没跑全)"
            fi
            ;;
    esac
}

# ---------------------------------------------------------------------------
# 3) 连续失败状态（纯文本，便于无 jq 解析）
# ---------------------------------------------------------------------------
resolve_state_file() {
    if [ -n "$STATE_FILE" ]; then
        mkdir -p "$(dirname "$STATE_FILE")" 2>/dev/null || true
        return
    fi
    if [ -d /var/lib/orgauth ] && [ -w /var/lib/orgauth ]; then
        STATE_FILE="/var/lib/orgauth/health-probe.state"
    elif mkdir -p /var/lib/orgauth 2>/dev/null && [ -w /var/lib/orgauth ]; then
        STATE_FILE="/var/lib/orgauth/health-probe.state"
    else
        STATE_FILE="${HOME:-/tmp}/.orgauth/health-probe.state"
    fi
    mkdir -p "$(dirname "$STATE_FILE")" 2>/dev/null || true
}

read_state() {
    local v
    FAIL_COUNT=0
    ALERTED=0
    LAST_ATTEMPT=0
    [ -r "$STATE_FILE" ] || return 0

    v="$(sed -n 's/^failures=//p' "$STATE_FILE" 2>/dev/null | head -n 1)"
    case "$v" in ''|*[!0-9]*) ;; *) FAIL_COUNT="$v" ;; esac
    v="$(sed -n 's/^alerted=//p' "$STATE_FILE" 2>/dev/null | head -n 1)"
    case "$v" in 0|1) ALERTED="$v" ;; esac
    v="$(sed -n 's/^last_attempt=//p' "$STATE_FILE" 2>/dev/null | head -n 1)"
    case "$v" in ''|*[!0-9]*) ;; *) LAST_ATTEMPT="$v" ;; esac
}

save_state() {
    local tmp="${STATE_FILE}.tmp.$$"
    if {
        printf 'failures=%s\n' "$FAIL_COUNT"
        printf 'alerted=%s\n' "$ALERTED"
        printf 'last_attempt=%s\n' "$LAST_ATTEMPT"
    } >"$tmp" 2>/dev/null && mv -f "$tmp" "$STATE_FILE" 2>/dev/null; then
        return 0
    fi
    rm -f "$tmp" 2>/dev/null || true
    log "WARN 无法写状态文件: $STATE_FILE（告警阈值可能重复触发）"
}

# ---------------------------------------------------------------------------
# 4) 告警出口：webhook / 命令；失败只记日志
# ---------------------------------------------------------------------------
now_epoch() { date +%s 2>/dev/null || printf '0'; }

json_escape() {
    printf '%s' "$1" | sed -e 's/\\/\\\\/g' -e 's/"/\\"/g'
}

resolve_alert_format() {
    case "$ALERT_FORMAT" in
        text|generic) printf 'text' ;;
        wecom|dingtalk) printf '%s' "$ALERT_FORMAT" ;;
        ''|auto)
            case "$ALERT_WEBHOOK" in
                *qyapi.weixin.qq.com*|*wecom*) printf 'wecom' ;;
                *oapi.dingtalk.com*|*dingtalk*) printf 'dingtalk' ;;
                *) printf 'text' ;;
            esac
            ;;
        *) log "WARN 未知 alert-format: $ALERT_FORMAT，按 text 发送"; printf 'text' ;;
    esac
}

send_webhook() {
    local message="$1" fmt escaped payload file code rc err
    [ -n "$ALERT_WEBHOOK" ] || return 1
    if ! command -v "$CURL_BIN" >/dev/null 2>&1; then
        log "WARN webhook skipped: curl not found ($CURL_BIN)"
        return 1
    fi

    fmt="$(resolve_alert_format)"
    escaped="$(json_escape "$message")"
    if [ "$fmt" = "text" ]; then
        payload="{\"text\":\"$escaped\"}"
    else
        payload="{\"msgtype\":\"text\",\"text\":{\"content\":\"$escaped\"}}"
    fi

    file="$TMP_DIR/alert.json"
    err="$TMP_DIR/alert.err"
    printf '%s' "$payload" >"$file"
    code="$("$CURL_BIN" -sS --connect-timeout "$ALERT_TIMEOUT" --max-time "$ALERT_TIMEOUT" \
        -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' \
        --data-binary "@$file" "$ALERT_WEBHOOK" 2>"$err")"
    rc=$?
    if [ "$rc" -ne 0 ]; then
        log "WARN webhook curl exit $rc: $(one_line "$(cat "$err" 2>/dev/null)")"
        return 1
    fi
    case "$code" in
        2??) log "ALERT webhook HTTP $code"; return 0 ;;
        *)   log "WARN webhook HTTP $code: $(one_line "$(cat "$err" 2>/dev/null)")"; return 1 ;;
    esac
}

send_cmd() {
    local message="$1" subject="$2" out rc
    [ -n "$ALERT_CMD" ] || return 1

    if command -v timeout >/dev/null 2>&1; then
        out="$(ORGAUTH_ALERT_MESSAGE="$message" ORGAUTH_ALERT_SUBJECT="$subject" \
            timeout "$ALERT_TIMEOUT" sh -c "$ALERT_CMD" 2>&1)"
        rc=$?
    else
        out="$(ORGAUTH_ALERT_MESSAGE="$message" ORGAUTH_ALERT_SUBJECT="$subject" \
            sh -c "$ALERT_CMD" 2>&1)"
        rc=$?
    fi
    if [ "$rc" -eq 0 ]; then
        log "ALERT cmd OK"
        return 0
    fi
    log "WARN alert cmd exit $rc: $(one_line "$out")"
    return 1
}

dispatch_alert() {
    local detail host ts message subject attempted=0 ok=0

    detail="$FAIL_DETAILS"
    if [ "${#detail}" -gt 500 ]; then
        detail="${detail:0:500}..."
    fi
    host="$(hostname 2>/dev/null || printf 'unknown')"
    ts="$(date -u +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || printf 'unknown')"
    message="[OrgAuth告警] host=$host time=$ts 连续失败=$FAIL_COUNT(阈值=$THRESHOLD); $detail"
    subject="[OrgAuth] 健康探测连续失败 $FAIL_COUNT 次 @ $host"

    if [ -n "$ALERT_WEBHOOK" ]; then
        attempted=1
        send_webhook "$message" && ok=1
    fi
    if [ -n "$ALERT_CMD" ]; then
        attempted=1
        send_cmd "$message" "$subject" && ok=1
    fi

    if [ "$attempted" -eq 0 ]; then
        log "WARN 未配置告警出口（ORGAUTH_ALERT_WEBHOOK / ORGAUTH_ALERT_CMD），本次仅记录"
        ALERTED=1
        return 0
    fi
    LAST_ATTEMPT="$(now_epoch)"
    if [ "$ok" -eq 1 ]; then
        ALERTED=1
    else
        log "WARN 告警投递失败（failures=$FAIL_COUNT），${ALERT_RETRY}s 后重试"
    fi
}

# ---------------------------------------------------------------------------
# 5) 主流程：所有探测跑完再判定；告警永远不影响退出码
# ---------------------------------------------------------------------------
resolve_state_file

probe_http "org" "$ORG_URL"
probe_http "assign" "$ASSIGN_URL"
probe_http "authz" "$AUTHZ_URL"
probe_db
if [ "$VERIFY" -eq 1 ]; then
    probe_verify
fi

read_state
if [ "$FAILED" -eq 0 ]; then
    FAIL_COUNT=0
    ALERTED=0
    LAST_ATTEMPT=0
    save_state
    exit 0
fi

FAIL_COUNT=$((FAIL_COUNT + 1))
NOW="$(now_epoch)"
if [ "$FAIL_COUNT" -ge "$THRESHOLD" ] && [ "$ALERTED" -eq 0 ] \
   && [ $((NOW - LAST_ATTEMPT)) -ge "$ALERT_RETRY" ]; then
    dispatch_alert
fi
save_state

exit 1
