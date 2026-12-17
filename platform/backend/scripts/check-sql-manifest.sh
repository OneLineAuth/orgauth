#!/usr/bin/env bash
# =============================================================================
# CI 检查：platform/sql 的迁移脚本 与 父 POM 的打包清单必须一致
#
# 为什么需要它：
#   Flyway 的 locations 是 classpath:db/platform，内容完全由父 POM
#   maven-resources-plugin（execution: copy-platform-sql）的 <includes> 决定。
#   加了 V9__guards.sql 却忘了改清单 → 本地 mvn 一切正常、jar 里没有该文件，
#   部署到新环境才会"少表少约束"，属于最典型的静默失败。
#
# 判定规则（双向）：
#   1) includes 里列的每个文件，platform/sql 下必须存在；        否则 FAIL
#   2) platform/sql 根目录每个 V*__*.sql（非递归），必须在清单里；否则 FAIL
#   3) 条数必须相等（作为 1/2 之外的冗余断言，防止解析漏项）。
#
# 注意：platform/sql 下若仍留有历史遗留脚本（V0__extensions.sql、V2__rls.sql、
#       V3__seed.sql，schema 为 org/core 的旧版），本检查会如实报 FAIL ——
#       这是预期信号：旧脚本应由 DDL 组删除，不能靠白名单掩盖。
#
# 用法： bash platform/backend/scripts/check-sql-manifest.sh
# 退出码：0 = 一致；1 = 不一致（CI 直接失败）
# =============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BACKEND_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
PLATFORM_DIR="$(cd "${BACKEND_DIR}/.." && pwd)"
SQL_DIR="${PLATFORM_DIR}/sql"
POM_FILE="${BACKEND_DIR}/pom.xml"

[[ -d "${SQL_DIR}" ]] || { echo "FAIL: 找不到 DDL 目录 ${SQL_DIR}"; exit 1; }
[[ -f "${POM_FILE}" ]] || { echo "FAIL: 找不到父 POM ${POM_FILE}"; exit 1; }

# 实际脚本（只取 sql 根目录，不递归：各 schema 目录是旧版遗留，不在打包清单内）
actual="$(find "${SQL_DIR}" -maxdepth 1 -type f -name 'V[0-9]*__*.sql' -printf '%f\n' | sort)"

# 清单（父 POM 中 copy-platform-sql 的 includes）
listed="$(grep -o '<include>V[0-9][^<]*\.sql</include>' "${POM_FILE}" \
          | sed -e 's/<[^>]*>//g' | tr -d '[:space:]' | sort)"

actual_count="$(printf '%s\n' "${actual}" | grep -c . || true)"
listed_count="$(printf '%s\n' "${listed}" | grep -c . || true)"

echo "platform/sql 实际迁移文件（根目录）：${actual_count}"
echo "父 POM includes 清单：${listed_count}"

# 1) 清单里列了但磁盘上没有
missing_on_disk="$(comm -13 <(printf '%s\n' "${actual}") <(printf '%s\n' "${listed}") || true)"
if [[ -n "${missing_on_disk}" ]]; then
    echo "FAIL: 清单中列出但 platform/sql 下不存在："
    printf '  - %s\n' ${missing_on_disk}
fi

# 2) 磁盘上有但清单没列
missing_in_pom="$(comm -23 <(printf '%s\n' "${actual}") <(printf '%s\n' "${listed}") || true)"
if [[ -n "${missing_in_pom}" ]]; then
    echo "FAIL: 迁移文件存在但未加入打包清单（部署时会静默缺失）："
    printf '  - %s\n' ${missing_in_pom}
fi

# 3) 条数相等（冗余断言）
if [[ "${actual_count}" -ne "${listed_count}" ]]; then
    echo "FAIL: 条数不一致 actual=${actual_count} listed=${listed_count}"
fi

if [[ -n "${missing_on_disk}" || -n "${missing_in_pom}" || "${actual_count}" -ne "${listed_count}" ]]; then
    echo "提示：新增迁移时请同步修改 platform/backend/pom.xml 的 copy-platform-sql includes。"
    exit 1
fi

echo "OK: DDL 打包清单与 platform/sql 一致。"
