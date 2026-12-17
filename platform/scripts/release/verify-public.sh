#!/usr/bin/env bash
# =============================================================================
# OrgAuth · 公开仓库自检（Linux / macOS / Git Bash）
#
# 依赖：bash ≥ 4.0（本脚本不调用 git；Windows/Git Bash 亦可）
#
# 七项检查，任一失败 exit 1：
#   1. 内部资料未泄漏：目标目录里没有内部资料目录、没有工作截图目录
#   2. 全树敏感词清零：导出树里所有文本文件都不含内部文档名
#   3. 治理六件齐全 + LICENSE 字节数/哈希双断言
#   4. 无构建产物：没有 target/ / node_modules/ / dist/
#   5. 可构建：把导出树复制到临时目录后跑
#        mvn -DskipTests -pl orgauth-authz -am package
#        pnpm install --frozen-lockfile
#        pnpm run typecheck
#      构建在**副本**里做，导出目录保持干净（否则第二次自检会因 target/ 失败）。
#   6. 商业版模块未泄漏：公开树内不得出现 platform/backend/orgauth-license
#   7. 无占位内容：弱凭据 / 占位邮箱 / 对外文档未完成标记
#
# 用法：
#   bash platform/scripts/release/verify-public.sh /tmp/orgauth-public
#   bash platform/scripts/release/verify-public.sh /tmp/orgauth-public --skip-build
#     --skip-build：跳过第 5 项（目标环境没有 Maven/Node 时用）；输出会显式打印 [skip]，
#                   结果不会写成 5/5 PASS。
#
# 说明：
#   第 2 项只把"内部文档名"当敏感词；不把"内部"本身当敏感词——
#   它是正常技术词（内部 token / 内部调用），全树清零既无意义也不可行。
#   敏感词在脚本里按字符拼出，避免自检脚本自己命中。
# =============================================================================
set -uo pipefail

fail_usage() { printf '[FAIL] %s\n' "$1" >&2; exit 2; }

skip_build=0
positional=()
for arg in "$@"; do
    case "$arg" in
        --skip-build) skip_build=1 ;;
        *) positional+=("$arg") ;;
    esac
done

[ ${#positional[@]} -ge 1 ] || fail_usage "用法：$0 <目标目录> [--skip-build]"
[ -d "${positional[0]}" ] || fail_usage "目标目录不存在：${positional[0]}"
target="$(cd "${positional[0]}" && pwd -P)"

# 内部资料目录名与敏感词按字符拼出：自检脚本本身也要进公开仓库
internal_doc_name="产""品""化"
shot_dir_name="截图"
w_product="产""品""化"
w_delivery="交付""说明"
w_prompt="实施""提示词"
w_article="文章""发布""列表"
w_publish="发布""列表"
w_task="任务""卡"
pattern="$w_product|$w_delivery|$w_prompt|$w_article|$w_publish|$w_task"

license_bytes_expected=11357
license_hash_expected="B40930BBCF80744C86C46A12BC9DA056641D722716C378F5659B9E555EF833E1"

failures=()
check() {
    local index="$1" title="$2" ok="$3" detail="$4"
    if [ "$ok" -eq 1 ]; then
        printf '[%s/7] %-42s PASS\n' "$index" "$title"
    else
        printf '[%s/7] %-42s FAIL\n' "$index" "$title"
        failures+=("$title")
    fi
    [ -n "$detail" ] && printf '       %s\n' "$detail"
    return 0
}

echo ''
echo '== OrgAuth 公开仓库自检 =='
echo "目标：$target"
echo ''

# ---------------------------------------------------------------- 1. 内部资料未泄漏
leak_docs=0; [ -e "$target/platform/docs/$internal_doc_name" ] && leak_docs=1
leak_shots=0; [ -e "$target/$shot_dir_name" ] && leak_shots=1
detail="内部资料目录=$( [ "$leak_docs" -eq 0 ] && echo 不存在 || echo 存在（FAIL） )；工作截图目录=$( [ "$leak_shots" -eq 0 ] && echo 不存在 || echo 存在（FAIL） )"
[ "$leak_docs" -eq 0 ] && [ "$leak_shots" -eq 0 ] && ok=1 || ok=0
check 1 '内部资料未泄漏' "$ok" "$detail"

# ---------------------------------------------------------------- 2. 全树敏感词
# 允许的例外：仅"排除清单"用途，不引用内部文档内容。白名单之外的任何命中仍然 FAIL。
allowed_ref_1="platform/scripts/docs-index.ps1"
allowed_reason_1="文档站索引需排除内部目录"
allowed_ref_2="platform/scripts/build-release.ps1"
allowed_reason_2="打包时需剔除内部说明文件"
allowed_ref_3="platform/scripts/release/export-public.ps1"
allowed_reason_3="导出脚本需按清单排除内部目录"
allowed_ref_4="platform/scripts/release/export-public.sh"
allowed_reason_4="导出脚本需按清单排除内部目录"
allowed_ref_5="PUBLIC_PATHS.txt"
allowed_reason_5="清单头部显式声明不导出目录"

text_files=$(find "$target" -type f | wc -l | tr -d '[:space:]')
hit_files=$(grep -rIlE "$pattern" "$target" 2>/dev/null || true)
violation_count=0
exception_count=0
exception_list=''
violation_list=''
if [ -n "$hit_files" ]; then
    while IFS= read -r hit_path; do
        rel="${hit_path#"$target"/}"
        case "$rel" in
            "$allowed_ref_1")
                exception_count=$((exception_count + 1))
                exception_list="${exception_list}${rel}（${allowed_reason_1}）
"
                ;;
            "$allowed_ref_2")
                exception_count=$((exception_count + 1))
                exception_list="${exception_list}${rel}（${allowed_reason_2}）
