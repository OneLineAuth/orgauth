#!/usr/bin/env bash
# =============================================================================
# AI 能力 · 验收 B（as_of 生效）——Linux / 部署环境版本
#
# 与同目录 asof-acceptance.ps1 语义一致，四处断言完全相同：
#   ① as_of = 拆分前一天 → 含旧部门
#   ② as_of = 拆分后一天 → 只有新部门
#   ③ 不传 as_of        → 与 ② 一致（改造前行为）
#   ④ as_of = 未来      → 400 + TS-COM-9001 + data.reason=AS_OF_IN_FUTURE
#
# 夹具由 fixture.sql 造出（独立租户 T-ASOF-DEMO，不碰既有数据），可反复执行。
#
# 用法：
#   ./asof-acceptance.sh \
#     --base-url http://127.0.0.1:18084 \
#     --db-host 127.0.0.1 --db-port 5432 --db orgauth --db-user postgres
#
# 口令从环境变量取（不出现在 ps/history）：PGPASSWORD='******' ./asof-acceptance.sh ...
# =============================================================================
set -euo pipefail

BASE_URL="${AUTHZ_BASE_URL:-http://127.0.0.1:18084}"
PSQL="${PSQL:-psql}"
PGHOST="${PGHOST:-127.0.0.1}"
PGPORT="${PGPORT:-5432}"
PGDATABASE="${PGDATABASE:-orgauth}"
PGUSER="${PGUSER:-postgres}"
SPLIT_AT="${SPLIT_AT:-}"

while [ $# -gt 0 ]; do
  case "$1" in
    --base-url) BASE_URL="$2"; shift 2 ;;
    --psql)     PSQL="$2"; shift 2 ;;
    --db-host)  PGHOST="$2"; shift 2 ;;
    --db-port)  PGPORT="$2"; shift 2 ;;
    --db)       PGDATABASE="$2"; shift 2 ;;
    --db-user)  PGUSER="$2"; shift 2 ;;
    --split-at) SPLIT_AT="$2"; shift 2 ;;
    -h|--help)  sed -n '2,22p' "$0"; exit 0 ;;
    *) echo "未知参数：$1" >&2; exit 64 ;;
  esac
done

if [ -z "$SPLIT_AT" ]; then
  SPLIT_AT="$(date -u -d '-30 days' +%Y-%m-%dT%H:%M:%SZ)"
fi

# GNU date：把 ISO 时刻折成 epoch，再 ±1 天，避免依赖各平台的相对时间解析差异
split_epoch="$(date -u -d "$SPLIT_AT" +%s)"
BEFORE="$(date -u -d "@$((split_epoch - 86400))" +%Y-%m-%dT%H:%M:%SZ)"
AFTER="$(date -u -d "@$((split_epoch + 86400))" +%Y-%m-%dT%H:%M:%SZ)"
FUTURE="$(date -u -d "@$(( $(date -u +%s) + 86400 ))" +%Y-%m-%dT%H:%M:%SZ)"

TENANT="T-ASOF-DEMO"
PARTY="P-ASOF"
ACTION="asof_demo:read"
VIEW="ASOF"
DIR="$(cd "$(dirname "$0")" && pwd)"

echo
echo "=== AI 能力 · 验收 B（as_of 生效） ==="
echo "split_at = $SPLIT_AT   as_of(前) = $BEFORE   as_of(后) = $AFTER"

# ------------------------------------------------------------------ 夹具
echo "--- 重建夹具（$TENANT）..."
"$PSQL" -w -h "$PGHOST" -p "$PGPORT" -U "$PGUSER" -d "$PGDATABASE" \
  -v ON_ERROR_STOP=1 -v "split_at=$SPLIT_AT" -q -f "$DIR/fixture.sql"

# ------------------------------------------------------------------ 调用
URL="$BASE_URL/api/v1/visible-orgs?party_id=$PARTY&action=$ACTION&view_code=$VIEW"

# 参数：完整 URL；输出：全局 STATUS / BODY
call_api() {
  local tmp; tmp="$(mktemp)"
  STATUS="$(curl -sS -o "$tmp" -w '%{http_code}' -H "X-Tenant-Id: $TENANT" -H 'Accept: application/json' "$1")"
  BODY="$(cat "$tmp")"
  rm -f "$tmp"
}

ids_of() {
  printf '%s' "$1" | sed -n 's/.*"org_unit_ids":\[\([^]]*\)\].*/\1/p' | tr -d '"'
}

pass=0; fail=0
report() { # $1 编号 $2 场景 $3 实际 $4 期望 $5 是否通过
  if [ "$5" = "1" ]; then
    echo "[PASS] $1 $2"; pass=$((pass + 1))
  else
    echo "[FAIL] $1 $2"; fail=$((fail + 1))
  fi
  echo "      HTTP $STATUS   实际: $3"
  echo "      期望: $4"
  echo "      原始: $BODY"
}

call_api "$URL&as_of=$BEFORE"
got="$(ids_of "$BODY")"
[ "$STATUS" = "200" ] && [ "$got" = "OU_ASOF_ROOT,OU_ASOF_DEPT_OLD,OU_ASOF_SUB1" ] && ok=1 || ok=0
report "①" "as_of=$BEFORE（拆分前）" "$got" "OU_ASOF_ROOT,OU_ASOF_DEPT_OLD,OU_ASOF_SUB1" "$ok"
ids_before="$got"

call_api "$URL&as_of=$AFTER"
got="$(ids_of "$BODY")"
[ "$STATUS" = "200" ] && [ "$got" = "OU_ASOF_ROOT,OU_ASOF_DEPT1,OU_ASOF_DEPT2" ] && ok=1 || ok=0
report "②" "as_of=$AFTER（拆分后）" "$got" "OU_ASOF_ROOT,OU_ASOF_DEPT1,OU_ASOF_DEPT2" "$ok"
ids_after="$got"

call_api "$URL"
got="$(ids_of "$BODY")"
[ "$STATUS" = "200" ] && [ "$got" = "$ids_after" ] && ok=1 || ok=0
report "③" "不传 as_of（两轴取 now）" "$got" "与 ② 一致" "$ok"

call_api "$URL&as_of=$FUTURE"
code="$(printf '%s' "$BODY" | sed -n 's/.*"code":"\([^"]*\)".*/\1/p')"
reason="$(printf '%s' "$BODY" | sed -n 's/.*"reason":"\([^"]*\)".*/\1/p')"
[ "$STATUS" = "400" ] && [ "$code" = "TS-COM-9001" ] && [ "$reason" = "AS_OF_IN_FUTURE" ] && ok=1 || ok=0
report "④" "as_of=$FUTURE（未来）" "code=$code reason=$reason" "400 + TS-COM-9001 + AS_OF_IN_FUTURE" "$ok"

echo
if [ "$fail" -eq 0 ]; then
  echo "验收 B：4/4 PASS"
  exit 0
fi
echo "验收 B：$((pass + fail))/4 中 $fail 失败"
exit 1
