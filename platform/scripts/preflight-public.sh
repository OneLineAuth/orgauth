#!/usr/bin/env bash
# =============================================================================
# OrgAuth · 公网上线前预检（preflight-public.sh）
#
# 用途：在**即将对公网开放**的云主机上一条命令跑完安全基线，输出 PASS/FAIL/WARN 表。
#       对应文档：platform/docs/部署/云上安全加固清单_v1.0.md（每条都可回查"怎么做"）。
#
# 用法：
#   bash preflight-public.sh                          # 读 /etc/orgauth/orgauth.env 取端口/口令
#   ORGAUTH_PUBLIC_DOMAIN=demo.example.com bash preflight-public.sh
#   ORGAUTH_PUBLIC_DOMAIN=<域名> ORGAUTH_PROBE_PASSWORD='旧口令' bash preflight-public.sh
#   bash preflight-public.sh --help
#
# 退出码：0 = 无 FAIL（WARN 不阻塞，但必须逐条确认）；
#         1 = 至少一项 FAIL → **不得上线**；
#         2 = 用法错误（未给域名且无法从环境的 ORGAUTH_BASE_URL / ORGAUTH_HTTPS_URL 推断）。
#
# 设计原则：
#   · 只读为主：GET 探测 + 一次「默认口令」登录尝试 + 一次「默认口令」连库尝试。
#     登录尝试会写一条 ADMIN_LOGIN_SUCCESS/FAILED 审计；不修改任何配置、不装任何软件。
#     注意：若已配 fail2ban（登录失败封 IP），**连续多次**运行可能把预检机自己的 IP 封掉；
#     建议从跳板机/白名单 IP 跑，跑完 `fail2ban-client status orgauth-login` 看一眼。
#   · 不依赖 jq：JSON 字段用 sed/grep 提取；不依赖 python/perl。
#   · 缺 curl / ss / openssl 时**不静默跳过**：记为 FAIL（无法验证 = 不能上线）。
#   · 任何一项 FAIL 都会在结尾汇总里列出修复方向。
# =============================================================================
set -uo pipefail

# -----------------------------------------------------------------------------
# 0. 变量（全部可在命令行/环境覆盖；也可写进 /etc/orgauth/orgauth.env）
# -----------------------------------------------------------------------------

# 先记住命令行传入的探针变量，避免被 env 文件里的同名项覆盖
__PF_DOMAIN="${ORGAUTH_PUBLIC_DOMAIN:-}"
__PF_HTTPS="${ORGAUTH_HTTPS_URL:-}"
__PF_HTTP="${ORGAUTH_HTTP_URL:-}"
__PF_USER="${ORGAUTH_ADMIN_USER:-}"
__PF_PASS="${ORGAUTH_PROBE_PASSWORD:-}"

ENV_FILE="${ORGAUTH_ENV_FILE:-/etc/orgauth/orgauth.env}"
if [ -r "$ENV_FILE" ]; then
    # shellcheck disable=SC1090
    set -a; . "$ENV_FILE" 2>/dev/null || true; set +a
fi

[ -n "$__PF_DOMAIN" ] && ORGAUTH_PUBLIC_DOMAIN="$__PF_DOMAIN"
[ -n "$__PF_HTTPS" ]  && ORGAUTH_HTTPS_URL="$__PF_HTTPS"
[ -n "$__PF_HTTP" ]   && ORGAUTH_HTTP_URL="$__PF_HTTP"
[ -n "$__PF_USER" ]   && ORGAUTH_ADMIN_USER="$__PF_USER"
[ -n "$__PF_PASS" ]   && ORGAUTH_PROBE_PASSWORD="$__PF_PASS"

PUBLIC_DOMAIN="${ORGAUTH_PUBLIC_DOMAIN:-}"
HEALTH_BASE="${ORGAUTH_HEALTH_BASE_URL:-http://127.0.0.1}"   # /health 直连端口，不经 nginx
ORGAUTH_HOME="${ORGAUTH_HOME:-/opt/orgauth}"

ORG_PORT="${ORGAUTH_ORG_PORT:-18081}"
ASSIGN_PORT="${ORGAUTH_ASSIGN_PORT:-18083}"
AUTHZ_PORT="${ORGAUTH_AUTHZ_PORT:-18084}"
DB_PORT_CHECK="${DB_PORT:-5432}"
DB_HOST="${DB_HOST:-127.0.0.1}"
DB_NAME="${DB_NAME:-orgauth}"
DB_USER="${DB_USER:-orgauth_app}"

ADMIN_USER="${ORGAUTH_ADMIN_USER:-admin}"
# 只用于「探测是否仍为默认口令」，不是配置值
DEFAULT_ADMIN_PASSWORD="${ORGAUTH_DEFAULT_ADMIN_PASSWORD:-}"
DEFAULT_DB_PASSWORD="${ORGAUTH_DEFAULT_DB_PASSWORD:-}"
PROBE_PASSWORD="${ORGAUTH_PROBE_PASSWORD:-$DEFAULT_ADMIN_PASSWORD}"

TLS_MIN_DAYS="${ORGAUTH_TLS_MIN_DAYS:-30}"
CURL_TIMEOUT="${ORGAUTH_CURL_TIMEOUT:-10}"
EXPECT_TZ="${ORGAUTH_EXPECT_TZ:-Asia/Shanghai}"
DISK_WARN_PCT="${ORGAUTH_DISK_WARN_PCT:-85}"
DISK_FAIL_PCT="${ORGAUTH_DISK_FAIL_PCT:-92}"
LOGIN_RATE_MAX="${ORGAUTH_LOGIN_RATE_MAX:-30}"

# 有域名才拼 URL；否则靠显式 ORGAUTH_HTTPS_URL
if [ -n "$PUBLIC_DOMAIN" ]; then
    HTTPS_URL="${ORGAUTH_HTTPS_URL:-https://$PUBLIC_DOMAIN}"
    HTTP_URL="${ORGAUTH_HTTP_URL:-http://$PUBLIC_DOMAIN}"
