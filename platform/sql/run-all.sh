#!/usr/bin/env bash
# =============================================================================
# OrgAuth· Linux 版迁移运行器（run-all.sh）
#
# 依赖：bash ≥ 4.0、PostgreSQL 客户端 psql（本脚本不调用 git）
#
# 与 platform/sql/run-all.ps1 **语义等价**（同一份 V*.sql、同一套判定，不是照抄实现）：
#   · 按 V*.sql 自然序（sort -V）执行，任一失败立即停止并打印失败文件名；
#   · 每成功执行一个 V 文件，向 orgauth_core.schema_migration 写一行台账；
#     写入语句固定为 INSERT ... ON CONFLICT (version) DO NOTHING（幂等）；
#   · V34 之前台账表还不存在：此时跳过写入并把已成功的版本记在内存里，
#     等台账表出现（V34 建表）后一次性补登——否则 V1..V33 永远缺台账；
#   · 写台账失败只告警、不中断迁移（台账缺失最终由孤儿检查以退出码 3 暴露）；
#   · 末尾做"目录 vs 台账"孤儿检查，再执行 checks/verify.sql，按行尾判定 FAIL。
#
# 为什么部署脚本必须调用本脚本、不能自己写 psql 循环：
#   自己循环只执行 DDL，不写台账。Linux 装完的库台账 0 行，db-inventory 会
#   判成"落后"；而重跑一次本脚本即可自动补齐台账（ON CONFLICT DO NOTHING）。
#
# 退出码（与 run-all.ps1 / db-inventory.ps1 对齐）：
#   0   全部成功：迁移执行完 + 台账齐平 + verify 全 PASS
#   2   迁移失败：psql 非 0、文件缺失、文件名无法解析版本号（已停止）
#   3   孤儿/台账落后：目录里有 V*.sql，但台账里没有对应版本（含台账表不存在）
#   4   verify 未通过：存在行尾 "| FAIL"，或一行 PASS 都没解析到，或查询执行失败
#   64  用法/参数错误
#
# 用法：
#   ./run-all.sh --host 127.0.0.1 --port 5432 --db orgauth --user orgauth_migrator \
#                --password '******' [--psql /usr/pgsql-16/bin/psql] [--skip-verify]
#   口令也可由环境变量 PGPASSWORD 提供（--password 优先）。
#   密码建议走 PGPASSWORD，避免出现在 ps/history 里。
#
# 前置：run-all.sh 不自动 createdb；请先建库并确认连接账号有建对象权限。
# 兼容：bash 4.2+（CentOS 7 自带 4.2）、GNU coreutils（sort -V）。
# =============================================================================

set -u -o pipefail

PROG='run-all.sh'
SQL_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
VERIFY_SQL="$SQL_DIR/checks/verify.sql"

HOST=''
PORT='5432'
DB=''
DBUSER=''
PASSWORD="${PGPASSWORD:-}"
PSQL_BIN="${PSQL:-psql}"
SKIP_VERIFY=0

usage() {
    cat <<EOF
用法: $PROG --host <host> [--port 5432] --db <database> --user <role> [--password <pwd>] [--psql <path>] [--skip-verify]

  --host       数据库主机（必填）
  --port       端口，默认 5432
  --db         数据库名（必填）
  --user       迁移账号（必填）
  --password   口令；缺省读环境变量 PGPASSWORD
  --psql       psql 可执行文件路径/包装脚本，默认取 PATH 里的 psql
  --skip-verify  跳过末尾 checks/verify.sql（仅排障用，正常部署不要跳）

退出码: 0 成功 / 2 迁移失败 / 3 台账落后 / 4 verify 未通过 / 64 参数错误
EOF
}

die() {
    local code="$1"; shift
    printf '\n\033[1;31m[FAIL] %s\033[0m\n' "$*" >&2
    exit "$code"
}

warn() {
    printf '\033[1;33m[WARN] %s\033[0m\n' "$*" >&2
}

