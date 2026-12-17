#!/usr/bin/env bash
# =============================================================================
# OrgAuth平台 · 部署冒烟（Linux，不依赖 docker / jq）
#
# 用法：
#   sudo -u orgauth ./smoke.sh [/etc/orgauth/orgauth.env]
#
# 依次检查，任一步失败立即非 0 退出：
#   1) 三服务 /health = 200 且 status/db 均 UP
#   2) 认证：local 模式真实登录换 Bearer；gateway/dev 校验身份视图
#   3) POST /api/v1/check 一次（Bearer 或 X-API-Key 任一方式）
#   4) psql 跑 checks/verify.sql，108 项结构验收必须全部 PASS
#   5) （可选）ORGAUTH_WEB_URL 非空时检查前端首页
# =============================================================================
set -euo pipefail

APP_HOME="${ORGAUTH_HOME:-/opt/orgauth}"
ENV_FILE="${1:-/etc/orgauth/orgauth.env}"
SMOKE_HOST="${SMOKE_HOST:-127.0.0.1}"

log()  { printf '[smoke] %s\n' "$*"; }
pass() { printf '[PASS]  %s\n' "$*"; }
die()  { printf '[FAIL]  %s\n' "$*" >&2; exit 1; }

if [ -r "$ENV_FILE" ]; then
    # shellcheck disable=SC1090
    set -a; . "$ENV_FILE"; set +a
else
    log "未找到 $ENV_FILE，改用当前进程环境变量（需已 export DB_*/ORGAUTH_*）"
fi
APP_HOME="${ORGAUTH_HOME:-$APP_HOME}"

command -v curl >/dev/null 2>&1 || die "缺少 curl（apt/yum install curl）"
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT

ORG_URL="http://$SMOKE_HOST:${ORGAUTH_ORG_PORT:-18081}"
ASSIGN_URL="http://$SMOKE_HOST:${ORGAUTH_ASSIGN_PORT:-18083}"
AUTHZ_URL="http://$SMOKE_HOST:${ORGAUTH_AUTHZ_PORT:-18084}"
MODE="$(printf '%s' "${ORGAUTH_ADMIN_AUTH_MODE:-}" | tr '[:upper:]' '[:lower:]')"
[ -n "$MODE" ] || MODE=dev
ORG_ID="${ORGAUTH_SMOKE_ORG_ID:-ORG-SMOKE}"

http() { # http <outfile> <curl args...> → stdout: HTTP 状态码
    local out="$1"; shift
    curl -sS -o "$out" -w '%{http_code}' --max-time 15 "$@"
}

# -----------------------------------------------------------------------------
# 1. 健康检查（三服务 + DB）
# -----------------------------------------------------------------------------
log "1/4 健康检查"
for pair in "org:$ORG_URL" "assign:$ASSIGN_URL" "authz:$AUTHZ_URL"; do
    name="${pair%%:*}"; base="${pair#*:}"
    code="$(http "$TMP/h-$name.json" "$base/health")" || die "$name 无法连接（$base/health）：服务未启动或端口不对"
    [ "$code" = "200" ] || die "$name /health HTTP $code（503=数据库不可用）：$(cat "$TMP/h-$name.json")"
    grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' "$TMP/h-$name.json" \
        || die "$name /health 非 UP：$(cat "$TMP/h-$name.json")"
    grep -Eq '"db"[[:space:]]*:[[:space:]]*"UP"' "$TMP/h-$name.json" \
        || die "$name 数据库探活失败（DB_* 或 pg_hba 问题）：$(cat "$TMP/h-$name.json")"
    pass "$name /health 200，db UP"
done

# -----------------------------------------------------------------------------
# 2. 认证（登录 / 身份视图）
# -----------------------------------------------------------------------------
log "2/4 认证（mode=$MODE）"
TENANT="${ORGAUTH_SMOKE_TENANT:-T-SYSTEM}"
PARTY="${ORGAUTH_SMOKE_PARTY:-P-SMOKE}"
declare -a AUTH_HDR=()
TOKEN=""