else
    HTTPS_URL="${ORGAUTH_HTTPS_URL:-}"
    HTTP_URL="${ORGAUTH_HTTP_URL:-}"
    # 退路：环境里已有对外地址
    if [ -n "$HTTPS_URL" ] && [ -z "$HTTP_URL" ]; then
        HTTP_URL="$(printf '%s' "$HTTPS_URL" | sed 's#^https://#http://#')"
    fi
    if [ -z "$HTTPS_URL" ] && [ -n "$HTTP_URL" ]; then
        HTTPS_URL="$(printf '%s' "$HTTP_URL" | sed 's#^http://#https://#')"
    fi
    if [ -n "$HTTPS_URL" ]; then
        PUBLIC_DOMAIN="$(printf '%s' "$HTTPS_URL" | sed -e 's#^[a-z]*://##' -e 's#/.*$##')"
    fi
fi

# TLS 探测目标（域名可带端口，如 demo.example.com:8443）
TLS_HOST="${PUBLIC_DOMAIN%%:*}"
TLS_PORT="${PUBLIC_DOMAIN##*:}"
if [ "$TLS_PORT" = "$TLS_HOST" ] || [ -z "$TLS_PORT" ]; then TLS_PORT=443; fi
TLS_SNI="$TLS_HOST"

usage() {
    cat <<'USAGE'
OrgAuth · 公网上线前预检（preflight-public.sh）

用法：
  bash preflight-public.sh                                   # 读 /etc/orgauth/orgauth.env
  ORGAUTH_PUBLIC_DOMAIN=demo.example.com bash preflight-public.sh
  ORGAUTH_PUBLIC_DOMAIN=<域名> ORGAUTH_PROBE_PASSWORD='旧口令' bash preflight-public.sh
  bash preflight-public.sh --help

主要变量（都可用环境变量覆盖）：
  ORGAUTH_PUBLIC_DOMAIN        对外域名（可带端口），必须给（或用 ORGAUTH_HTTPS_URL）
  ORGAUTH_HTTPS_URL / _HTTP_URL 显式覆盖两个入口地址
  ORGAUTH_PROBE_PASSWORD       要探测的旧口令（不提供则跳过默认口令探测）
  ORGAUTH_ADMIN_USER           默认 admin
  ORGAUTH_ENV_FILE             默认 /etc/orgauth/orgauth.env
  ORGAUTH_TLS_MIN_DAYS         证书最少剩余天数，默认 30
  ORGAUTH_EXPECT_TZ            期望时区，默认 Asia/Shanghai

退出码：0 = 无 FAIL；1 = 至少一项 FAIL（不得上线）；2 = 用法错误。
只读探测：只做 GET、一次默认口令登录尝试、一次默认口令连库尝试；不装任何东西。
USAGE
    exit "${1:-2}"
}

case "${1:-}" in
    -h|--help|help) usage 0 ;;
esac

if [ -z "$HTTPS_URL" ]; then
    printf 'ERROR: 必须给出对外地址。示例：\n' >&2
    printf '  ORGAUTH_PUBLIC_DOMAIN=demo.example.com bash %s\n' "$0" >&2
    printf '  ORGAUTH_HTTPS_URL=https://1.2.3.4 bash %s\n' "$0" >&2
    exit 2
fi
HTTPS_URL="${HTTPS_URL%/}"
HTTP_URL="${HTTP_URL%/}"

# -----------------------------------------------------------------------------
# 1. 输出与计数
# -----------------------------------------------------------------------------
PASS=0
WARN=0
FAIL=0
FAIL_HINTS=""

TMP="$(mktemp -d 2>/dev/null || mktemp -d -t orgauth-preflight)"
ROWS="$TMP/rows.tsv"
trap 'rm -rf "$TMP"' EXIT

if [ -t 1 ]; then
    C_RED=$'\033[31m'; C_YEL=$'\033[33m'; C_GRN=$'\033[32m'; C_CY=$'\033[1;36m'; C_OFF=$'\033[0m'
else
    C_RED=''; C_YEL=''; C_GRN=''; C_CY=''; C_OFF=''
fi

say()  { printf '\n%s== %s%s\n' "$C_CY" "$*" "$C_OFF"; }
row()  { printf '%s\t%s\t%s\n' "$1" "$2" "$3" >> "$ROWS"; }

pass() { # pass <编号> <检查项>
    PASS=$((PASS + 1))
    printf '  %s[PASS]%s %-9s %s\n' "$C_GRN" "$C_OFF" "$1" "$2"
    row PASS "$1" "$2"
}
warn() { # warn <编号> <检查项> [说明]
    WARN=$((WARN + 1))
    printf '  %s[WARN]%s %-9s %s\n' "$C_YEL" "$C_OFF" "$1" "$2"
    [ $# -ge 3 ] && [ -n "$3" ] && printf '         → %s\n' "$3"
    row WARN "$1" "$2"
}
fail() { # fail <编号> <检查项> [修复方向]
    FAIL=$((FAIL + 1))
    printf '  %s[FAIL]%s %-9s %s\n' "$C_RED" "$C_OFF" "$1" "$2"
    if [ $# -ge 3 ] && [ -n "$3" ]; then
        printf '         修复：%s\n' "$3"
        FAIL_HINTS="${FAIL_HINTS}  - ${1} ${2}：${3}
"
    else
        FAIL_HINTS="${FAIL_HINTS}  - ${1} ${2}
"
    fi
    row FAIL "$1" "$2"
}

need_cmd() { command -v "$1" >/dev/null 2>&1; }

# curl_code <outfile> <url> [extra args...] → 打印 3 位 HTTP 码，失败/超时打印 000
curl_code() {
    local out="$1" url="$2" code
    shift 2
    code="$(curl -sS -o "$out" -w '%{http_code}' --max-time "$CURL_TIMEOUT" "$@" "$url" 2>/dev/null)" || code="000"
    [ -n "$code" ] || code="000"
    printf '%s' "$code" | cut -c1-3
}

# listen_addrs <port> → 打印该端口所有本地绑定地址（含端口，如 127.0.0.1:5432）
listen_addrs() {
    local port="$1" want=":$1"
    if need_cmd ss; then
        ss -lnt 2>/dev/null | awk -v want="$want" 'NR > 1 {
            a = $4
            if (length(a) >= length(want) && substr(a, length(a) - length(want) + 1) == want) print a
        }'
    elif need_cmd netstat; then
        netstat -lnt 2>/dev/null | awk -v want="$want" 'NR > 2 { if ($4 ~ (want "$")) print $4 }'
    fi
}

is_wildcard() { case "$1" in 0.0.0.0:*|'[::]':*|'*':*) return 0 ;; *) return 1 ;; esac; }
is_loopback() { case "$1" in 127.*:*|'[::1]':*) return 0 ;; *) return 1 ;; esac; }
is_private()  {
    case "$1" in
        10.*|192.168.*|172.1[6-9].*|172.2[0-9].*|172.3[01].*) return 0 ;;
        *) return 1 ;;
    esac
}