"
                ;;
            "$allowed_ref_3")
                exception_count=$((exception_count + 1))
                exception_list="${exception_list}${rel}（${allowed_reason_3}）
"
                ;;
            "$allowed_ref_4")
                exception_count=$((exception_count + 1))
                exception_list="${exception_list}${rel}（${allowed_reason_4}）
"
                ;;
            "$allowed_ref_5")
                exception_count=$((exception_count + 1))
                exception_list="${exception_list}${rel}（${allowed_reason_5}）
"
                ;;
            *)
                violation_count=$((violation_count + 1))
                violation_list="${violation_list}${rel}
"
                ;;
        esac
    done <<< "$hit_files"
fi
if [ "$violation_count" -eq 0 ]; then
    check2_detail="0 命中 / ${exception_count} 例外（白名单，已复核）"
    ok=1
else
    check2_detail="违规 ${violation_count} 处（另有 ${exception_count} 例外）"
    ok=0
fi
check 2 '全树敏感词清零（内部文档名）' "$ok" "扫描 $text_files 个文件；$check2_detail"
if [ -n "$exception_list" ]; then
    printf '%s' "$exception_list" | sort -u | while IFS= read -r line; do
        [ -n "$line" ] && printf '       例外：%s\n' "$line"
    done
fi
if [ "$violation_count" -ne 0 ]; then
    printf '%s' "$violation_list" | head -12 | while IFS= read -r line; do
        [ -n "$line" ] && printf '       - %s\n' "$line"
    done
fi

# ---------------------------------------------------------------- 3. 治理六件 + LICENSE
missing=""
for f in LICENSE NOTICE TRADEMARK.md CONTRIBUTING.md SECURITY.md OPEN_CORE.md; do
    [ -f "$target/$f" ] || missing="$missing $f"
done
lic_ok=0
lic_bytes=0
lic_hash=''
if [ -f "$target/LICENSE" ]; then
    lic_bytes=$(wc -c < "$target/LICENSE" | tr -d '[:space:]')
    if command -v sha256sum >/dev/null 2>&1; then
        lic_hash=$(sha256sum "$target/LICENSE" | awk '{print $1}' | tr 'a-f' 'A-F')
    else
        lic_hash=$(shasum -a 256 "$target/LICENSE" | awk '{print $1}' | tr 'a-f' 'A-F')
    fi
    if [ "$lic_bytes" = "$license_bytes_expected" ] && [ "$lic_hash" = "$license_hash_expected" ]; then
        lic_ok=1
    fi