# ---------------------------------------------------------------------------
# 参数解析
# ---------------------------------------------------------------------------
while [ "$#" -gt 0 ]; do
    case "$1" in
        --host)      [ "$#" -ge 2 ] || die 64 "--host 缺少参数值"; HOST="$2"; shift 2 ;;
        --port)      [ "$#" -ge 2 ] || die 64 "--port 缺少参数值"; PORT="$2"; shift 2 ;;
        --db|--dbname) [ "$#" -ge 2 ] || die 64 "--db 缺少参数值"; DB="$2"; shift 2 ;;
        --user)      [ "$#" -ge 2 ] || die 64 "--user 缺少参数值"; DBUSER="$2"; shift 2 ;;
        --password)  [ "$#" -ge 2 ] || die 64 "--password 缺少参数值"; PASSWORD="$2"; shift 2 ;;
        --psql)      [ "$#" -ge 2 ] || die 64 "--psql 缺少参数值"; PSQL_BIN="$2"; shift 2 ;;
        --skip-verify) SKIP_VERIFY=1; shift ;;
        -h|--help)   usage; exit 0 ;;
        *)           usage >&2; die 64 "未知参数：$1" ;;
    esac
done

[ -n "$HOST" ]   || { usage >&2; die 64 "缺少 --host"; }
[ -n "$DB" ]     || { usage >&2; die 64 "缺少 --db"; }
[ -n "$DBUSER" ] || { usage >&2; die 64 "缺少 --user"; }
[ -n "$PASSWORD" ] || { usage >&2; die 64 "缺少口令：请用 --password 或环境变量 PGPASSWORD"; }
[[ "$PORT" =~ ^[0-9]+$ ]] || die 64 "--port 必须是数字：$PORT"

if [[ "$PSQL_BIN" == */* ]]; then
    [ -x "$PSQL_BIN" ] || die 2 "psql 不存在或不可执行：$PSQL_BIN"
else
    command -v "$PSQL_BIN" >/dev/null 2>&1 || die 2 "PATH 中找不到 psql：$PSQL_BIN（可用 --psql 指定绝对路径）"
fi

# 只在当前进程内生效，不落盘、不打印
export PGPASSWORD="$PASSWORD"
export PGCLIENTENCODING='UTF8'

CONN_ARGS=( -h "$HOST" -p "$PORT" -U "$DBUSER" -d "$DB" )

# ---------------------------------------------------------------------------
# 迁移清单：目录里的 V*.sql，按版本号自然序（V1 < V2 < V10 < V34）
# 不再维护手写清单——目录即事实，从根上消除"文件在、清单漏"的孤儿。
# ---------------------------------------------------------------------------
shopt -s nullglob
_abs_files=( "$SQL_DIR"/V*.sql )
shopt -u nullglob

[ "${#_abs_files[@]}" -gt 0 ] || die 2 "目录中没有 V*.sql：$SQL_DIR"

FILES=()
while IFS= read -r _name; do
    [ -n "$_name" ] && FILES+=( "$_name" )
done < <(
    for _p in "${_abs_files[@]}"; do printf '%s\n' "${_p##*/}"; done |
        sort -V 2>/dev/null || true
)

[ "${#FILES[@]}" -gt 0 ] || die 2 "迁移文件排序失败（需要 GNU sort 的 -V 支持）"

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/orgauth-runall.XXXXXX")" || die 2 "mktemp 失败"
cleanup() { rm -rf "$TMP_DIR"; }
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# ---------------------------------------------------------------------------
# 台账辅助
#
# 语义与 run-all.ps1 一致：version 取文件名前缀（V31），filename 记实际文件名，
# applied_by 固定为 'run-all.sh'（便于区分 Windows / Linux 两条入口）。
# ---------------------------------------------------------------------------
LEDGER_READY=0
PENDING=()   # 元素格式 "Vxx|文件名"，台账表可用后按顺序补登

ledger_exists() {
    local out
    out="$("$PSQL_BIN" -X -q -t -A -v ON_ERROR_STOP=1 "${CONN_ARGS[@]}" \
        -c "SELECT to_regclass('orgauth_core.schema_migration') IS NOT NULL;" 2>/dev/null)" || return 1
    case "$(printf '%s' "$out" | tr -d '[:space:]')" in
        t|true|1) return 0 ;;
        *)        return 1 ;;
    esac
}

ledger_insert() {
    local file="$1" ver="$2" safe_file sql out rc
    safe_file="${file//\'/\'\'}"
    sql="INSERT INTO orgauth_core.schema_migration (version, filename, applied_by) VALUES ('$ver', '$safe_file', 'run-all.sh') ON CONFLICT (version) DO NOTHING;"

    out="$("$PSQL_BIN" -X -q -v ON_ERROR_STOP=1 "${CONN_ARGS[@]}" -c "$sql" 2>&1)"
    rc=$?
    if [ "$rc" -eq 0 ]; then
        printf '  [ledger] %s 已登记\n' "$ver"
        return 0
    fi
    # 写台账失败不中断迁移（要求）：只告警；缺行由末尾孤儿检查以 exit 3 暴露。
    warn "台账写入失败（不中断迁移）：$ver（psql exit=$rc）"
    printf '%s\n' "$out" | tail -n 3 | sed 's/^/      /' >&2
    return 1
}