# -----------------------------------------------------------------------------
# 2. 头部
# -----------------------------------------------------------------------------
printf '%s\n' '=============================================================='
printf ' OrgAuth · 公网上线前预检  (preflight-public v1.0)\n'
printf '==============================================================\n'
printf '  对外地址   : %s\n' "$HTTPS_URL"
printf '  探测域名   : %s:%s\n' "$TLS_HOST" "$TLS_PORT"
printf '  服务端口   : %s（org:%s assign:%s authz:%s，只允许绑回环/内网）\n' \
    "$HEALTH_BASE" "$ORG_PORT" "$ASSIGN_PORT" "$AUTHZ_PORT"
if [ -r "$ENV_FILE" ]; then ENV_NOTE=""; else ENV_NOTE="（不可读，口令/端口检查将按默认值）"; fi
printf '  环境文件   : %s%s\n' "$ENV_FILE" "$ENV_NOTE"
printf '  主机/时间  : %s / %s\n' "$(hostname 2>/dev/null || echo '?')" "$(date '+%F %T %Z' 2>/dev/null || echo '?')"
printf '  模式       : 只读探测（不改配置、不装软件）\n'

# -----------------------------------------------------------------------------
# 3. 工具可用性（缺工具不等于没问题：无法验证 = 不能上线）
# -----------------------------------------------------------------------------
say "0/7 工具"

if need_cmd curl; then
    pass "TOOLS-01" "curl 可用（HTTP/TLS 探测）"
else
    fail "TOOLS-01" "缺少 curl，无法做任何 HTTP 探测" "安装：yum install -y curl / apt install -y curl"
fi

if need_cmd ss; then
    pass "TOOLS-02" "ss 可用（端口监听判断）"
elif need_cmd netstat; then
    warn "TOOLS-02" "无 ss，退化为 netstat（旧系统）" "建议安装 iproute：yum install -y iproute"
else
    fail "TOOLS-02" "缺少 ss/netstat，无法判断端口绑定地址" "安装：yum install -y iproute"
fi

if need_cmd openssl; then
    pass "TOOLS-03" "openssl 可用（证书/TLS 版本探测）"
else
    fail "TOOLS-03" "缺少 openssl，无法验证证书与 TLS 版本" "安装：yum install -y openssl"
fi

# -----------------------------------------------------------------------------
# 4. NODE：Java / 时间 / 磁盘 / 运行用户
# -----------------------------------------------------------------------------
say "1/7 主机（NODE）"

JAVA_BIN="${JAVA_BIN:-java}"
if ! need_cmd "$JAVA_BIN" && [ -x /opt/jre17/bin/java ]; then JAVA_BIN=/opt/jre17/bin/java; fi

if need_cmd "$JAVA_BIN"; then
    JVER="$("$JAVA_BIN" -version 2>&1 | awk -F'"' '/version/ {print $2; exit}')"
    JMAJ="${JVER%%.*}"
    if [ "$JMAJ" = "1" ]; then JMAJ="$(printf '%s' "$JVER" | cut -d. -f2)"; fi
    if [ "${JMAJ:-0}" -ge 17 ] 2>/dev/null; then
        pass "NODE-01" "Java ${JVER}（要求 17+）"
    else
        fail "NODE-01" "Java 版本 ${JVER:-未知}，要求 17+" "安装 java-17-openjdk-headless，并确认 systemd 里 PATH 能找到 java17"
    fi
else
    fail "NODE-01" "找不到 java" "安装 JDK 17，或设置 JAVA_BIN=/path/to/java"
fi

# 时间同步：公网环境时间漂移会让 JWT/license 校验、TLS 证书判断全部出错
SYNC=""
if need_cmd timedatectl; then
    SYNC="$(timedatectl show -p NTPSynchronized --value 2>/dev/null || true)"
elif need_cmd chronyc; then
    chronyc tracking >/dev/null 2>&1 && SYNC="yes"
elif need_cmd ntpq; then
    ntpq -p >/dev/null 2>&1 && SYNC="yes"
fi
case "$SYNC" in
    yes|1) pass "NODE-02" "系统时间已同步（NTP）" ;;
    no|0)  fail "NODE-02" "系统时间未同步" "systemctl enable --now chronyd（或 systemd-timesyncd）；时间漂移会让 token 与证书判断失真" ;;
    *)     warn "NODE-02" "无法确认时间同步状态（缺 timedatectl/chronyc）" "确认 chronyd/ntpd 正在运行：systemctl is-active chronyd" ;;
esac

TZ_NOW=""
if need_cmd timedatectl; then
    TZ_NOW="$(timedatectl show -p Timezone --value 2>/dev/null || true)"
fi
[ -n "$TZ_NOW" ] || TZ_NOW="$(date +%Z 2>/dev/null || echo '?')"
case "$TZ_NOW" in
    "$EXPECT_TZ") pass "NODE-03" "时区 ${TZ_NOW}" ;;
    *) warn "NODE-03" "时区为 ${TZ_NOW}（期望 ${EXPECT_TZ}）" "timedatectl set-timezone ${EXPECT_TZ}；否则日志/审计时间与同事对不上" ;;
esac

DISK_USE="$(df -P "$ORGAUTH_HOME" 2>/dev/null | awk 'NR == 2 {gsub("%", "", $5); print $5}')"
[ -n "$DISK_USE" ] || DISK_USE="$(df -P / 2>/dev/null | awk 'NR == 2 {gsub("%", "", $5); print $5}')"
if [ -n "$DISK_USE" ]; then
    if [ "$DISK_USE" -ge "$DISK_FAIL_PCT" ] 2>/dev/null; then
        fail "NODE-04" "磁盘已用 ${DISK_USE}%（≥${DISK_FAIL_PCT}%）" "清理 /var/log、旧备份；PG 写满会直接拒绝服务（日志/审计也会丢）"
    elif [ "$DISK_USE" -ge "$DISK_WARN_PCT" ] 2>/dev/null; then
        warn "NODE-04" "磁盘已用 ${DISK_USE}%（≥${DISK_WARN_PCT}%）" "按 50GB 起规划；日志与备份分盘"
    else
        pass "NODE-04" "磁盘已用 ${DISK_USE}%"
    fi