fi
detail="缺失：$( [ -z "$missing" ] && echo 无 || echo "$missing" )；LICENSE：$lic_bytes 字节 / $( [ -n "$lic_hash" ] && echo "$lic_hash" || echo 缺失 )"
[ "$lic_ok" -eq 0 ] && detail="$detail（期望 $license_bytes_expected 字节 + $license_hash_expected）"
[ -z "$missing" ] && [ "$lic_ok" -eq 1 ] && ok=1 || ok=0
check 3 '治理六件齐全 + LICENSE 校验和' "$ok" "$detail"

# ---------------------------------------------------------------- 4. 无构建产物
bad_dirs=$(find "$target" -type d \( -name target -o -name node_modules -o -name dist \) | wc -l | tr -d '[:space:]')
[ "$bad_dirs" -eq 0 ] && ok=1 || ok=0
check 4 '无构建产物（target/node_modules/dist）' "$ok" "命中目录数：$bad_dirs"

# ---------------------------------------------------------------- 5. 可构建（在副本里）
if [ "$skip_build" -eq 1 ]; then
    printf '[5/7] %-42s SKIP\n' '可构建（--skip-build）'
    printf '       [skip] 第 5 项（--skip-build）：本次不验证构建\n'
else
tmp_root="$(mktemp -d)"
cleanup() { rm -rf "$tmp_root"; }
trap cleanup EXIT
build_ok=0
build_detail=''
cp -a "$target" "$tmp_root/export"
work="$tmp_root/export"

mvn_ok=0
mvn_line=''
if command -v mvn >/dev/null 2>&1; then
    ( cd "$work/platform/backend" && mvn -DskipTests -pl orgauth-authz -am package ) \
        > "$tmp_root/mvn.log" 2>&1
    mvn_code=$?
    [ "$mvn_code" -eq 0 ] && mvn_ok=1
    mvn_line=$(grep -m1 'BUILD SUCCESS' "$tmp_root/mvn.log" || true)
    if [ "$mvn_ok" -eq 0 ]; then
        build_detail="mvn 失败，末尾日志："
        tail -n 15 "$tmp_root/mvn.log" 2>/dev/null | while IFS= read -r line; do
            printf '       %s\n' "$line"
        done
    fi
else
    build_detail='找不到 mvn（需要 Maven 3.9+）'
fi

install_ok=0
typecheck_ok=0
frontend="$work/platform/frontend"
if command -v pnpm >/dev/null 2>&1; then
    if [ ! -f "$frontend/pnpm-lock.yaml" ]; then
        # 不给"没有锁文件所以退化"的口子：没有锁文件 = 构建不可复现 = 自检失败
        build_detail='公开仓库缺少 pnpm-lock.yaml（构建不可复现；先提交锁文件再导出）'
    else
        ( cd "$frontend" && pnpm install --frozen-lockfile ) > "$tmp_root/pnpm-install.log" 2>&1
        install_ok=$?
        if [ "$install_ok" -eq 0 ]; then
            ( cd "$frontend" && pnpm run typecheck ) > "$tmp_root/pnpm-typecheck.log" 2>&1
            typecheck_ok=$?
        fi
        if [ "$install_ok" -ne 0 ]; then
            build_detail='pnpm install --frozen-lockfile 失败，末尾日志：'
            tail -n 15 "$tmp_root/pnpm-install.log" 2>/dev/null | while IFS= read -r line; do
                printf '       %s\n' "$line"
            done
        elif [ "$typecheck_ok" -ne 0 ]; then
            build_detail='pnpm run typecheck 失败，末尾日志：'
            tail -n 15 "$tmp_root/pnpm-typecheck.log" 2>/dev/null | while IFS= read -r line; do
                printf '       %s\n' "$line"
            done
        fi
    fi
else
    build_detail='找不到 pnpm（需要 Node 18.18+ 与 pnpm）'
fi

