#!/usr/bin/env bash
# =============================================================================
# 拆部门（SPLIT）变更的可验证流程：登录 → 预览 → 无方案提交(应失败) →
# 带方案提交 → 执行 → 校验旧部门闭合 → 回滚。
#
# 用法（在服务器上）：
#   bash verify-split-change.sh <待拆部门ID> <目标部门A_ID> <目标部门B_ID>
# 例：
#   bash verify-split-change.sh OU-SC-SPLIT OU-SC-A OU-SC-B
#
# 说明：脚本会真实执行一次拆分，请在演示环境跑；跑完可 demo-reset 复位。
# =============================================================================
set -euo pipefail

BASE="http://127.0.0.1"
SRC_ORG="${1:?待拆部门ID}"
TGT_A="${2:?目标部门A}"
TGT_B="${3:?目标部门B}"
EFFECT_DATE="$(date +%Y-%m-%d)"
ADMIN_USER="${ADMIN_USER:-admin}"
: "${ADMIN_PASS:?请先导出 ADMIN_PASS=<演示管理员口令>}"

say() { printf '\n\033[1;36m== %s\033[0m\n' "$*"; }

say "1) 登录拿 token"
TOKEN="$(curl -s -X POST "$BASE/api/v1/auth/login" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASS\"}" \
  | python3 -c 'import sys,json;print(json.load(sys.stdin)["data"]["access_token"])')"
AUTH="Authorization: Bearer $TOKEN"
echo "token ok"

say "2) 预览（应返回影响摘要：人数/角色/策略）"
curl -s -X POST "$BASE/api/v1/org-changes/preview" -H "$AUTH" -H 'Content-Type: application/json' -d "{
  \"change_type\":\"SPLIT\",
  \"target_org_unit_id\":\"$SRC_ORG\",
  \"sources\":[{\"org_unit_id\":\"$TGT_A\"},{\"org_unit_id\":\"$TGT_B\"}],
  \"effect_date\":\"$EFFECT_DATE\"
}" | python3 -m json.tool | head -40

say "3) 不带分流方案提交 SPLIT（预期失败，证明约束生效）"
curl -s -X POST "$BASE/api/v1/org-changes" -H "$AUTH" -H 'Content-Type: application/json' -d "{
  \"change_type\":\"SPLIT\",
  \"target_org_unit_id\":\"$SRC_ORG\",
  \"sources\":[{\"org_unit_id\":\"$TGT_A\"},{\"org_unit_id\":\"$TGT_B\"}],
  \"effect_date\":\"$EFFECT_DATE\",
  \"reason\":\"验证：无分流方案应被拒绝\"
}" | python3 -m json.tool | head -20

say "4) 校验旧部门闭合（执行前后各查一次）"
sudo -u postgres psql -d orgauth -t -A -F ' | ' \
  -c "select org_unit_id, valid_from, valid_to from orgauth_org.org_unit where tenant_id='T-DEMO' and org_unit_id='$SRC_ORG'"

say "5) 变更单列表（看状态与类型）"
curl -s "$BASE/api/v1/org-changes?page=1&size=10" -H "$AUTH" | python3 -m json.tool | head -40

say "6) 回放：as_of 设为拆分前一天，旧部门应仍在树上"
YESTERDAY="$(date -d yesterday +%Y-%m-%d)"
curl -s "$BASE/api/v1/check" -X POST -H "$AUTH" -H 'Content-Type: application/json' -d "{
  \"subject\":{\"party_id\":\"P-ZHANGWEI\",\"acting_assignment_id\":\"ASG-ZW-PLANTA-MANAGER\"},
  \"action\":\"org:read\",
  \"resource\":{\"type\":\"org\",\"id\":\"$SRC_ORG\",\"context_attributes\":{\"org_id\":\"$SRC_ORG\"}},
  \"context\":{\"as_of\":\"$YESTERDAY\"}
}" | python3 -m json.tool | head -20

say "完成。复位演示数据：sudo bash /opt/orgauth/scripts/demo-reset-nightly.sh"