# 台账表出现后，按执行顺序把先前跳过的版本一次补齐
flush_pending() {
    [ "${#PENDING[@]}" -gt 0 ] || return 0
    local item ver file
    for item in "${PENDING[@]}"; do
        ver="${item%%|*}"
        file="${item#*|}"
        ledger_insert "$file" "$ver" || true
    done
    PENDING=()
}

# ---------------------------------------------------------------------------
# 顺序执行
# ---------------------------------------------------------------------------
printf '\033[1;36m============================================================\033[0m\n'
printf '\033[1;36m OrgAuth DDL 迁移 · Linux 运行器（%d 个 V 文件）\033[0m\n' "${#FILES[@]}"
printf '\033[1;36m 目标：%s@%s:%s/%s\033[0m\n' "$DBUSER" "$HOST" "$PORT" "$DB"
printf '\033[1;36m============================================================\033[0m\n'

_i=0
for f in "${FILES[@]}"; do
    _i=$((_i + 1))
    path="$SQL_DIR/$f"

    # 版本号必须能从文件名解析，否则台账写不进去（提前失败，不跑到一半）
    ver="${f%%__*}"
    [[ "$ver" =~ ^V[0-9]+$ ]] || die 2 "无法从文件名解析版本号：$f"

    printf '\n[%d/%d] %s\n' "$_i" "${#FILES[@]}" "$f"

    # psql 的 NOTICE 走 stderr，不能当失败；只以退出码判定。
    # 成功时输出折叠到日志（保持部署日志干净），失败时完整回放。
    _log="$TMP_DIR/migrate.log"
    "$PSQL_BIN" -X -q -v ON_ERROR_STOP=1 "${CONN_ARGS[@]}" -f "$path" >"$_log" 2>&1
    _rc=$?
    if [ "$_rc" -ne 0 ]; then
        printf '\n\033[1;31m============================================================\033[0m\n' >&2
        printf '\033[1;31m [FAIL] 迁移失败，已停止（psql exit=%s）\033[0m\n' "$_rc" >&2
        printf '\033[1;31m 失败文件：%s\033[0m\n' "$path" >&2
        printf '\033[1;31m============================================================\033[0m\n' >&2
        tail -n 40 "$_log" | sed 's/^/  /' >&2
        exit 2
    fi

    # 先记为待登记，再尝试写：台账表在 V34 之前不存在，能写时整批补登。
    PENDING+=( "$ver|$f" )
    if [ "$LEDGER_READY" -eq 1 ] || ledger_exists; then
        LEDGER_READY=1
        flush_pending
    fi
done

printf '\n\033[1;32m[OK] 迁移执行完毕：%d 个文件\033[0m\n' "${#FILES[@]}"

# ---------------------------------------------------------------------------
# 孤儿检查：目录里有、台账里没有 → 退出码 3
#
# 与 run-all.ps1 的一致性校验同语义。台账表不存在时按"全部落后"处理：
# 那正是"Linux 装完台账 0 行"的现场，必须显式失败，不能假绿。
# ---------------------------------------------------------------------------
if ! ledger_exists; then
    {
        printf '\n\033[1;31m============================================================\033[0m\n'
        printf '\033[1;31m [FAIL] 台账表 orgauth_core.schema_migration 不存在\033[0m\n'
        printf '\033[1;31m 目录中的 %d 个迁移全部视为未登记（台账落后）\033[0m\n' "${#FILES[@]}"
        printf '\033[1;31m 常见原因：部署包缺少 V34__schema_migration.sql（运行器靠 V34 建表）\033[0m\n'
        printf '\033[1;31m============================================================\033[0m\n'
    } >&2
    exit 3
fi

_ledger_out="$("$PSQL_BIN" -X -q -t -A -v ON_ERROR_STOP=1 "${CONN_ARGS[@]}" \
    -c "SELECT version FROM orgauth_core.schema_migration ORDER BY version;" 2>"$TMP_DIR/ledger.err")"
_ledger_rc=$?
if [ "$_ledger_rc" -ne 0 ]; then
    warn "读取迁移台账失败（psql exit=$_ledger_rc）"
    tail -n 5 "$TMP_DIR/ledger.err" | sed 's/^/      /' >&2
    die 3 "无法判定台账是否齐平"
fi

