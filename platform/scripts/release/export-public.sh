#!/usr/bin/env bash
# =============================================================================
# OrgAuth · 公开仓库导出（Linux / macOS）
#
# 唯一来源：仓库根的 PUBLIC_PATHS.txt（受版本控制的清单）。
# 默认模式：只导出 `git ls-files` 里**已跟踪**的文件——未跟踪的本地残留不会进公开仓库。
# 无 git 模式（--no-git）：用于 "Download ZIP" / 已导出的公开树（没有 .git）。
#
# 依赖：bash ≥ 4.0、git ≥ 1.8.5（CentOS 7 默认 1.8.3 不支持 git -C，故脚本改用 cd &&）
#
# 用法：
#   bash platform/scripts/release/export-public.sh /tmp/orgauth-public
#   bash platform/scripts/release/export-public.sh --no-git /tmp/orgauth-public
#
# 明确不导出：
#   platform/docs/ 下未列入清单的目录   工作产物、内部评审、发布排期与商业思考
#   截图/                              工作截图
#   _tmp/、release/、.m2repo/          构建/临时产物
#   target/、node_modules/、dist/      构建产物
#   platform/deploy/bundle/、platform/backups/  本地产物
#   .githooks/                         内部提交流程
#
# 注意：
#   - 目标目录必须在源树之外，且必须为空目录或不存在（防止覆盖）；
#   - 本脚本**不会**在目标目录执行 `git init`，也不会 push。
# =============================================================================
set -euo pipefail

fail() { printf '[FAIL] %s\n' "$1" >&2; exit "${2:-2}"; }

no_git=0
target=''
for arg in "$@"; do
    case "$arg" in
        --no-git) no_git=1 ;;
        -*) fail "未知参数：$arg" 2 ;;
        *)
            if [ -z "$target" ]; then target="$arg"; else fail "只能指定一个目标目录" 2; fi
            ;;
    esac
done
[ -n "$target" ] || fail "用法：$0 [--no-git] <目标目录>" 2
target="${target%/}"
[ -n "$target" ] || fail "目标目录不能是根路径" 2

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"

if [ "$no_git" -eq 1 ]; then
    candidate="$(cd "$script_dir/../../.." && pwd -P)"
    if [ -f "$candidate/PUBLIC_PATHS.txt" ]; then
        repo_root="$candidate"
    else
        repo_root="$(pwd -P)"
    fi
    [ -f "$repo_root/PUBLIC_PATHS.txt" ] || fail "当前目录不是公开树根（缺 PUBLIC_PATHS.txt）：$repo_root" 3
else
    repo_root="$(cd "$script_dir" && git rev-parse --show-toplevel 2>/dev/null)" || fail "无法定位仓库根目录（需要 git；无 .git 时请用 --no-git）" 3
    repo_root="$(cd "$repo_root" && pwd -P)"
fi
manifest="$repo_root/PUBLIC_PATHS.txt"
[ -f "$manifest" ] || fail "缺少公开路径清单：$manifest" 3

# ------------------------------------------------------------------ 目标目录校验
mkdir -p "$(dirname "$target")" 2>/dev/null || true
target_parent="$(cd "$(dirname "$target")" && pwd -P)" || fail "目标父目录不可用：$(dirname "$target")" 2
target_abs="$target_parent/$(basename "$target")"

case "$target_abs/" in
    "$repo_root"/*) fail "目标目录必须在源树之外（否则会把导出写回工作仓库）：$target_abs" 2 ;;
esac

if [ -e "$target_abs" ]; then
    [ -d "$target_abs" ] || fail "目标已存在且不是目录：$target_abs" 2
    if [ -n "$(ls -A "$target_abs")" ]; then
        fail "目标目录不是空目录（防止覆盖）：$target_abs" 2
    fi
else
    mkdir -p "$target_abs"
fi

tmp_dir="$(mktemp -d)"
trap 'rm -rf "$tmp_dir"' EXIT

entries_file="$tmp_dir/entries"
sed -e 's/[[:space:]]*$//' "$manifest" | grep -vE '^[[:space:]]*(#|$)' > "$entries_file" || true
[ -s "$entries_file" ] || fail "清单为空：$manifest" 3

included_file="$tmp_dir/included"
: > "$included_file"

include_relative() {
    local relative="$1" entry include
    include=0
    while IFS= read -r entry; do
        case "$entry" in
            */)
                case "$relative" in
                    "$entry"*) include=1; break ;;
                esac
                ;;
            *)
                if [ "$relative" = "$entry" ]; then include=1; break; fi
                ;;
        esac
    done < "$entries_file"
    [ "$include" -eq 1 ]
}

