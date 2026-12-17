#!/usr/bin/env bash
# =============================================================================
# OrgAuth · Linux 部署一键验证
#
# 用法（root 或 orgauth 用户均可，建议 root）：
#   bash verify-linux.sh
#
# 退出码：0 = 无 FAIL（WARN 不阻塞）；1 = 至少一项 FAIL。
#
# 设计原则：
#   · 只读为主：唯一写请求是 ④ 停用岗位，且会先 GET /impact 确认"在岗人数>0"，
#     由业务守卫返回 409，不会真正落库；生产库无演示数据时自动跳过（WARN）。
#   · 不依赖 jq：JSON 字段用 sed/grep 提取。
#   · 前端/授权/许可都走 nginx 入口，顺带验证反向代理前缀；/health 走直连端口。
#
# 可改参数（也可写在 /etc/orgauth/orgauth.env 里，脚本会自动加载）：
#   DB_*（运行期账号，验服务连库）、ADMIN_DB_USER/ADMIN_DB_PASSWORD（只读管理连接，
#   查迁移台账与演示数据规模）、JAVA_BIN、PSQL、ORGAUTH_*。
# =============================================================================
set -uo pipefail

ORGAUTH_HOME="${ORGAUTH_HOME:-/opt/orgauth}"
ENV_FILE="${ORGAUTH_ENV_FILE:-/etc/orgauth/orgauth.env}"

# 先加载部署 env（DB_*、ORGAUTH_LOCAL_ADMIN_*、ORGAUTH_*_PORT 都在这里）
if [ -r "$ENV_FILE" ]; then
    set -a
    # shellcheck disable=SC1090
    . "$ENV_FILE"
    set +a
fi

ORGAUTH_HOME="${ORGAUTH_HOME:-/opt/orgauth}"
WEB_ROOT="${ORGAUTH_WEB_ROOT:-$ORGAUTH_HOME/web}"
BASE="${ORGAUTH_BASE_URL:-http://127.0.0.1}"
BASE="${BASE%/}"
ORG_PORT="${ORGAUTH_ORG_PORT:-18081}"
ASSIGN_PORT="${ORGAUTH_ASSIGN_PORT:-18083}"
AUTHZ_PORT="${ORGAUTH_AUTHZ_PORT:-18084}"

ADMIN_USER="${ORGAUTH_ADMIN_USER:-${ORGAUTH_LOCAL_ADMIN_USERNAME:-admin}}"
ADMIN_PASSWORD="${ORGAUTH_ADMIN_PASSWORD:-${ORGAUTH_LOCAL_ADMIN_PASSWORD:-}}"
TENANT="${ORGAUTH_TENANT:-${ORGAUTH_LOCAL_ADMIN_TENANT:-T-DEMO}}"
# 业务表是 FORCE RLS（表 owner orgauth_migrator 也受限），管理连接查演示数据时必须带租户上下文。
TENANT_GUC="-c app.current_tenant=${TENANT}"

DB_HOST="${DB_HOST:-127.0.0.1}"
DB_PORT="${DB_PORT:-5432}"
DB_NAME="${DB_NAME:-orgauth}"
DB_USER="${DB_USER:-postgres}"
DB_PASSWORD="${DB_PASSWORD:-}"

# 管理/只读连接：迁移台账、演示数据规模等“全库状态”不能用运行期账号查。
#   · V34 明确 REVOKE 了 orgauth_app 对 orgauth_core.schema_migration 的权限；
#   · orgauth_app 在 RLS 下未设 app.current_tenant 时看业务表就是 0 行。
# 默认用迁移角色（orgauth_migrator）；口令没写时依次走 .pgpass / peer / trust。
# 业务表是 FORCE RLS（owner 也受限），所以查演示数据时额外通过 PGOPTIONS 设置
# app.current_tenant=<TENANT>，否则管理连接同样会看到 0 行。
ADMIN_DB_USER="${ADMIN_DB_USER:-orgauth_migrator}"
ADMIN_DB_PASSWORD="${ADMIN_DB_PASSWORD:-}"