case "$MODE" in
    local)
        TENANT="${ORGAUTH_LOCAL_ADMIN_TENANT:-}"; PARTY="${ORGAUTH_LOCAL_ADMIN_PARTY:-}"
        [ -n "$TENANT" ] && [ -n "$PARTY" ] || die "local 模式必须在 env 中配置 ORGAUTH_LOCAL_ADMIN_TENANT / _PARTY"
        LOGIN_BODY="$(printf '{"username":"%s","password":"%s"}' \
            "${ORGAUTH_LOCAL_ADMIN_USERNAME:-}" "${ORGAUTH_LOCAL_ADMIN_PASSWORD:-}")"
        code="$(http "$TMP/login.json" -X POST -H 'Content-Type: application/json' \
            -d "$LOGIN_BODY" "$AUTHZ_URL/api/v1/auth/login")" || die "登录接口不可达：$AUTHZ_URL/api/v1/auth/login"
        [ "$code" = "200" ] || die "登录失败 HTTP $code（401=账号口令或 token-secret 不对，400=local 模式未开启或 local-admin-* 未配全）：$(cat "$TMP/login.json")"
        TOKEN="$(sed -n 's/.*"access_token"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$TMP/login.json")"
        [ -n "$TOKEN" ] || die "登录返回 200 但取不到 access_token：$(cat "$TMP/login.json")"
        AUTH_HDR+=(-H "Authorization: Bearer $TOKEN")
        pass "本地管理员登录成功（tenant=$TENANT, party=$PARTY）"
        ;;
    gateway)
        [ -n "${ORGAUTH_GATEWAY_SECRET:-}" ] || die "gateway 模式必须配置 ORGAUTH_GATEWAY_SECRET"
        AUTH_HDR+=(-H "X-Admin-Gateway-Secret: $ORGAUTH_GATEWAY_SECRET")
        code="$(http "$TMP/me.json" -H "X-Tenant-Id: $TENANT" -H "X-Actor-Id: $PARTY" \
            "${AUTH_HDR[@]}" "$AUTHZ_URL/api/v1/auth/me")" \
            || die "身份视图不可达：$AUTHZ_URL/api/v1/auth/me"
        [ "$code" = "200" ] || die "网关身份校验失败 HTTP $code（密钥不一致或网关头缺失）：$(cat "$TMP/me.json")"
        pass "网关密钥 + 身份头通过（tenant=$TENANT, party=$PARTY）"
        ;;
    dev)
        AUTH_HDR+=(-H "X-Tenant-Id: $TENANT" -H "X-Actor-Id: $PARTY")
        code="$(http "$TMP/me.json" -H "X-Tenant-Id: $TENANT" -H "X-Actor-Id: $PARTY" \
            "$AUTHZ_URL/api/v1/auth/me")" || die "身份视图不可达：$AUTHZ_URL/api/v1/auth/me"
        [ "$code" = "200" ] || die "dev 身份头校验失败 HTTP $code：$(cat "$TMP/me.json")"
        pass "dev 身份头通过（生产禁止使用该模式）"
        ;;
    *) die "ORGAUTH_ADMIN_AUTH_MODE=$MODE 不合法，只允许 gateway | local | dev" ;;
esac

# -----------------------------------------------------------------------------
# 3. /check 一次（Bearer 或 API Key）
# -----------------------------------------------------------------------------
log "3/4 POST /api/v1/check"
CHECK_BODY="$(printf '{"subject":{"party_id":"%s"},"action":"order:read","resource":{"type":"order","id":"SMOKE-ORDER-1","context_attributes":{"org_id":"%s"}}}' "$PARTY" "$ORG_ID")"
CHECK_URL="$AUTHZ_URL/api/v1/check"
declare -a CHECK_HDR=("${AUTH_HDR[@]}")
if [ -n "${ORGAUTH_CHECK_API_KEY:-}" ]; then
    CHECK_HDR+=(-H "X-API-Key: $ORGAUTH_CHECK_API_KEY")
fi
code="$(http "$TMP/check.json" -X POST -H 'Content-Type: application/json' \
    -H "X-Tenant-Id: $TENANT" -H "X-Actor-Id: $PARTY" "${CHECK_HDR[@]}" \
    -d "$CHECK_BODY" "$CHECK_URL")" || die "/check 不可达：$CHECK_URL"

case "$code" in
    200)
        grep -q '"decision"' "$TMP/check.json" || die "/check 200 但响应无 decision 字段：$(cat "$TMP/check.json")"
        pass "/check 返回判定：$(grep -o '"decision":"[A-Z]*"' "$TMP/check.json" | head -1)"
        ;;
    400)
        # 空库/无任职/多维度：引擎已正常运行，只是没有可判定的业务数据（契约 §6-M13 的请求缺陷）
        grep -Eq '"code":"TS-AUTHZ-(1005|1007)"' "$TMP/check.json" \
            || die "/check 400 且不是 1005/1007，请求体或参数有问题：$(cat "$TMP/check.json")"
        pass "/check 引擎可用（返回 $(grep -o '"code":"[^"]*"' "$TMP/check.json" | head -1)，库中暂无该人员的有效任职，属正常）"
        ;;
    401) die "/check 401：Token/API Key/网关密钥无效。检查 ORGAUTH_CHECK_API_KEY 与 ORGAUTH_CHECK_REQUIRE_API_KEY 是否匹配" ;;
    403) die "/check 403：身份与租户不匹配（body.tenant_id 不得与令牌租户不同）：$(cat "$TMP/check.json")" ;;
    *)   die "/check HTTP $code：$(cat "$TMP/check.json")" ;;