if [ "$no_git" -eq 1 ]; then
    printf '[WARN] 当前为 --no-git 模式，未跟踪文件无法区分，仅供分发副本使用。\n' >&2
    while IFS= read -r -d '' abs; do
        relative="${abs#"$repo_root"/}"
        [ -n "$relative" ] || continue
        case "$relative" in
            .git/*|*/.git/*|截图/*|_tmp/*|release/*|.m2repo/*|platform/docs/产品化/*) continue ;;
        esac
        case "/$relative/" in
            */target/*|*/node_modules/*|*/dist/*|*/platform/deploy/bundle/*|*/platform/backups/*) continue ;;
        esac
        include_relative "$relative" || continue
        printf '%s\0' "$relative" >> "$included_file"
    done < <(find "$repo_root" -type f -print0)
else
    tracked_file="$tmp_dir/tracked"
    if ! ( cd "$repo_root" && git -c core.quotepath=false ls-files ) > "$tracked_file"; then
        fail "git ls-files 失败（仓库状态异常？）" 3
    fi

    # 清单里的"文件条目"若不存在，给出警告（不中断：目录条目自然可能为空）
    while IFS= read -r entry; do
        case "$entry" in
            */) continue ;;
        esac
        if ! grep -Fqx -- "$entry" "$tracked_file"; then
            printf '[WARN] 清单条目未命中（文件不存在，未导出）：%s\n' "$entry" >&2
        fi
    done < "$entries_file"

    while IFS= read -r relative; do
        [ -n "$relative" ] || continue
        include_relative "$relative" || continue
        printf '%s\0' "$relative" >> "$included_file"
    done < "$tracked_file"

    [ -s "$included_file" ] || fail "清单没有命中任何已跟踪文件（检查 PUBLIC_PATHS.txt）" 3

    if [ -n "$( cd "$repo_root" && git status --porcelain )" ]; then
        printf '[WARN] 工作区有未提交改动：导出的是已跟踪内容的索引版本（不含未提交改动）。\n' >&2
    fi

    if ! ( cd "$repo_root" && git -c core.autocrlf=false checkout-index -z --stdin \
            --prefix="$target_abs/" ) < "$included_file"; then
        fail "git checkout-index 失败（导出中断）" 4
    fi
fi

if [ "$no_git" -eq 1 ]; then
    [ -s "$included_file" ] || fail "清单没有命中任何文件（检查 PUBLIC_PATHS.txt 与当前目录）" 3
    while IFS= read -r -d '' relative; do
        mkdir -p "$target_abs/$(dirname "$relative")"
        cp -p "$repo_root/$relative" "$target_abs/$relative"
    done < "$included_file"
fi

count="$(find "$target_abs" -type f | wc -l | tr -d '[:space:]')"
bytes="$(find "$target_abs" -type f -exec cat {} + | wc -c | tr -d '[:space:]')"

if command -v sha256sum >/dev/null 2>&1; then
    hash="$(sha256sum "$manifest" | awk '{print $1}')"
else
    hash="$(shasum -a 256 "$manifest" | awk '{print $1}')"
fi

printf '[OK]   导出完成：%s 个文件，%s 字节\n' "$count" "$bytes"
printf '[OK]   目标目录：%s\n' "$target_abs"
printf '[OK]   PUBLIC_PATHS.txt sha256 = %s\n' "$hash"
printf '[INFO] 未在目标目录执行 git init；是否建库/推送是人工决策点。\n'
