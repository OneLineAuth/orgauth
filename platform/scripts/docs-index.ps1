# =============================================================================
# 组织权限底座 · 文档索引生成器
#
# 作用：扫描 platform/docs 下全部 Markdown，提取「标题 / 版本 / 更新日期 / 状态 /
#       所属目录」，生成一份可导航的索引表；并对"疑似重复"（同名不同版本）与
#       "疑似过期"（超 30 天未更新且状态非已发布）做标记。
#
# 为什么要有它：docs 目录是按"生产过程"堆起来的，人会记不住哪个是最新。
#       索引必须由脚本生成 —— 靠人维护的索引，一周后就会撒谎。
#
# 用法：
#   pwsh -File platform/scripts/docs-index.ps1              # 生成并写入
#   pwsh -File platform/scripts/docs-index.ps1 -Check       # 只检查，不写文件（CI 用）
#
# 输出：platform/docs/00-入口/文档索引.md
# =============================================================================
param(
    [switch]$Check
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$docsRoot = Join-Path $repo 'platform/docs'
$outDir = Join-Path $docsRoot '00-入口'
$outFile = Join-Path $outDir '文档索引.md'

if (-not (Test-Path -LiteralPath $docsRoot)) { Write-Host "[FAIL] 找不到 $docsRoot"; exit 1 }

# 对外 / 对内 判定：按目录职责划分（新增目录时必须在这里登记，否则归入"未分类"会被 CI 提示）
$externalDirs = @('00-入口', '01-对外', '客户材料', '使用文档', '部署', '演示', '引流')
$internalDirs = @('02-对内', 'adr', '验收', '产品化', '契约', '评审', '验证报告', '架构', '运维', '环境', '裁决', '_协作', '开发', '归档')

function Get-DocKind([string]$relDir) {
    $top = ($relDir -split '[\\/]')[0]
    if ($top -eq '') { return '根目录' }
    if ($externalDirs -contains $top) { return '对外' }
    if ($internalDirs -contains $top) { return '对内' }
    return '未分类'
}

function Get-Field([string]$text, [string]$pattern) {
    $m = [regex]::Match($text, $pattern)
    if ($m.Success) { return $m.Groups[1].Value.Trim() }
    return ''
}

$files = Get-ChildItem -LiteralPath $docsRoot -Recurse -Filter '*.md' -File |
    Where-Object { $_.FullName -notmatch '[\\/]03-归档[\\/]' -and $_.Name -ne '文档索引.md' }

if ($files.Count -eq 0) { Write-Host '[FAIL] 没有找到任何文档'; exit 1 }

$rows = @()
foreach ($f in $files) {
    $text = Get-Content -LiteralPath $f.FullName -Raw -Encoding UTF8
    $rel = $f.FullName.Substring($docsRoot.Length).TrimStart('\', '/')
    $relDir = Split-Path $rel -Parent
    if ($null -eq $relDir) { $relDir = '' }

    $title = Get-Field $text '(?m)^\s*#\s+(.+)$'
    if (-not $title) { $title = $f.BaseName }

    $ver = Get-Field $text '(?m)^\s*>\s*版本[：:]\s*([^\s|｜]+)'
    if (-not $ver) { $ver = Get-Field $f.Name 'v(\d+(?:\.\d+)*)' }
    if ($ver -and $ver -notmatch '^v') { $ver = "v$ver" }

    $date = Get-Field $text '(?m)^\s*>\s*(?:更新日期|日期)[：:]\s*(\d{4}-\d{2}-\d{2})'
    if (-not $date) { $date = $f.LastWriteTime.ToString('yyyy-MM-dd') }

    $status = Get-Field $text '(?m)^\s*>\s*状态[：:]\s*(\S+)'
    if (-not $status) { $status = '未标注' }

    # 疑似重复：去掉版本后缀后的基名相同
    $baseName = [regex]::Replace($f.BaseName, '[-_]?v\d+(\.\d+)*$', '')

    $rows += [pscustomobject]@{
        Kind     = Get-DocKind $relDir
        Dir      = if ($relDir) { $relDir } else { '(根)' }
        Title    = $title
        File     = $rel
        Version  = $ver
        Date     = $date
        Status   = $status
        BaseName = $baseName
        AgeDays  = [int]((Get-Date) - $f.LastWriteTime).TotalDays
    }
}

# 疑似重复组（同一 BaseName 出现多次）
$dupGroups = $rows | Group-Object BaseName | Where-Object { $_.Count -gt 1 }

$sb = New-Object System.Text.StringBuilder
[void]$sb.AppendLine('# 组织权限底座 · 文档索引')
[void]$sb.AppendLine()
[void]$sb.AppendLine('> 本文件由 `platform/scripts/docs-index.ps1` **自动生成，请勿手改**。')
[void]$sb.AppendLine("> 生成时间：$(Get-Date -Format 'yyyy-MM-dd HH:mm') ｜ 文档总数：$($rows.Count)")
[void]$sb.AppendLine()
[void]$sb.AppendLine('**找最新版的方法**：看下表「更新日期」列；同一主题有多份时，取日期最新且状态为「已发布」的那份。')
[void]$sb.AppendLine()

foreach ($kind in @('对外', '对内', '根目录', '未分类')) {
    $group = $rows | Where-Object { $_.Kind -eq $kind } | Sort-Object Dir, Date -Descending
    if (-not $group) { continue }
    [void]$sb.AppendLine("## $kind（$($group.Count) 份）")
    [void]$sb.AppendLine()
    [void]$sb.AppendLine('| 更新日期 | 文档 | 版本 | 状态 | 所在目录 |')
    [void]$sb.AppendLine('|:--|:--|:--|:--|:--|')
    foreach ($r in $group) {
        $flag = ''
        if ($r.Status -eq '已废弃') { $flag = ' ⚠️已废弃' }
        elseif ($r.AgeDays -gt 30 -and $r.Status -ne '已发布') { $flag = ' ⏳久未更新' }
        $link = ($r.File -replace '\\', '/') -replace ' ', '%20'
        [void]$sb.AppendLine("| $($r.Date) | [$($r.Title)]($link)$flag | $($r.Version) | $($r.Status) | $($r.Dir) |")
    }
    [void]$sb.AppendLine()
}

if ($dupGroups) {
    [void]$sb.AppendLine('## 疑似重复（同名多版本，需人工确认保留哪份）')
    [void]$sb.AppendLine()
    [void]$sb.AppendLine('| 主题 | 份数 | 文件 |')
    [void]$sb.AppendLine('|:--|:--:|:--|')
    foreach ($g in $dupGroups) {
        $list = ($g.Group | Sort-Object Date -Descending | ForEach-Object { "$($_.Date) $($_.File)" }) -join '<br>'
        [void]$sb.AppendLine("| $($g.Name) | $($g.Count) | $list |")
    }
    [void]$sb.AppendLine()
}

[void]$sb.AppendLine('---')
[void]$sb.AppendLine()
[void]$sb.AppendLine('## 维护约定')
[void]$sb.AppendLine()
[void]$sb.AppendLine('1. **每份文档头部三行必填**（否则本索引只能显示"未标注"）：')
[void]$sb.AppendLine('   ```')
[void]$sb.AppendLine('   > 版本：v1.0 ｜ 更新日期：2026-11-20 ｜ 状态：已发布')
[void]$sb.AppendLine('   ```')
[void]$sb.AppendLine('2. **过期文档移到 `03-归档/`**，不要删除（删除会丢失"当年为什么这么做"）。')
[void]$sb.AppendLine('3. 新增目录时，需在 `docs-index.ps1` 的 `$externalDirs` / `$internalDirs` 登记，否则会落到"未分类"。')

$content = $sb.ToString()

if ($Check) {
    # 比对时必须剔除「生成时间」这一行：它每次都不同，否则 -Check 永远判过期（假红）。
    $normalize = {
        param($s)
        ($s -split "`r?`n" | Where-Object { $_ -notmatch '^\>\s*生成时间[：:]' }) -join "`n"
    }
    if (Test-Path -LiteralPath $outFile) {
        $old = Get-Content -LiteralPath $outFile -Raw -Encoding UTF8
        if ((& $normalize $old) -ne (& $normalize $content)) {
            Write-Host '[FAIL] 文档索引已过期，请运行 platform/scripts/docs-index.ps1 重新生成'
            exit 1
        }
        Write-Host '[PASS] 文档索引与文档现状一致'
    } else {
        Write-Host '[FAIL] 文档索引不存在，请先运行 platform/scripts/docs-index.ps1'
        exit 1
    }
    exit 0
}

New-Item -ItemType Directory -Force -Path $outDir | Out-Null
[IO.File]::WriteAllText($outFile, $content, (New-Object Text.UTF8Encoding($true)))
Write-Host "[OK] 已生成 $outFile"
Write-Host "     文档 $($rows.Count) 份；对外 $(($rows | Where-Object Kind -eq '对外').Count) ／ 对内 $(($rows | Where-Object Kind -eq '对内').Count) ／ 未分类 $(($rows | Where-Object Kind -eq '未分类').Count)"
if ($dupGroups) { Write-Host "     疑似重复主题 $($dupGroups.Count) 组，见索引末尾" }