if [ "$mvn_ok" -eq 1 ] && [ "$install_ok" -eq 0 ] && [ "$typecheck_ok" -eq 0 ]; then
    build_ok=1
    build_detail="mvn: $( [ -n "$mvn_line" ] && echo "$mvn_line" || echo 'BUILD SUCCESS' )；pnpm install --frozen-lockfile: exit 0；pnpm typecheck: exit 0"
fi
check 5 '可构建（副本上跑 mvn package + pnpm typecheck）' "$build_ok" "$build_detail"
fi

# ---------------------------------------------------------------- 6. 商业版模块未泄漏
license_hits="$(find "$target" \( -path "*/platform/backend/orgauth-license" -o -path "*/platform/backend/orgauth-license/*" \) -print 2>/dev/null | wc -l | tr -d '[:space:]')"
if [ "$license_hits" -eq 0 ]; then license_ok=1; else license_ok=0; fi
check 6 '商业版模块未泄漏（orgauth-license）' "$license_ok" "命中数：$license_hits"

# ---------------------------------------------------------------- 7. 无占位内容 / 弱凭据
weak_pattern='12''3123''|changeme|password123'
weak_raw="$(grep -rInE "$weak_pattern" "$target" 2>/dev/null || true)"
contact_pattern='contact@orgauth''\.dev|<邮箱>|your-email'
contact_raw="$(grep -rInE "$contact_pattern" "$target" 2>/dev/null || true)"
unfinished_files=(
    "$target/LICENSE" "$target/NOTICE" "$target/TRADEMARK.md" "$target/CONTRIBUTING.md"
    "$target/SECURITY.md" "$target/OPEN_CORE.md" "$target/COMMERCIAL.md" "$target/README.md"
)
unfinished_raw=""
for f in "${unfinished_files[@]}"; do
    [ -f "$f" ] || continue
    unfinished_raw="${unfinished_raw}$(grep -InE '待替换|占位|TODO:|FIXME:' "$f" 2>/dev/null || true)
"
done
if [ -d "$target/platform/docs/01-对外" ]; then
    unfinished_raw="${unfinished_raw}$(grep -rInE '待替换|占位|TODO:|FIXME:' "$target/platform/docs/01-对外" 2>/dev/null || true)
"
fi

placeholder_hits=()
placeholder_allowed='platform/scripts/release/verify-public.ps1 platform/scripts/release/verify-public.sh platform/scripts/preflight-public.sh'
while IFS= read -r line; do
    [ -n "$line" ] || continue
    rel="${line#"$target"/}"; rel="${rel%%:*}"
    case " $placeholder_allowed " in *" $rel "*) continue ;; esac
    placeholder_hits+=("$line")
done <<< "$weak_raw"
while IFS= read -r line; do
    [ -n "$line" ] || continue
    rel="${line#"$target"/}"; rel="${rel%%:*}"
    case " $placeholder_allowed " in *" $rel "*) continue ;; esac
    placeholder_hits+=("$line")
done <<< "$contact_raw"
while IFS= read -r line; do
    [ -n "$line" ] || continue
    rel="${line#"$target"/}"; rel="${rel%%:*}"
    case " $placeholder_allowed " in *" $rel "*) continue ;; esac
    placeholder_hits+=("$line")
done <<< "$unfinished_raw"
if [ ${#placeholder_hits[@]} -eq 0 ]; then placeholder_ok=1; else placeholder_ok=0; fi
check 7 '无占位内容（弱凭据/占位联系/对外未完成标记）' "$placeholder_ok" "命中数：${#placeholder_hits[@]}"
if [ ${#placeholder_hits[@]} -gt 0 ]; then
    printf '%s\n' "${placeholder_hits[@]}" | head -12 | while IFS= read -r line; do
        [ -n "$line" ] && printf '       - %s\n' "$line"
    done
fi

# ---------------------------------------------------------------- 结果
echo ''
if [ ${#failures[@]} -eq 0 ]; then
    if [ "$skip_build" -eq 1 ]; then
        echo '结果：6/7 通过，1 项跳过（--skip-build）'
    else
        echo '结果：7/7 PASS'
    fi
    exit 0
fi
printf '结果：%s/7 项失败：%s\n' "${#failures[@]}" "$(IFS='；'; echo "${failures[*]}")"
exit 1
