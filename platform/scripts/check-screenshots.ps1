# =============================================================================
# OrgAuth · 对外文档截图位检查（只读）
#
# 解决的问题：文档里的图位写了文件名，但文件可能没拍、名字打错、或者还留着
#   "待插入图片 / 在 Baklib 编辑器中插入" 这类内部说明（读者会看到）。
#   人眼对 12 篇 × 20 个图位一定会漏，所以用脚本对齐。
#
# 用法：
#   pwsh -File platform/scripts/check-screenshots.ps1
#   退出码：0 = 全部图位都有文件且没有"待插入"残留；1 = 有问题
#
# 注意：Baklib 里的图片是否已插入，脚本查不到（图片只在 Baklib 侧）；
#   这里管的是"仓库这一侧"：文件名、文件在不在、有没有内部说明漏在正文里。
# =============================================================================
param(
    [string]$DocsDir,
    [string]$ShotsDir
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
if (-not $DocsDir) { $DocsDir = Join-Path $repo 'platform/docs/01-对外' }
if (-not $ShotsDir) { $ShotsDir = Join-Path $DocsDir 'assets/screenshots' }

$docs = Get-ChildItem -LiteralPath $DocsDir -Filter '*.md' -File |
    Where-Object { $_.Name -notlike '_*' }
if (-not $docs) { Write-Host "[FAIL] 没有找到文档：$DocsDir"; exit 1 }

$missing = @()
$toShoot = @()
$pending = @()
$rows = @()

foreach ($d in $docs) {
    $text = Get-Content -LiteralPath $d.FullName -Raw -Encoding UTF8
    # 图位里引用的文件名（S13-position-list.png 这种）
    $refs = [regex]::Matches($text, 'S\d{2}-[a-z0-9\-]+\.png') |
        ForEach-Object { $_.Value } | Sort-Object -Unique

    # "待插入" 残留：正文里还有这句，说明图没插或者说明文字没删。
    # 注释行（含 <!-- 或 -->）是给维护者看的，不算残留。
    $pendingLines = @()
    $lineNo = 0
    foreach ($line in ($text -split "`r?`n")) {
        $lineNo++
        if ($line -match '待插入' -and $line -notmatch '<!--|-->') { $pendingLines += "$($d.Name):$lineNo" }
    }

    $bad = @()
    $waiting = @()
    foreach ($r in $refs) {
        if (Test-Path -LiteralPath (Join-Path $ShotsDir $r)) { continue }
        # 注释里标了「待拍 <文件名>」的，属于计划内未拍，WARN 而不是 FAIL
        if ($text -match ("待拍\s*" + [regex]::Escape($r))) {
            $waiting += $r
            $toShoot += "$($d.Name) -> $r"
        } else {
            $bad += $r
            $missing += "$($d.Name) -> $r"
        }
    }
    if ($pendingLines.Count -gt 0) { $pending += $pendingLines }

    $rows += [pscustomobject]@{
        文档 = $d.BaseName
        图位 = $refs.Count
        待拍 = if ($waiting.Count) { $waiting -join ', ' } else { '-' }
        缺文件 = if ($bad.Count) { $bad -join ', ' } else { '-' }
        待插入残留 = if ($pendingLines.Count) { $pendingLines.Count } else { '-' }
    }
}

$rows | Format-Table -AutoSize

$shotCount = (Get-ChildItem -LiteralPath $ShotsDir -File -Filter '*.png').Count
Write-Host ""
Write-Host ("素材目录：{0} 张 PNG（{1}）" -f $shotCount, $ShotsDir)

if ($toShoot.Count -gt 0) {
    Write-Host ""
    Write-Host "[WARN] 计划内待拍（注释里已标「待拍」，不算失败）：" -ForegroundColor Yellow
    $toShoot | ForEach-Object { Write-Host "  $_" -ForegroundColor Yellow }
}
if ($missing.Count -gt 0) {
    Write-Host ""
    Write-Host "[FAIL] 文档引用了不存在的截图文件（且未标注待拍）：" -ForegroundColor Red
    $missing | ForEach-Object { Write-Host "  $_" -ForegroundColor Red }
}
if ($pending.Count -gt 0) {
    Write-Host ""
    Write-Host "[FAIL] 还有「待插入」残留（这些字会出现在读者眼前）：" -ForegroundColor Red
    $pending | ForEach-Object { Write-Host "  $_" -ForegroundColor Red }
}

if ($missing.Count -eq 0 -and $pending.Count -eq 0) {
    Write-Host ""
    Write-Host ("[PASS] 图位与素材一致（待拍 {0} 张）" -f $toShoot.Count) -ForegroundColor Green
    exit 0
}
exit 1