declare -A _applied=()
while IFS= read -r _v; do
    _v="$(printf '%s' "$_v" | tr -d '[:space:]')"
    [ -n "$_v" ] && _applied["$_v"]=1
done <<< "$_ledger_out"

MISSING=()
for f in "${FILES[@]}"; do
    ver="${f%%__*}"
    if [ -z "${_applied[$ver]+x}" ]; then
        MISSING+=( "$ver ($f)" )
    fi
done

if [ "${#MISSING[@]}" -gt 0 ]; then
    {
        printf '\n\033[1;31m============================================================\033[0m\n'
        printf '\033[1;31m [FAIL] 台账落后：目录里有、台账里没有的迁移\033[0m\n'
        for m in "${MISSING[@]}"; do printf '\033[1;31m   - %s\033[0m\n' "$m"; done
        printf '\033[1;31m 该库台账不完整。确认上述文件已成功执行后重跑本脚本（幂等）即可补齐。\033[0m\n'
        printf '\033[1;31m============================================================\033[0m\n'
    } >&2
    exit 3
fi

# 台账里有、目录里已不存在的版本：不阻断，只提示（可能是误删迁移文件）
# 注意：bash < 4.4 在 set -u 下展开空数组会报 unbound variable，这里先判空。
_extra=''
if [ "${#_applied[@]}" -gt 0 ]; then
    for _v in "${!_applied[@]}"; do
        _found=0
        for f in "${FILES[@]}"; do
            [ "${f%%__*}" = "$_v" ] && { _found=1; break; }
        done
        [ "$_found" -eq 0 ] && _extra="$_extra $_v"
    done
fi
if [ -n "$_extra" ]; then
    warn "台账含目录中已不存在的版本：$_extra（不阻断，建议核对是否误删迁移文件）"
fi
printf '\033[1;32m[check] 台账与目录一致（%d 个版本）\033[0m\n' "${#FILES[@]}"

# ---------------------------------------------------------------------------
# 验收：checks/verify.sql
#
# 结论列在行尾是 "| PASS" / "| FAIL"（没有尾随竖线），且 psql 可能补尾随空白。
# 因此必须**行尾锚定**：`\|[[:space:]]*FAIL[[:space:]]*$`。
# 反例（会假绿）：`grep '| FAIL '` —— 依赖尾随空格，实际永远匹配不到。
# ---------------------------------------------------------------------------
if [ "$SKIP_VERIFY" -eq 1 ]; then
    warn "已跳过 checks/verify.sql（--skip-verify），本次结果不作为验收依据"
else
    [ -f "$VERIFY_SQL" ] || die 4 "缺少验收脚本：$VERIFY_SQL"
    printf '\n\033[1;36m---- checks/verify.sql（结构验收，期望全部 PASS）----\033[0m\n'

    _vout="$TMP_DIR/verify.out"
    "$PSQL_BIN" -X -v ON_ERROR_STOP=1 "${CONN_ARGS[@]}" -f "$VERIFY_SQL" >"$_vout" 2>&1
    _rc=$?
    if [ "$_rc" -ne 0 ]; then
        tail -n 40 "$_vout" | sed 's/^/  /' >&2
        die 4 "checks/verify.sql 执行失败（psql exit=$_rc）"
    fi

    _passes="$(grep -cE '\|[[:space:]]*PASS[[:space:]]*$' "$_vout" || true)"
    _fails="$(grep -cE '\|[[:space:]]*FAIL[[:space:]]*$' "$_vout" || true)"
    _passes="${_passes:-0}"
    _fails="${_fails:-0}"

    # 展示结论行（最多 80 行，避免刷屏）
    grep -E '\|[[:space:]]*(PASS|FAIL)[[:space:]]*$' "$_vout" | tail -n 80 | sed 's/^/  /' || true

    if [ "$_fails" -gt 0 ]; then
        printf '\n\033[1;31m[FAIL] 结构校验有 %s 项 FAIL（明细见上）\033[0m\n' "$_fails" >&2
        exit 4
    fi
    if [ "$_passes" -eq 0 ]; then
        # 一行结论都没解析到 = 查询本身有问题（或输出格式变了），不能当通过
        tail -n 40 "$_vout" | sed 's/^/  /' >&2
        die 4 "结构校验没有解析到任何 PASS 结论行（verify.sql 可能未真正执行）"
    fi
    printf '\033[1;32m[check] 结构校验 %s 项全部 PASS\033[0m\n' "$_passes"
fi

printf '\n\033[1;32m[完成] OrgAuth DDL 迁移结束（%s）\033[0m\n' "$DB"
exit 0
