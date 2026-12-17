<#
.SYNOPSIS
    提交前置检查（手工版；与 .githooks/pre-commit 同规则）。

.DESCRIPTION
    三条规则：
      1) 有未暂存改动 → 拒绝（本次提交不完整）；
      2) 契约类（platform/docs/契约/**）与代码（platform/backend|sql|scripts/**）混提 → 拒绝；
      3) 暂存了代码、但契约类改动尚未提交（含未跟踪） → 拒绝。

    为什么要有它：参数约束能力 的 SUFFIX 那版，代码先于契约落库——根因是提交时
    git add 漏了 platform/docs，而当时没有人再看 git status。把这条检查脚本化，
    不再依赖"记得看一眼"。

.EXAMPLE
    pwsh platform/scripts/commit-guard.ps1
#>
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'

function Get-Lines([string]$text) {
    if ([string]::IsNullOrWhiteSpace($text)) { return @() }
    return $text -split "`r?`n" | Where-Object { $_ -ne '' }
}

$gitDir = (& git rev-parse --git-dir).Trim()
if (Test-Path (Join-Path $gitDir 'MERGE_HEAD')) {
    Write-Host '[commit-guard] 合并提交：跳过检查'
    exit 0
}

$staged = Get-Lines (& git -c core.quotepath=false diff --cached --name-only)
if ($staged.Count -eq 0) {
    Write-Host '[commit-guard] 暂存区为空，无需检查'
    exit 0
}

$contractPattern = '^platform/docs/契约/'
$codePattern = '^platform/(backend|sql|scripts)/'

# 规则 1
$unstaged = Get-Lines (& git -c core.quotepath=false diff --name-only)
if ($unstaged.Count -gt 0) {
    Write-Host '[commit-guard] 拒绝：工作区还有未暂存改动，本次提交不完整。' -ForegroundColor Red
    $unstaged | ForEach-Object { Write-Host "  - $_" -ForegroundColor DarkGray }
    exit 1
}

# 规则 2
$contractStaged = $staged | Where-Object { $_ -match $contractPattern }
$codeStaged = $staged | Where-Object { $_ -match $codePattern }
$allowMixed = ($env:ALLOW_MIXED -eq '1') -and [bool]$env:ALLOW_MIXED_REASON
if ($contractStaged -and $codeStaged) {
    if ($allowMixed) {
        Write-Host "[commit-guard] ALLOW_MIXED=1：放行契约+代码混提（原因：$($env:ALLOW_MIXED_REASON)）" -ForegroundColor Yellow
    } else {
        Write-Host '[commit-guard] 拒绝：契约类改动与代码不能混在同一个提交。' -ForegroundColor Red
        Write-Host '  契约类（应单独 commit）：' -ForegroundColor DarkGray
        $contractStaged | ForEach-Object { Write-Host "    - $_" -ForegroundColor DarkGray }
        Write-Host '  代码类：' -ForegroundColor DarkGray
        $codeStaged | ForEach-Object { Write-Host "    - $_" -ForegroundColor DarkGray }
        Write-Host '  如确属同一不变量（例如纯改名），显式豁免并写明原因：' -ForegroundColor DarkGray
        Write-Host "    `$env:ALLOW_MIXED='1'; `$env:ALLOW_MIXED_REASON='为什么必须同一提交'" -ForegroundColor DarkGray
        exit 1
    }
}

# 规则 3
$contractPending = Get-Lines (& git -c core.quotepath=false status --porcelain -- 'platform/docs/契约/')
$contractUntracked = Get-Lines (& git ls-files --others --exclude-standard -- 'platform/docs/契约/')
if ($codeStaged -and ($contractPending.Count -gt 0 -or $contractUntracked.Count -gt 0)) {
    if ($allowMixed) {
        Write-Host '[commit-guard] ALLOW_MIXED=1：跳过规则 3' -ForegroundColor Yellow
    } else {
        Write-Host '[commit-guard] 拒绝：还有未提交的契约类改动，但本次提交的是代码。' -ForegroundColor Red
        $contractPending | ForEach-Object { Write-Host "  $_" -ForegroundColor DarkGray }
        $contractUntracked | ForEach-Object { Write-Host "  $_" -ForegroundColor DarkGray }
        exit 1
    }
}

Write-Host '[commit-guard] 通过' -ForegroundColor Green
exit 0