else
    warn "NODE-04" "无法读取磁盘使用率" "手工确认：df -h"
fi

if need_cmd ps; then
    ROOT_JAVA="$(ps -eo user=,args= 2>/dev/null | awk '$1 == "root" && $0 ~ /[j]ava/ && $0 ~ /-jar/ {print $0}' | head -3)"
    if [ -z "$ROOT_JAVA" ]; then
        pass "NODE-05" "没有以 root 运行的 Java 进程"
    else
        fail "NODE-05" "存在 root 运行的 Java（$(printf '%s' "$ROOT_JAVA" | head -1 | cut -c1-60)…）" "systemd unit 改 User=orgauth + NoNewPrivileges=true；一个反序列化即整机沦陷"
    fi
else
    warn "NODE-05" "无法检查进程运行用户（缺 ps）" "手工：ps -eo user,args | grep java"
fi

# -----------------------------------------------------------------------------
# 5. TLS：443 / 证书 / HSTS / 跳转 / 协议版本 / 弱套件
# -----------------------------------------------------------------------------
say "2/7 HTTPS（TLS）"

TLS_OK=0
if need_cmd curl; then
    CODE_443="$(curl_code "$TMP/root.html" "$HTTPS_URL/" -k)"
    case "$CODE_443" in
        000) fail "TLS-01" "443 不可达（$HTTPS_URL/）" "确认 nginx 监听 443、安全组放行 443、证书已配置" ;;
        5??) fail "TLS-01" "443 返回 $CODE_443（服务端错误）" "看 nginx error.log 与三服务 /health" ;;
        *)   pass "TLS-01" "443 可达（HTTP $CODE_443）"; TLS_OK=1 ;;
    esac
else
    fail "TLS-01" "缺 curl，无法探测 443" "安装 curl 后重跑"
fi

if [ "$TLS_OK" -eq 1 ] && need_cmd openssl; then
    # 取一次证书，复用给有效期/主机名/协议判断
    echo | openssl s_client -connect "${TLS_HOST}:${TLS_PORT}" -servername "$TLS_SNI" 2>/dev/null > "$TMP/sclient.pem" || true
    CERT_SECS="${ORGAUTH_TLS_MIN_DAYS:-$TLS_MIN_DAYS}"

    if [ ! -s "$TMP/sclient.pem" ] || ! openssl x509 -in "$TMP/sclient.pem" -noout -subject >/dev/null 2>&1; then
        fail "TLS-02" "取不到证书（s_client 无输出）" "确认 443 是 TLS 而非明文；证书链要完整（fullchain）"
    else
        CERT_END="$(openssl x509 -in "$TMP/sclient.pem" -noout -enddate 2>/dev/null | cut -d= -f2)"
        CERT_SUB="$(openssl x509 -in "$TMP/sclient.pem" -noout -subject 2>/dev/null | sed 's/^subject=//')"
        if openssl x509 -in "$TMP/sclient.pem" -noout -checkend $((CERT_SECS * 86400)) >/dev/null 2>&1; then
            pass "TLS-02" "证书有效期 >${CERT_SECS} 天（至 ${CERT_END}）"
        else
            fail "TLS-02" "证书将在 ${CERT_SECS} 天内到期或已过期（${CERT_END}）" "续期：certbot renew --dry-run 先验证；自签证书重新签发并通知使用方导入"
        fi
        if openssl x509 -in "$TMP/sclient.pem" -noout -checkhost "$TLS_HOST" >/dev/null 2>&1; then
            pass "TLS-03" "证书主机名匹配 ${TLS_HOST}"
        else
            warn "TLS-03" "证书主体与 ${TLS_HOST} 不匹配（${CERT_SUB}）" "签发含该域名的 SAN 证书；否则浏览器/客户端会报不受信"
        fi
    fi

    # HSTS
    if curl -sS -D "$TMP/https.hdr" -o /dev/null --max-time "$CURL_TIMEOUT" -k "$HTTPS_URL/" >/dev/null 2>&1 \
        && grep -qi '^strict-transport-security:' "$TMP/https.hdr"; then
        HSTS_VAL="$(grep -i '^strict-transport-security:' "$TMP/https.hdr" | tr -d '\r' | head -1)"
        pass "TLS-04" "HSTS 已下发（$(printf '%s' "$HSTS_VAL" | cut -c1-60)）"
    else
        fail "TLS-04" "缺少 HSTS 头" "nginx server 段加：add_header Strict-Transport-Security \"max-age=300\" always; 稳定后改 31536000"
    fi

    # TLS 版本：1.1 必须握手失败
    if [ "$TLS_PORT" = "443" ]; then
        PROTO_ALL="$(echo | openssl s_client -connect "${TLS_HOST}:${TLS_PORT}" -servername "$TLS_SNI" -tls1_1 2>&1 || true)"
        if printf '%s' "$PROTO_ALL" | grep -qi 'unknown option'; then
            warn "TLS-05" "本机 openssl 不支持 -tls1_1，无法验证旧协议是否禁用" "手工：nmap --script ssl-enum-ciphers -p 443 ${TLS_HOST}"
        elif printf '%s' "$PROTO_ALL" | grep -qE '^ *Protocol *: *TLSv1(\.[01])? *$'; then
            fail "TLS-05" "仍能协商 TLS 1.1 或更低版本" "nginx：ssl_protocols TLSv1.2 TLSv1.3;"
        elif printf '%s' "$PROTO_ALL" | grep -qiE 'handshake failure|no protocols|alert|wrong version|unsupported protocol'; then
            pass "TLS-05" "TLS 1.1 及以下已禁用（≥1.2）"
        else
            warn "TLS-05" "无法判定 TLS 版本（s_client 输出异常）" "手工：openssl s_client -connect ${TLS_HOST}:${TLS_PORT} -tls1_1"
        fi

        # 弱套件：强制 1.2 + 弱套件，不应协商成功
        WEAK_CIPH="$(echo | openssl s_client -connect "${TLS_HOST}:${TLS_PORT}" -servername "$TLS_SNI" -tls1_2 \
            -cipher 'NULL:RC4:DES:3DES:EXPORT' 2>/dev/null \
            | sed -n -e 's/.*Cipher *is *//p' -e 's/^ *Cipher *: *//p' | head -1)"
        case "$WEAK_CIPH" in
            ''|*NONE*) pass "TLS-06" "弱套件（NULL/RC4/DES/3DES/EXPORT）不可协商" ;;
            *) fail "TLS-06" "仍可协商弱套件：${WEAK_CIPH}" "nginx：ssl_ciphers 只留 ECDHE-*-GCM/CHACHA20；ssl_prefer_server_ciphers off" ;;
        esac

        # 80 → 443 跳转
        if need_cmd curl; then
            R_CODE="$(curl_code "$TMP/http.html" "$HTTP_URL/")"
            R_LOC="$(curl -sS -o /dev/null -w '%{redirect_url}' --max-time "$CURL_TIMEOUT" "$HTTP_URL/" 2>/dev/null || true)"
            case "$R_CODE:$R_LOC" in
                30[128]:https://*) pass "TLS-07" "80 → 443 跳转（$R_CODE）" ;;
                30[128]:*)         fail "TLS-07" "80 跳转目标不是 https（$R_LOC）" "location / { return 301 https://\$host\$request_uri; }" ;;
                200:*)             fail "TLS-07" "80 直接返回 200（明文可用）" "80 的 server 只留 return 301 https://\$host\$request_uri;" ;;
                *)                 warn "TLS-07" "80 探测结果异常（$R_CODE）" "确认安全组放行 80 且 nginx 有 80 server" ;;
            esac
        fi
    else
        warn "TLS-05" "非标准端口 ${TLS_PORT}，跳过协议/跳转检查" "按实际监听端口手工验证 TLS 版本"
    fi