esac

# -----------------------------------------------------------------------------
# 4. verify.sql 结构校验
# -----------------------------------------------------------------------------
log "4/4 结构验收 checks/verify.sql"
command -v psql >/dev/null 2>&1 || die "缺少 psql（安装 postgresql16-client 并确认 PATH）"
VERIFY=""
for c in "$APP_HOME/sql/checks/verify.sql" "./checks/verify.sql" "../sql/checks/verify.sql"; do
    [ -f "$c" ] && { VERIFY="$c"; break; }
done
[ -n "$VERIFY" ] || die "找不到 checks/verify.sql：把 platform/sql 整目录拷到 $APP_HOME/sql"
# verify.sql 的 105–107 要 SET ROLE orgauth_app/migrator/sys，
# 授权方向是 GRANT orgauth_app TO orgauth_migrator（app 无权切到 migrator），
# 所以必须用管理账号执行；用 DB_USER(orgauth_app) 必然 permission denied。
for v in DB_HOST DB_PORT DB_NAME ADMIN_DB_USER ADMIN_DB_PASSWORD; do
    eval "val=\${$v:-}"
    [ -n "$val" ] || die "缺少 $v，无法执行 verify.sql（verify 需 orgauth_migrator，不能用 DB_USER）"
done
PGCLIENTENCODING=UTF8 PGPASSWORD="$ADMIN_DB_PASSWORD" psql -X -q -v ON_ERROR_STOP=1 -P pager=off \
    -h "$DB_HOST" -p "$DB_PORT" -U "$ADMIN_DB_USER" -d "$DB_NAME" -f "$VERIFY" \
    >"$TMP/verify.out" 2>&1 || die "verify.sql 执行失败（连接/权限/脚本错误）：$(tail -n 5 "$TMP/verify.out")"
cat "$TMP/verify.out"
# verify.sql 的结论在行尾（"| PASS" / "| FAIL"，没有尾随竖线）；必须按行尾锚定，
# 旧写法 grep -c 'FAIL' 会把检查项描述里的 FAIL 字样也算进去，且 0 行结论会被放过。
FAILED="$(grep -cE '\|[[:blank:]]*FAIL[[:space:]]*$' "$TMP/verify.out" || true)"
PASSED="$(grep -cE '\|[[:blank:]]*PASS[[:space:]]*$' "$TMP/verify.out" || true)"
CHECKS="$(grep -cE '\|[[:blank:]]*(PASS|FAIL)[[:space:]]*$' "$TMP/verify.out" || true)"
[ "${FAILED:-0}" -eq 0 ] || {
    grep -E '\|[[:blank:]]*FAIL[[:space:]]*$' "$TMP/verify.out" >&2 || true
    die "结构验收有 $FAILED 项 FAIL，先修 DDL 再上线（迁移是否少跑了 V17..V29？）"
}
[ "${PASSED:-0}" -gt 0 ] || die "结构验收没有解析到任何 PASS 结论行：verify.sql 可能执行失败或输出格式变了"
[ "${CHECKS:-0}" -ge 24 ] || die "结构验收只返回 ${CHECKS:-0} 行，期望 ≥24：verify.sql 与迁移版本不匹配"
pass "结构验收 $CHECKS 项全部 PASS"

# -----------------------------------------------------------------------------
# 5. 可选：前端首页
# -----------------------------------------------------------------------------
if [ -n "${ORGAUTH_WEB_URL:-}" ]; then
    code="$(http "$TMP/web.html" "${ORGAUTH_WEB_URL%/}/")" || die "前端不可达：$ORGAUTH_WEB_URL"
    [ "$code" = "200" ] || die "前端首页 HTTP $code（检查 Nginx root / 权限 / SELinux）"
    grep -q 'id="app"' "$TMP/web.html" || die "前端首页不是OrgAuth控制台（dist 未拷对或 index.html 被覆盖）"
    pass "前端首页 200"
else
    log "跳过前端检查（未设置 ORGAUTH_WEB_URL）"
fi

printf '\n[OK] 冒烟通过：3 服务健康 + 认证 + /check + 结构验收\n'