# 演示数据/授权样本（与 platform/sql/demo/demo-seed.sql 一致）
DEMO_ORG_CODE_A="${DEMO_ORG_CODE_A:-OC-PLANTA}"
DEMO_ORG_CODE_B="${DEMO_ORG_CODE_B:-OC-PLANTB}"
DEMO_POSITION_CODE="${DEMO_POSITION_CODE:-POS-PLANTA-MANAGER}"
ZW_PARTY="${ZW_PARTY:-P-ZHANGWEI}"
ZW_ASSIGNMENT="${ZW_ASSIGNMENT:-ASG-ZW-PLANTA-MANAGER}"
DK_PARTY="${DK_PARTY:-P-DENGKE}"

EXPECT_ORG=30
EXPECT_POSITION=8
EXPECT_PERSON=14
EXPECT_MIGRATION="V36"

PASS=0
FAIL=0
WARN=0
FAIL_HINTS=""
DB_OK=0

say()  { printf '\n\033[1;36m== %s\033[0m\n' "$*"; }
pass() { PASS=$((PASS + 1)); printf '  [PASS] %s\n' "$*"; }
warn() { WARN=$((WARN + 1)); printf '  [WARN] %s\n' "$*"; }
fail() { # fail <检查项> [建议]
    FAIL=$((FAIL + 1))
    printf '  [FAIL] %s\n' "$1"
    if [ $# -ge 2 ] && [ -n "$2" ]; then
        printf '         建议：%s\n' "$2"
        FAIL_HINTS="${FAIL_HINTS}  - ${1}：${2}
"
    fi
}

need_cmd() {
    command -v "$1" >/dev/null 2>&1
}

# ---- 解释器/客户端路径（非登录 shell 的 PATH 常常缺 sbin / pgsql）----------
# java 探测顺序（现场 JDK 常装在 /opt/jdk17，不在 PATH）：
#   1) JAVA_BIN 显式指定（命令名或绝对路径）
#   2) JAVA_HOME/bin/java
#   3) command -v java（PATH）
#   4) 常见安装路径 /opt/jdk*/bin/java、/usr/lib/jvm/*/bin/java（以及旧包的 /opt/jre*）
java_usable() {
    [ -n "${1:-}" ] || return 1
    [ -x "$1" ] 2>/dev/null || need_cmd "$1"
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
# 给日志/汇总用：JAVA_BIN 是命令名时解析成真实路径
JAVA_PATH="$JAVA_BIN"
case "$JAVA_PATH" in
    */*) ;;
    *) [ -n "$JAVA_PATH" ] && JAVA_PATH="$(command -v "$JAVA_PATH" 2>/dev/null || printf '%s' "$JAVA_PATH")" ;;
esac

NGINX_BIN="${NGINX_BIN:-nginx}"
if ! need_cmd "$NGINX_BIN" && [ -x /usr/sbin/nginx ]; then
    NGINX_BIN=/usr/sbin/nginx
fi

# psql 13/14/16 都可能出现在 /usr/pgsql-<major>/bin，按版本从高到低找。
if [ -n "${PSQL:-}" ]; then
    :
elif need_cmd psql; then
    PSQL="psql"
else
    PSQL=""
    for cand in /usr/pgsql-16/bin/psql /usr/pgsql-15/bin/psql /usr/pgsql-14/bin/psql /usr/pgsql-13/bin/psql /usr/bin/psql; do
        if [ -x "$cand" ]; then
            PSQL="$cand"
            break
        fi
    done
    [ -n "$PSQL" ] || PSQL="psql"
fi

TMP="$(mktemp -d 2>/dev/null || mktemp -d -t orgauth-verify)"
trap 'rm -rf "$TMP"' EXIT

# -----------------------------------------------------------------------------
# 小工具
# -----------------------------------------------------------------------------
http_code() { # http_code <outfile> <url> [curl args...]
    local out="$1" url="$2" code
    shift 2
    code="$(curl -sS -o "$out" -w '%{http_code}' --max-time 15 "$@" "$url" 2>/dev/null)" || code="000"
    [ -n "$code" ] || code="000"
    printf '%s' "$code" | cut -c1-3
}

json_str() { # json_str <file> <snake_case_key>
    sed -n 's/.*"'"$2"'"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$1" 2>/dev/null | head -1
}

json_num() { # json_num <file> <snake_case_key>
    sed -n 's/.*"'"$2"'"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$1" 2>/dev/null | head -1
}

json_escape() {
    printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'
}

# psql_query <user> <password> <sql> [PGOPTIONS]
#   结果放 PSQL_OUT（首行）；退出码放 PSQL_RC；首行错误放 PSQL_ERR。
#   不用命令替换调用本函数，否则全局变量会被子 shell 吃掉。
psql_query() {
    local user="$1" pass="$2" sql="$3" guc="${4:-}" out rc
    out="$(PGPASSWORD="$pass" PGOPTIONS="$guc" "$PSQL" -h "$DB_HOST" -p "$DB_PORT" -U "$user" -d "$DB_NAME" \
        -X -q -tA -w -v ON_ERROR_STOP=1 -c "$sql" 2>"$TMP/psql.err")"
    rc=$?
    PSQL_RC="$rc"
    PSQL_ERR="$(head -1 "$TMP/psql.err" 2>/dev/null | tr -d '\r')"
    PSQL_OUT="$(printf '%s' "$out" | tr -d '\r' | sed '/^[[:space:]]*$/d' | head -1)"
}

# -----------------------------------------------------------------------------
# 1. 前置：java / psql / nginx
# -----------------------------------------------------------------------------
say "1/8 前置检查"

if [ -n "$JAVA_BIN" ] && java_usable "$JAVA_BIN"; then
    JVER="$("$JAVA_BIN" -version 2>&1 | awk -F'"' '/version/ {print $2; exit}')"
    JMAJOR="${JVER%%.*}"
    [ "$JMAJOR" = "1" ] && JMAJOR="$(printf '%s' "$JVER" | cut -d. -f2)"
    if [ -n "$JMAJOR" ] && [ "$JMAJOR" -ge 17 ] 2>/dev/null; then
        pass "java ${JVER:-?}（要求 17+；实际路径 ${JAVA_PATH:-$JAVA_BIN}）"
    else
        fail "java 版本 ${JVER:-未知}，要求 17+（实际路径 ${JAVA_PATH:-$JAVA_BIN}）" "安装 JDK/JRE 17（yum install java-17-openjdk-headless），或把 JAVA_BIN 指到 17 的可执行文件"
    fi
else
    fail "找不到 java" "按顺序设置 JAVA_BIN=/opt/jdk17/bin/java 或 JAVA_HOME=/opt/jdk17；脚本也会自动找 /usr/lib/jvm/*/bin/java"
fi

if need_cmd "$PSQL"; then
    psql_query "$DB_USER" "$DB_PASSWORD" 'select 1'
    if [ "$PSQL_RC" = "0" ] && [ "$PSQL_OUT" = "1" ]; then
        DB_OK=1
        pass "psql 可连接 ${DB_HOST}:${DB_PORT}/${DB_NAME}（user=${DB_USER}）"
    else
        fail "psql 连接失败" "检查 DB_HOST/DB_PORT/DB_NAME/DB_USER/DB_PASSWORD、PostgreSQL 是否启动、pg_hba 是否放行（psql 报错：${PSQL_ERR:-未知}）"
    fi
else
    fail "找不到 psql（${PSQL}）" "安装 postgresql 客户端，或设置 PSQL=/usr/pgsql-16/bin/psql（13/14 同理）"
fi

# 管理连接探测：连不上只影响后续“全局状态”检查，按 WARN 处理，不给 FAIL。
ADMIN_OK=0
ADMIN_ERR=""
ADMIN_PASS="$ADMIN_DB_PASSWORD"
if [ -z "$ADMIN_PASS" ] && [ "$ADMIN_DB_USER" = "$DB_USER" ]; then
    ADMIN_PASS="$DB_PASSWORD"
fi
if [ "$DB_OK" = "1" ]; then
    psql_query "$ADMIN_DB_USER" "$ADMIN_PASS" 'select 1'
    if [ "$PSQL_RC" = "0" ] && [ "$PSQL_OUT" = "1" ]; then
        ADMIN_OK=1
    else
        ADMIN_ERR="${PSQL_ERR:-连接失败}"
    fi
fi

if need_cmd "$NGINX_BIN"; then
    if "$NGINX_BIN" -t >"$TMP/nginx-t.log" 2>&1; then
        pass "nginx -t 语法通过"
    else
        fail "nginx -t 失败" "看 $(printf '%s' "$TMP/nginx-t.log") 或 /var/log/nginx/error.log；最常见是 conf.d/orgauth.conf 未放对/upstream 端口错"
    fi
else
    fail "找不到 nginx" "安装 nginx；前端必须由 nginx 托管，否则 http://127.0.0.1/ 无入口"
fi

# -----------------------------------------------------------------------------
# 2. 迁移台账：必须到 V36（V36 补齐 orgauth_app 授权；全局状态，必须用管理连接；app 看不到是设计如此）
# -----------------------------------------------------------------------------
say "2/8 数据库迁移台账"
if [ "$DB_OK" != "1" ]; then
    fail "无法查询迁移台账（数据库不可连）" "先修复上面的 psql 连接失败"
elif [ "$ADMIN_OK" = "1" ]; then
    printf '  [INFO] 已用管理连接查询：%s@%s:%s/%s（台账/演示数据绕开 RLS 与 V34 最小授权）\n' \
        "$ADMIN_DB_USER" "$DB_HOST" "$DB_PORT" "$DB_NAME"
    psql_query "$ADMIN_DB_USER" "$ADMIN_PASS" \
        "select count(*) from orgauth_core.schema_migration where version = '${EXPECT_MIGRATION}'"
    V35="$PSQL_OUT"; V35_RC="$PSQL_RC"
    psql_query "$ADMIN_DB_USER" "$ADMIN_PASS" \
        "select coalesce(max(nullif(regexp_replace(version, '[^0-9]', '', 'g'), '')::int), 0) from orgauth_core.schema_migration"
    MAXV="$PSQL_OUT"
    if [ "$V35_RC" = "0" ] && [ "$V35" = "1" ] && [ -n "$MAXV" ] && [ "$MAXV" -ge 36 ] 2>/dev/null; then
        pass "迁移台账已到 ${EXPECT_MIGRATION}（max=V${MAXV}；已用管理连接查询）"
    elif [ "$V35_RC" != "0" ]; then
        fail "迁移台账查询失败（管理连接 ${ADMIN_DB_USER}：${PSQL_ERR:-未知}）" "确认已执行 ${ORGAUTH_HOME}/sql/run-all.sh 建出 orgauth_core.schema_migration；不要手工只跑 V36"
    else
        fail "迁移台账未到 ${EXPECT_MIGRATION}（V36 行=${V35:-0}, max=V${MAXV:-0}；管理连接可读，说明确实落后）" "执行 bash ${ORGAUTH_HOME}/sql/run-all.sh --host ${DB_HOST} --port ${DB_PORT} --db ${DB_NAME} --user ${ADMIN_DB_USER} --password '<口令>'；不要手工只跑 V36（不写台账）"
    fi
else
    # 管理连接不可用：先判断 app 到底“看不见”还是“看得到但确实落后”。
    psql_query "$DB_USER" "$DB_PASSWORD" \
        "select has_table_privilege(current_user, 'orgauth_core.schema_migration', 'SELECT')"
    APP_CAN_READ="$PSQL_OUT"; APP_READ_RC="$PSQL_RC"
    if [ "$APP_READ_RC" = "0" ] && [ "$APP_CAN_READ" = "t" ]; then
        psql_query "$DB_USER" "$DB_PASSWORD" \
            "select count(*) from orgauth_core.schema_migration where version = '${EXPECT_MIGRATION}'"
        V35="$PSQL_OUT"; V35_RC="$PSQL_RC"
        psql_query "$DB_USER" "$DB_PASSWORD" \
            "select coalesce(max(nullif(regexp_replace(version, '[^0-9]', '', 'g'), '')::int), 0) from orgauth_core.schema_migration"
        MAXV="$PSQL_OUT"
        if [ "$V35_RC" = "0" ] && [ "$V35" = "1" ] && [ -n "$MAXV" ] && [ "$MAXV" -ge 36 ] 2>/dev/null; then
            pass "迁移台账已到 ${EXPECT_MIGRATION}（max=V${MAXV}；应用连接可读，未配置管理连接）"
        else
            fail "迁移台账未到 ${EXPECT_MIGRATION}（V36 行=${V35:-0}, max=V${MAXV:-0}；应用连接可读，说明确实落后）" "执行 run-all.sh 补迁移；不要手工只跑 V36（不写台账）"
        fi
    else
        warn "无法确认迁移台账：应用连接 ${DB_USER} 看不到 orgauth_core.schema_migration（V34 规定 app 不可见，报错：${PSQL_ERR:-permission denied}），管理连接 ${ADMIN_DB_USER} 也不可用（${ADMIN_ERR:-连接失败}）。已降级 WARN，不是 FAIL；在 env 配 ADMIN_DB_USER/ADMIN_DB_PASSWORD（或 .pgpass）后可确认版本。"
    fi
fi

# -----------------------------------------------------------------------------
# 3. 演示数据计数（生产库没有演示数据是正常的 → WARN）
# -----------------------------------------------------------------------------
say "3/8 演示数据（缺失只 WARN）"
demo_count() { # demo_count <label> <sql> <expected>
    local label="$1" sql="$2" expected="$3" actual rc
    if [ "$ADMIN_OK" = "1" ]; then
        psql_query "$ADMIN_DB_USER" "$ADMIN_PASS" "$sql" "$TENANT_GUC"
        actual="$PSQL_OUT"; rc="$PSQL_RC"
        if [ "$rc" != "0" ]; then
            warn "${label} 查询失败（管理连接：${PSQL_ERR:-未知}）"
        elif [ "$actual" = "$expected" ]; then
            pass "${label} ${actual}（期望 ${expected}；已用管理连接查询）"
        elif [ -z "$actual" ] || [ "$actual" = "0" ]; then
            warn "${label} ${actual:-0}（期望 ${expected}；已用管理连接确认确实为 0，不是 RLS 看不见；演示库请执行 sql/demo/demo-seed.sql）"
        else
            warn "${label} ${actual}（期望 ${expected}；管理连接计数，演示库可重跑 sql/demo/demo-seed.sql）"
        fi
    else
        psql_query "$DB_USER" "$DB_PASSWORD" "$sql"
        actual="$PSQL_OUT"; rc="$PSQL_RC"
        if [ "$rc" != "0" ]; then
            warn "${label} 无法确认（应用连接看不到：${PSQL_ERR:-查询失败}；管理连接 ${ADMIN_DB_USER} 不可用）—— 无法区分「真没有」与「看不见」，按 WARN 处理"
        else
            warn "${label} 应用连接计数 ${actual:-0}（期望 ${expected}）；RLS 下未设租户上下文时 0 行 ≠ 真没有，请用 ADMIN_DB_USER 复核"
        fi
    fi
}
demo_count "组织数" "select count(*) from orgauth_org.org_unit where tenant_id = '${TENANT}' and transaction_to = 'infinity'" "$EXPECT_ORG"
demo_count "岗位数" "select count(*) from orgauth_org.position where tenant_id = '${TENANT}' and transaction_to = 'infinity'" "$EXPECT_POSITION"
demo_count "人员数" "select count(*) from orgauth_core.party where tenant_id = '${TENANT}' and party_type = 'PERSON'" "$EXPECT_PERSON"

# -----------------------------------------------------------------------------
# 4. 三服务 /health
# -----------------------------------------------------------------------------
say "4/8 后端服务健康"
health_check() { # health_check <name> <port>
    local name="$1" port="$2" code
    code="$(http_code "$TMP/health-$name.json" "http://127.0.0.1:${port}/health")"
    if [ "$code" = "200" ] && grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' "$TMP/health-$name.json"; then
        pass "${name} :${port}/health 200 且 status=UP"
    else
        fail "${name} :${port}/health 异常（HTTP ${code}）" "systemctl status orgauth-${name}；tail -50 ${ORGAUTH_HOME}/logs/orgauth-${name}.log；503 多半是数据库不可用"
    fi
}
health_check org "$ORG_PORT"
health_check assign "$ASSIGN_PORT"
health_check authz "$AUTHZ_PORT"

# -----------------------------------------------------------------------------
# 5. 前端：首页 + 至少一个 /assets/*.js
# -----------------------------------------------------------------------------
say "5/8 前端静态资源（经 nginx）"
INDEX_CODE="$(http_code "$TMP/index.html" "${BASE}/")"
if [ "$INDEX_CODE" = "200" ] && grep -q '<div id="app"' "$TMP/index.html"; then
    pass "GET ${BASE}/ → 200 且含 <div id=\"app\""
else
    fail "GET ${BASE}/ 异常（HTTP ${INDEX_CODE}，或缺 <div id=\"app\"）" "确认 root ${WEB_ROOT} 下有 index.html；nginx -t 后 systemctl reload nginx；看 /var/log/nginx/orgauth.error.log"
fi

ASSET_PATH="$(grep -oE '/assets/[A-Za-z0-9._-]+\.js' "$TMP/index.html" 2>/dev/null | head -1)"
if [ -z "$ASSET_PATH" ] && [ -d "$WEB_ROOT/assets" ]; then
    ASSET_FILE="$(find "$WEB_ROOT/assets" -maxdepth 1 -type f -name '*.js' 2>/dev/null | head -1)"
    [ -n "$ASSET_FILE" ] && ASSET_PATH="/assets/$(basename "$ASSET_FILE")"
fi
if [ -n "$ASSET_PATH" ]; then
    ASSET_CODE="$(http_code "$TMP/asset.js" "${BASE}${ASSET_PATH}")"
    if [ "$ASSET_CODE" = "200" ]; then
        pass "GET ${ASSET_PATH} → 200"
    else
        fail "GET ${ASSET_PATH} → HTTP ${ASSET_CODE}" "确认 nginx root 指向 ${WEB_ROOT}，且 assets 目录权限对 nginx 用户可读"
    fi
else
    fail "首页中找不到 /assets/*.js，且 ${WEB_ROOT}/assets 下无 js" "前端包不完整：把发布包的 web/ 整体放到 ${WEB_ROOT}"
fi

# -----------------------------------------------------------------------------
# 6. 登录（后续授权判定用 admin Bearer Token）
# -----------------------------------------------------------------------------
say "6/8 管理员登录"
TOKEN=""
LOGIN_CODE="000"
if [ -n "$ADMIN_PASSWORD" ]; then
    LOGIN_BODY="$(printf '{"username":"%s","password":"%s"}' "$(json_escape "$ADMIN_USER")" "$(json_escape "$ADMIN_PASSWORD")")"
    LOGIN_CODE="$(http_code "$TMP/login.json" "${BASE}/api/v1/auth/login" \
        -X POST -H 'Content-Type: application/json' --data-binary "$LOGIN_BODY")"
    TOKEN="$(json_str "$TMP/login.json" access_token)"
    if [ "$LOGIN_CODE" = "200" ] && [ -n "$TOKEN" ]; then
        pass "admin 登录成功（tenant=${TENANT}）"
    else
        fail "admin 登录失败（HTTP ${LOGIN_CODE}）" "检查 ORGAUTH_ADMIN_AUTH_MODE=local、ORGAUTH_LOCAL_ADMIN_USERNAME/PASSWORD 与 ORGAUTH_ADMIN_TOKEN_SECRET 三服务一致；401 多为口令/密钥不一致"
    fi
else
    fail "未提供管理员口令" "在 ${ENV_FILE} 配置 ORGAUTH_LOCAL_ADMIN_PASSWORD，或 export ORGAUTH_ADMIN_PASSWORD=..."
fi

AUTH_HDR=(-H "X-Tenant-Id: ${TENANT}")
[ -n "$TOKEN" ] && AUTH_HDR+=(-H "Authorization: Bearer ${TOKEN}")

# 组织/岗位 ID 从库里取（不写死演示库主键）；优先管理连接（app 在 RLS 下取不到），
# 取不到再退回 demo 固定值。
global_lookup() { # global_lookup <sql>
    if [ "$ADMIN_OK" = "1" ]; then
        psql_query "$ADMIN_DB_USER" "$ADMIN_PASS" "$1" "$TENANT_GUC"
    else
        psql_query "$DB_USER" "$DB_PASSWORD" "$1"
    fi
}
if [ "$DB_OK" = "1" ]; then
    global_lookup "select org_unit_id from orgauth_org.org_unit where tenant_id = '${TENANT}' and org_code = '${DEMO_ORG_CODE_A}' and transaction_to = 'infinity' limit 1"
    ORG_A="$PSQL_OUT"
    global_lookup "select org_unit_id from orgauth_org.org_unit where tenant_id = '${TENANT}' and org_code = '${DEMO_ORG_CODE_B}' and transaction_to = 'infinity' limit 1"
    ORG_B="$PSQL_OUT"
    global_lookup "select position_id from orgauth_org.position where tenant_id = '${TENANT}' and position_code = '${DEMO_POSITION_CODE}' and transaction_to = 'infinity' limit 1"
    POS_ID="$PSQL_OUT"
else
    ORG_A=""; ORG_B=""; POS_ID=""
fi
[ -n "$ORG_A" ] || ORG_A="OU-PLANTA"
[ -n "$ORG_B" ] || ORG_B="OU-PLANTB"
[ -n "$POS_ID" ] || POS_ID="910000000000000002"

# -----------------------------------------------------------------------------
# 7. 四条授权判定（全部经 nginx，顺带验证前缀路由）
# -----------------------------------------------------------------------------
say "7/8 授权判定（经 nginx）"

run_check() { # run_check <名称> <party> <org_id> <expect_decision> <expect_reason> [acting_assignment_id]
    local name="$1" party="$2" org_id="$3" expect_decision="$4" expect_reason="$5" asg="${6:-}"
    local subject code decision reason body
    if [ -z "$TOKEN" ]; then
        fail "$name（无 token，跳过请求）" "先修复管理员登录"
        return
    fi
    if [ -n "$asg" ]; then
        subject="$(printf '"party_id":"%s","acting_assignment_id":"%s"' "$(json_escape "$party")" "$(json_escape "$asg")")"
    else
        subject="$(printf '"party_id":"%s"' "$(json_escape "$party")")"
    fi
    body="$(printf '{"subject":{%s},"action":"org:read","resource":{"type":"org","id":"%s","context_attributes":{"org_id":"%s"}}}' \
        "$subject" "$(json_escape "$org_id")" "$(json_escape "$org_id")")"
    code="$(http_code "$TMP/check-${party}-${org_id}.json" "${BASE}/api/v1/check" \
        -X POST -H 'Content-Type: application/json' -H "X-Act-As: ${party}" "${AUTH_HDR[@]}" --data-binary "$body")"
    decision="$(json_str "$TMP/check-${party}-${org_id}.json" decision)"
    reason="$(json_str "$TMP/check-${party}-${org_id}.json" reason)"
    if [ "$code" != "200" ]; then
        fail "$name：HTTP ${code}（decision=${decision:-无}）" "看响应体 $(cat "$TMP/check-${party}-${org_id}.json" 2>/dev/null | head -c 200)；1005 多为缺 acting_assignment_id，nginx 404 多为 /check 前缀没代理"
    elif [ "$decision" = "$expect_decision" ] && printf '%s' "$reason" | grep -q "$expect_reason"; then
        pass "$name：${decision} / ${reason}"
    else
        fail "$name：期望 ${expect_decision}+${expect_reason}，实际 ${decision:-无} / ${reason:-无}" "先查 V35 与 demo-seed 是否执行、jar 是否最新；跨单元是预期安全边界，不是 bug"
    fi
}

# ① 张伟（电厂A厂长，岗位来源）查电厂A → ALLOW，reason 含 Sources:POSITION
run_check "①张伟带厂长任职查电厂A" "$ZW_PARTY" "$ORG_A" "ALLOW" "Sources:POSITION" "$ZW_ASSIGNMENT"
# ② 同一人查电厂B → DENY，跨隔离单元
run_check "②张伟查电厂B" "$ZW_PARTY" "$ORG_B" "DENY" "ISOLATION_CROSS_UNIT" "$ZW_ASSIGNMENT"
# ③ 邓可（副厂长，岗位在、角色不在）查电厂A → DENY，无维度授权
run_check "③邓可查电厂A" "$DK_PARTY" "$ORG_A" "DENY" "NO_GRANT_IN_DIMENSION"

# ④ 停用有在岗人员的岗位 → 409（先 GET /impact 做只读前置，0 人则不写）
if [ -n "$TOKEN" ]; then
    IMPACT_CODE="$(http_code "$TMP/impact.json" "${BASE}/api/v1/positions/${POS_ID}/impact" "${AUTH_HDR[@]}")"
    IN_POST="$(json_num "$TMP/impact.json" in_post_count)"
    if [ -z "$IN_POST" ] || printf '%s' "$IN_POST" | grep -Eq '[^0-9]'; then
        IN_POST=""
    fi
    if [ "$IMPACT_CODE" != "200" ] || [ -z "$IN_POST" ]; then
        fail "④停用厂长岗位前置 /impact 异常（HTTP ${IMPACT_CODE}）" "确认 /api/v1/positions 前缀走 org；岗位 ID=${POS_ID} 是否存在"
    elif [ "$IN_POST" -le 0 ]; then
        warn "④停用厂长岗位：在岗 0 人，按只读原则跳过写测试（生产库正常）"
    else
        DISABLE_CODE="$(http_code "$TMP/disable.json" "${BASE}/api/v1/positions/${POS_ID}/disable" \
            -X POST -H 'Content-Type: application/json' "${AUTH_HDR[@]}" --data-binary '{"force":false}')"
        if [ "$DISABLE_CODE" = "409" ] && grep -q 'active_assignment_count' "$TMP/disable.json"; then
            pass "④停用厂长岗位被业务拦截：HTTP 409 + active_assignment_count"
        else
            fail "④停用厂长岗位期望 409，实际 HTTP ${DISABLE_CODE}" "409 才是正确结果；200 说明 jar 旧（缺岗位守卫），500 看 org 日志"
        fi
    fi
else
    fail "④停用厂长岗位（无 token，跳过请求）" "先修复管理员登录"
fi

# -----------------------------------------------------------------------------
# 8. License 状态
# -----------------------------------------------------------------------------
say "8/8 License 状态"
LIC_CODE="$(http_code "$TMP/license.json" "${BASE}/api/v1/license/status")"
if [ "$LIC_CODE" = "200" ]; then
    pass "GET ${BASE}/api/v1/license/status → 200"
elif [ "$LIC_CODE" = "404" ]; then
    pass "社区版无 license 端点（HTTP 404），无需校验授权状态"
else
    fail "GET ${BASE}/api/v1/license/status → HTTP ${LIC_CODE}" "确认 /api/v1/license 已显式代理到 org（见 nginx/orgauth.conf），且服务已启动"
fi

# -----------------------------------------------------------------------------
# 汇总
# -----------------------------------------------------------------------------
printf '\n%s\n' '============================================================'
printf ' 验证结果：PASS %d / FAIL %d / WARN %d\n' "$PASS" "$FAIL" "$WARN"
if [ "$FAIL" -gt 0 ]; then
    printf '\n 失败项与建议：\n%s' "$FAIL_HINTS"
    printf '%s\n' '============================================================'
    exit 1
fi
printf ' 全部检查通过（WARN 项为提示，不阻塞）。\n'
printf '%s\n' '============================================================'
exit 0