else
    [ "$TLS_OK" -eq 1 ] || fail "TLS-02" "443 不可达，证书无法验证" "先修 TLS-01"
fi

# -----------------------------------------------------------------------------
# 6. 口令：默认管理员口令 / 默认 DB 口令 / secret / env 权限 / 登录限流
# -----------------------------------------------------------------------------
say "3/7 口令与认证（AUTH）"

JSON_SAFE=1
case "$PROBE_PASSWORD" in
    *'"'*|*'\'*) JSON_SAFE=0 ;;
esac
if [ -z "$PROBE_PASSWORD" ]; then
    warn "AUTH-01" "未提供旧口令探测值（ORGAUTH_PROBE_PASSWORD），跳过默认口令探测" "部署后手工确认历史默认口令无法登录，再用 ORGAUTH_PROBE_PASSWORD='旧口令' 重跑"
elif [ "$TLS_OK" -eq 1 ] && need_cmd curl; then
    if [ "$JSON_SAFE" -eq 0 ]; then
        warn "AUTH-01" "探测口令含引号/反斜杠，无法组 JSON，已跳过默认口令探测" "换一个不含 \" 与 \\ 的口令，或手工用浏览器试 admin/${DEFAULT_ADMIN_PASSWORD}"
    else
        L_CODE="$(curl_code "$TMP/login.json" "$HTTPS_URL/api/v1/auth/login" \
            -X POST -H 'Content-Type: application/json' \
            --data "{\"username\":\"$ADMIN_USER\",\"password\":\"$PROBE_PASSWORD\"}")"
        L_BODY="$(cat "$TMP/login.json" 2>/dev/null | tr -d '\n' || true)"
        if [ "$L_CODE" = "200" ] && printf '%s' "$L_BODY" | grep -qi 'accessToken'; then
            fail "AUTH-01" "默认口令仍可登录：${ADMIN_USER}/${PROBE_PASSWORD} 拿到了 accessToken" \
                 "立即改 ORGAUTH_LOCAL_ADMIN_PASSWORD（tr -dc 'A-Za-z0-9-_@#%' </dev/urandom | head -c 24）并重启三服务"
        elif [ "$L_CODE" = "200" ]; then
            warn "AUTH-01" "登录返回 200 但未见 accessToken" "确认 /api/v1/auth/login 契约；若口令正确应返回 accessToken"
        elif [ "$L_CODE" = "000" ]; then
            fail "AUTH-01" "登录接口不可达，默认口令无法验证" "确认 nginx 已反代 /api/v1/auth 到 authz:${AUTHZ_PORT}"
        else
            pass "AUTH-01" "默认口令已被拒绝（HTTP ${L_CODE}）"
        fi
    fi
else
    fail "AUTH-01" "443 不可达，无法验证默认口令" "先修 TLS-01"
fi

# DB 默认口令（只读：select 1）
if [ -z "$DEFAULT_DB_PASSWORD" ]; then
    warn "AUTH-02" "未提供 DB 旧口令探测值（ORGAUTH_DEFAULT_DB_PASSWORD），跳过默认 DB 口令探测" "手工确认历史默认 DB 口令无法连库"
elif need_cmd psql; then
    DB_HIT=""
    for u in "$DB_USER" postgres; do
        if PGPASSWORD="$DEFAULT_DB_PASSWORD" psql -h "$DB_HOST" -p "$DB_PORT_CHECK" -U "$u" -d "$DB_NAME" \
            -tAc 'select 1' >/dev/null 2>&1; then
            DB_HIT="$u"
            break
        fi
    done
    if [ -n "$DB_HIT" ]; then
        fail "AUTH-02" "数据库仍是默认口令（user=${DB_HIT}）" \
             "ALTER ROLE ${DB_HIT} PASSWORD '<openssl rand -base64 32 | tr -d /+=>';"
    else
        pass "AUTH-02" "默认 DB 口令（${DEFAULT_DB_PASSWORD}）连不上库"
    fi
else
    warn "AUTH-02" "缺 psql，未验证 DB 默认口令" "安装 postgresql 客户端后重跑，或手工：PGPASSWORD='${DEFAULT_DB_PASSWORD}' psql -h 127.0.0.1 -U ${DB_USER} -d ${DB_NAME} -c 'select 1'"
fi

# secret：为空 / 仍是示例值 / 长度不足
SECRET_BAD=""
SECRET_WEAK=""
check_secret() { # <变量名> <值>
    local name="$1" val="$2"
    case "$val" in
        '') SECRET_BAD="${SECRET_BAD}${name}(空) " ; return ;;
        demo-reset-token-secret|demo-reset-internal-secret|admin-secret|change-me|changeme|password)
            SECRET_BAD="${SECRET_BAD}${name}(示例值) "; return ;;
    esac
    [ "${#val}" -lt 32 ] && SECRET_WEAK="${SECRET_WEAK}${name}(${#val}位) "
}
MODE_NOW="${ORGAUTH_ADMIN_AUTH_MODE:-}"
case "$MODE_NOW" in
    gateway) check_secret ORGAUTH_GATEWAY_SECRET "${ORGAUTH_GATEWAY_SECRET:-}" ;;
    local)   check_secret ORGAUTH_ADMIN_TOKEN_SECRET "${ORGAUTH_ADMIN_TOKEN_SECRET:-}" ;;
    '')      SECRET_BAD="${SECRET_BAD}ORGAUTH_ADMIN_AUTH_MODE(未设置) " ;;
esac
check_secret ORGAUTH_INTERNAL_TOKEN "${ORGAUTH_INTERNAL_TOKEN:-}"
check_secret ORGAUTH_CHECK_API_KEY "${ORGAUTH_CHECK_API_KEY:-}"
if [ "${ORGAUTH_CHECK_REQUIRE_API_KEY:-}" != "true" ]; then
    SECRET_BAD="${SECRET_BAD}CHECK_REQUIRE_API_KEY(未强制) "
fi

if [ "$MODE_NOW" = "dev" ]; then
    fail "AUTH-03" "认证模式为 dev（信任 X-Tenant-Id/X-Actor-Id，可伪造任意身份）" \
         "改 ORGAUTH_ADMIN_AUTH_MODE=gateway 或 local；prod 会因此拒绝启动"
elif [ -n "$SECRET_BAD" ]; then
    fail "AUTH-03" "密钥缺失/仍为示例值或未强制 API Key：${SECRET_BAD}" \
         "按文档 §1.1 用 openssl rand -base64 48 生成，四个 secret 必须互不相同；ORGAUTH_CHECK_REQUIRE_API_KEY=true"
elif [ -n "$SECRET_WEAK" ]; then
    warn "AUTH-03" "以下密钥长度 <32 位：${SECRET_WEAK}" "用 openssl rand -base64 48 重新生成（至少 32 字节熵）"
else
    pass "AUTH-03" "密钥齐备且长度达标（mode=${MODE_NOW}）"
fi

# env 文件权限：不能对其他用户可读（含 DB 口令与 secret）；CRLF 会让值尾带 \r
if [ -r "$ENV_FILE" ]; then
    ENV_MODE="$(stat -c '%a' "$ENV_FILE" 2>/dev/null || stat -f '%Lp' "$ENV_FILE" 2>/dev/null || echo '')"
    ENV_OWN="$(stat -c '%U:%G' "$ENV_FILE" 2>/dev/null || echo '?')"
    ENV_BAD=""
    ENV_WEAK=""
    if [ -n "$ENV_MODE" ] && [ $(( 8#${ENV_MODE} & 8#004 )) -ne 0 ]; then
        ENV_BAD="${ENV_BAD}其他用户可读(${ENV_MODE}) "
    fi
    if [ -n "$ENV_MODE" ] && [ $(( 8#${ENV_MODE} & 8#002 )) -ne 0 ]; then
        ENV_WEAK="${ENV_WEAK}组可写(${ENV_MODE}) "
    fi
    if grep -q "$(printf '\r')" "$ENV_FILE" 2>/dev/null; then
        ENV_BAD="${ENV_BAD}含CRLF换行(值会带\\r) "
    fi
    if [ -n "$ENV_BAD" ]; then
        fail "AUTH-04" "${ENV_FILE} 不安全：${ENV_BAD}（owner ${ENV_OWN}）" \
             "chown root:orgauth ${ENV_FILE} && chmod 640 ${ENV_FILE}；并用 LF 换行重新保存（CRLF 会让口令/密钥尾随 \\r）"
    elif [ -n "$ENV_WEAK" ]; then
        warn "AUTH-04" "${ENV_FILE} ${ENV_WEAK}（owner ${ENV_OWN}）" "chmod 640 即可"
    else
        pass "AUTH-04" "env 文件权限 ${ENV_MODE:-?} ${ENV_OWN}，无 CRLF"
    fi
else
    fail "AUTH-04" "读取不到 ${ENV_FILE}" "确认文件存在且 640 root:orgauth；口令类检查全部无法确认"
fi

# 登录限流配置（运行时行为由 ORGAUTH_RATE_LIMIT_* 决定）
RL_ENABLED="${ORGAUTH_RATE_LIMIT_ENABLED:-false}"
RL_LOGIN="${ORGAUTH_RATE_LIMIT_LOGIN_PER_MINUTE:-}"
if [ "$RL_ENABLED" != "true" ]; then
    fail "AUTH-05" "登录限流未开启（ORGAUTH_RATE_LIMIT_ENABLED=${RL_ENABLED}）" \
         "设 ORGAUTH_RATE_LIMIT_ENABLED=true；公网撞库是常态，没有限流等于开放爆破"
elif [ -z "$RL_LOGIN" ]; then
    warn "AUTH-05" "未显式设置 ORGAUTH_RATE_LIMIT_LOGIN_PER_MINUTE" "显式写 10（默认值也行，但要可审计）"
elif [ "$RL_LOGIN" -gt "$LOGIN_RATE_MAX" ] 2>/dev/null; then
    warn "AUTH-05" "登录限流阈值过宽（${RL_LOGIN}/min > ${LOGIN_RATE_MAX}）" "演示环境设 10/min；配合 nginx limit_req + fail2ban"
else
    pass "AUTH-05" "登录限流已开启（${RL_LOGIN}/min）"
fi

# -----------------------------------------------------------------------------
# 7. DB：5432 是否对公网监听
# -----------------------------------------------------------------------------
say "4/7 数据库（DB）"

DB_ADDRS="$(listen_addrs "$DB_PORT_CHECK")"
if [ -z "$DB_ADDRS" ]; then
    DB_ADDRS="$(listen_addrs "5432")"
fi
if [ -z "$DB_ADDRS" ]; then
    warn "DB-01" "${DB_PORT_CHECK} 未见监听（DB 不在本机或端口不同）" "跨机部署时改为检查 DB 主机的 ss -lntp；同时确认安全组不放行 5432"
else
    DB_BAD=""
    DB_OK=1
    for a in $DB_ADDRS; do
        if is_wildcard "$a"; then DB_BAD="${DB_BAD}${a}(全网) "; DB_OK=0
        elif is_loopback "$a" || is_private "$a"; then :
        else DB_BAD="${DB_BAD}${a}(公网地址) "; DB_OK=0
        fi
    done
    if [ "$DB_OK" -eq 1 ]; then
        pass "DB-01" "PostgreSQL 仅监听回环/内网（$(printf '%s' "$DB_ADDRS" | tr '\n' ' ')）"
    else
        fail "DB-01" "PostgreSQL 对公网监听：${DB_BAD}" \
             "postgresql.conf: listen_addresses='127.0.0.1'；pg_hba 只留 127.0.0.1/32 与 ::1/128；安全组删除 5432 规则"
    fi
fi

# -----------------------------------------------------------------------------
# 8. 服务：三服务绑定 / actuator / license / 演示开关 / 重置任务
# -----------------------------------------------------------------------------
say "5/7 服务（SVC）"

SVC_BAD=""
SVC_SEEN=0
for pair in "org:${ORG_PORT}" "assign:${ASSIGN_PORT}" "authz:${AUTHZ_PORT}"; do
    name="${pair%%:*}"
    port="${pair##*:}"
    addrs="$(listen_addrs "$port")"
    [ -n "$addrs" ] && SVC_SEEN=$((SVC_SEEN + 1))
    for a in $addrs; do
        if is_wildcard "$a"; then SVC_BAD="${SVC_BAD}${name}:${a}(全网) "
        elif is_loopback "$a" || is_private "$a"; then :
        else SVC_BAD="${SVC_BAD}${name}:${a}(公网地址) "
        fi
    done
done
if [ "$SVC_SEEN" -eq 0 ]; then
    warn "SVC-01" "三个服务端口都未见监听（${ORG_PORT}/${ASSIGN_PORT}/${AUTHZ_PORT}）" "确认服务已启动：systemctl status orgauth-org orgauth-assign orgauth-authz"
elif [ -n "$SVC_BAD" ]; then
    fail "SVC-01" "服务对公网监听：${SVC_BAD}" \
         "只绑 127.0.0.1；安全组不放行 18081/18083/18084；对外统一走 nginx 443"
else
    pass "SVC-01" "三服务仅监听回环/内网（${ORG_PORT}/${ASSIGN_PORT}/${AUTHZ_PORT}）"
fi

# actuator：本仓库未引入依赖，正常应 404/403
if need_cmd curl; then
    ACT_HIT=""
    for p in /actuator /actuator/env /actuator/heapdump; do
        c="$(curl_code "$TMP/act.html" "${HTTPS_URL}${p}" -k)"
        [ "$c" = "200" ] && ACT_HIT="${ACT_HIT}${p} "
    done
    if [ -n "$ACT_HIT" ]; then
        fail "SVC-02" "敏感端点可访问：${ACT_HIT}" \
             "不要引入/暴露 actuator；若必须，management.endpoints.web.exposure.include=health 且绑定 127.0.0.1"
    else
        pass "SVC-02" "/actuator 系列端点未暴露"
    fi
else
    warn "SVC-02" "缺 curl，未验证 /actuator" "安装 curl 后重跑"
fi

# license：对外发布必须启用
if need_cmd curl; then
    LC_CODE="$(curl_code "$TMP/license.json" "${HTTPS_URL}/api/v1/license/status" -k)"
    LC_JSON="$(cat "$TMP/license.json" 2>/dev/null | tr -d '\r\n' || true)"
    LC_EN="$(printf '%s' "$LC_JSON" | sed -n 's/.*"enabled"[[:space:]]*:[[:space:]]*\(true\|false\).*/\1/p' | head -1)"
    if [ "$LC_CODE" = "404" ]; then
        pass "SVC-03" "社区版无 license 端点（HTTP 404）"
    elif [ "$LC_CODE" = "200" ] && [ "$LC_EN" = "true" ]; then
        LC_STATUS="$(printf '%s' "$LC_JSON" | sed -n 's/.*"status"[[:space:]]*:[[:space:]]*"\([A-Za-z_]*\)".*/\1/p' | head -1)"
        pass "SVC-03" "license 已启用（status=${LC_STATUS:-?}）"
    elif [ "$LC_CODE" = "200" ] && [ "$LC_EN" = "false" ]; then
        fail "SVC-03" "license 未启用（enabled=false）" \
             "ORGAUTH_LICENSE_ENABLED=true + 落盘 /etc/orgauth/license.json；对外发布不启用等于无期限无限席位"
    else
        fail "SVC-03" "无法读取 license/status（HTTP ${LC_CODE}）" "确认 nginx 已反代 /api/v1/license 到 org:${ORG_PORT}"
    fi
else
    warn "SVC-03" "缺 curl，未验证 license" "安装 curl 后重跑"
fi

# 演示提示：非空 = 在登录页公告"这是演示环境"
if need_cmd curl; then
    BR_CODE="$(curl_code "$TMP/branding.json" "${HTTPS_URL}/api/v1/system/branding" -k)"
    if [ "$BR_CODE" = "200" ]; then
        BR_JSON="$(cat "$TMP/branding.json" 2>/dev/null | tr -d '\r\n' || true)"
        DEMO_NOTICE="$(printf '%s' "$BR_JSON" | sed -n 's/.*"demo_notice"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -1)"
        if [ -n "$DEMO_NOTICE" ]; then
            warn "SVC-04" "demo_notice 非空：「$(printf '%s' "$DEMO_NOTICE" | cut -c1-40)」" \
                 "公网演示可接受（必须与 demo-reset 任务成对）；生产必须 ORGAUTH_BRAND_DEMO_NOTICE=\"\""
        else
            pass "SVC-04" "demo_notice 为空（生产正确默认）"
        fi
    else
        warn "SVC-04" "branding 不可读（HTTP ${BR_CODE}）" "该接口免鉴权，读不到说明 nginx 前缀或 authz 异常"
    fi
fi

# demo-reset 定时任务：生产不得存在
RESET_HITS=""
[ -e /etc/cron.d/orgauth-demo-reset ] && RESET_HITS="${RESET_HITS}/etc/cron.d/orgauth-demo-reset "
if need_cmd systemctl; then
    systemctl is-enabled orgauth-demo-reset.timer >/dev/null 2>&1 && RESET_HITS="${RESET_HITS}orgauth-demo-reset.timer "
fi
CRON_TXT="$(crontab -l 2>/dev/null || true)"
printf '%s' "$CRON_TXT" | grep -q 'demo-reset' && RESET_HITS="${RESET_HITS}crontab "
if [ -n "$RESET_HITS" ]; then
    warn "SVC-05" "检测到演示重置任务：${RESET_HITS}" \
         "生产/客户环境必须删除（rm /etc/cron.d/orgauth-demo-reset + systemctl disable --now orgauth-demo-reset.timer）；演示环境保留需配 demo_notice"
else
    pass "SVC-05" "未安装 demo-reset 定时任务"
fi

# -----------------------------------------------------------------------------
# 9. 系统：SSH / 防火墙 / fail2ban / 补丁
# -----------------------------------------------------------------------------
say "6/7 系统（SYS）"

SSHD_FILES="/etc/ssh/sshd_config"
for f in /etc/ssh/sshd_config.d/*.conf; do
    [ -r "$f" ] && SSHD_FILES="$SSHD_FILES $f"
done
if [ -r /etc/ssh/sshd_config ]; then
    PASS_AUTH="$(awk 'tolower($1)=="passwordauthentication"{v=tolower($2)} END{print v}' $SSHD_FILES 2>/dev/null)"
    if [ "$PASS_AUTH" = "no" ]; then
        pass "SYS-01" "SSH 已禁密码登录（仅密钥）"
    elif [ "$PASS_AUTH" = "yes" ]; then
        warn "SYS-01" "SSH 仍允许密码登录" "sshd_config.d/99-orgauth.conf: PasswordAuthentication no；否则每天上万次爆破"
    else
        warn "SYS-01" "SSH PasswordAuthentication 未显式设置（默认 yes）" "显式写 PasswordAuthentication no 并 sshd -t 校验"
    fi

    ROOT_LOGIN="$(awk 'tolower($1)=="permitrootlogin"{v=tolower($2)} END{print v}' $SSHD_FILES 2>/dev/null)"
    case "$ROOT_LOGIN" in
        no) pass "SYS-02" "SSH 禁止 root 直登" ;;
        prohibit-password|without-password) pass "SYS-02" "SSH root 仅密钥登录（${ROOT_LOGIN}）" ;;
        yes) warn "SYS-02" "SSH 允许 root 口令登录" "PermitRootLogin no；用普通账号 sudo" ;;
        *)   warn "SYS-02" "SSH PermitRootLogin 未显式设置" "显式写 PermitRootLogin no" ;;
    esac
else
    warn "SYS-01" "读不到 /etc/ssh/sshd_config" "手工确认 PasswordAuthentication no / PermitRootLogin no"
fi

FW_ON=0
if need_cmd firewall-cmd && systemctl is-active firewalld >/dev/null 2>&1; then
    FW_ON=1
    PORTS_OPEN="$(firewall-cmd --list-ports 2>/dev/null | tr '\n' ' ')"
    pass "SYS-03" "firewalld 运行中（开放：${PORTS_OPEN:-无}）"
elif need_cmd ufw && ufw status 2>/dev/null | grep -qi 'Status: active'; then
    FW_ON=1
    pass "SYS-03" "ufw 运行中"
elif need_cmd systemctl && systemctl is-active iptables >/dev/null 2>&1; then
    FW_ON=1
    pass "SYS-03" "iptables 服务运行中"
else
    warn "SYS-03" "本机防火墙未启用" "systemctl enable --now firewalld；至少保证安全组是最小开放（22 限来源、80/443、其余全关）"
fi
[ "$FW_ON" -eq 1 ] || printf '         → 若完全依赖云安全组，请提交安全组截图作为放行证据\n'

if need_cmd systemctl && systemctl is-active fail2ban >/dev/null 2>&1; then
    pass "SYS-04" "fail2ban 运行中"
elif [ -d /etc/fail2ban ]; then
    warn "SYS-04" "fail2ban 已安装但未运行" "systemctl enable --now fail2ban；jail 配 sshd + orgauth-login"
else
    warn "SYS-04" "未安装 fail2ban" "建议装：被撞库/被扫时自动封 IP（见加固清单 §1.7）"
fi

if [ -e /var/run/reboot-required ]; then
    warn "SYS-05" "系统提示需要重启（/var/run/reboot-required）" "计划窗口重启；演示期也要按月打安全补丁"
elif need_cmd needs-restarting; then
    if needs-restarting -r >/dev/null 2>&1; then
        pass "SYS-05" "无需重启的待生效更新（needs-restarting）"
    else
        warn "SYS-05" "有内核/关键库更新待重启（needs-restarting）" "计划窗口重启；演示期也要按月打安全补丁"
    fi
else
    warn "SYS-05" "无法确认是否有待重启的安全更新" "RHEL 系：dnf install -y dnf-utils 后 needs-restarting -r；Debian 系看 /var/run/reboot-required"
fi

# -----------------------------------------------------------------------------
# 10. 汇总
# -----------------------------------------------------------------------------
say "7/7 汇总"

printf '%-7s %-9s %s\n' "RESULT" "ID" "CHECK"
printf '%-7s %-9s %s\n' "------" "--------" "----------------------------------------"
awk -F'\t' '{printf "%-7s %-9s %s\n", $1, $2, $3}' "$ROWS"

printf '\n  合计：PASS %d / WARN %d / FAIL %d\n' "$PASS" "$WARN" "$FAIL"

if [ "$FAIL" -gt 0 ]; then
    printf '\n%s  判定：不得上线（存在 FAIL 项）%s\n' "$C_RED" "$C_OFF"
    printf '  必须逐条修完（见 platform/docs/部署/云上安全加固清单_v1.0.md）：\n'
    printf '%s' "$FAIL_HINTS"
    printf '\n  修完重跑本脚本，FAIL 归零后再跑 bash platform/deploy/verify-linux.sh\n'
    exit 1
fi

if [ "$WARN" -gt 0 ]; then
    printf '\n%s  判定：可上线，但 %d 项 WARN 必须逐条确认并记录%s\n' "$C_YEL" "$WARN" "$C_OFF"
    printf '  （演示环境 demo_notice 非空、SSH 允许密码登录等，属于"知道并接受"，不是"忽略"）\n'
fi
printf '\n%s  判定：无 FAIL，安全基线通过%s\n' "$C_GRN" "$C_OFF"
exit 0
