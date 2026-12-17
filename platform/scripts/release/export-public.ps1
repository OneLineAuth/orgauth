# =============================================================================
# OrgAuth · 公开仓库导出（Windows）
#
# 唯一来源：仓库根的 PUBLIC_PATHS.txt（受版本控制的清单）。
# 默认：只导出 `git ls-files` 里已跟踪的文件（索引原始字节，LF 精确）。
# -NoGit：用于 "Download ZIP" / 已导出的公开树（没有 .git），按白名单遍历当前树复制。
#
# 依赖：git ≥ 1.8.5（默认模式）；-NoGit 模式不依赖 git。
#
# 用法：
#   powershell -File platform/scripts/release/export-public.ps1 -Target D:\myProject\01-OrgAuth\orgauth-public
#   powershell -File platform/scripts/release/export-public.ps1 -Target D:\myProject\01-OrgAuth\orgauth-public -NoGit
#
# 明确不导出：
#   platform/docs/ 下未列入清单的目录、截图/、_tmp/、release/、.m2repo/、
#   target/、node_modules/、dist/、platform/deploy/bundle/、platform/backups/、.githooks/
#
# 注意：不会在目标目录执行 git init，也不会 push。
# =============================================================================
#Requires -Version 5.1
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true, Position = 0)]
    [string]$Target,
    [switch]$NoGit
)

$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false) } catch { }

function Fail([string]$Message, [int]$Code) {
    Write-Host "[FAIL] $Message" -ForegroundColor Red
    exit $Code
}

$scriptDir = $PSScriptRoot

if ($NoGit) {
    $candidate = [IO.Path]::GetFullPath((Join-Path $scriptDir '../../..'))
    if (Test-Path -LiteralPath (Join-Path $candidate 'PUBLIC_PATHS.txt') -PathType Leaf) {
        $repoRoot = $candidate
    } else {
        $repoRoot = (Get-Location).Path
    }
    if (-not (Test-Path -LiteralPath (Join-Path $repoRoot 'PUBLIC_PATHS.txt') -PathType Leaf)) {
        Fail "当前目录不是公开树根（缺 PUBLIC_PATHS.txt）：$repoRoot" 3
    }
} else {
    $gitRoot = (& git -C $scriptDir rev-parse --show-toplevel 2>$null | Select-Object -First 1)
    if (-not $gitRoot) { Fail '无法定位仓库根目录（需要 git；无 .git 时请用 -NoGit）' 3 }
    $repoRoot = [IO.Path]::GetFullPath(($gitRoot.Trim() -replace '/', [IO.Path]::DirectorySeparatorChar))
}

$manifest = Join-Path $repoRoot 'PUBLIC_PATHS.txt'
if (-not (Test-Path -LiteralPath $manifest -PathType Leaf)) { Fail "缺少公开路径清单：$manifest" 3 }

# ---------------------------------------------------------------- 目标目录校验
$targetPath = [IO.Path]::GetFullPath($Target)
$repoCompare = $repoRoot.TrimEnd('\', '/')
$repoPrefix = $repoCompare + [IO.Path]::DirectorySeparatorChar
if ($targetPath.Equals($repoCompare, [StringComparison]::OrdinalIgnoreCase) -or
    $targetPath.StartsWith($repoPrefix, [StringComparison]::OrdinalIgnoreCase)) {
    Fail "目标目录必须在源树之外（否则会把导出写回工作仓库）：$targetPath" 2
}
if (Test-Path -LiteralPath $targetPath) {
    if (-not (Test-Path -LiteralPath $targetPath -PathType Container)) { Fail "目标已存在且不是目录：$targetPath" 2 }
    if (@(Get-ChildItem -LiteralPath $targetPath -Force).Count -gt 0) { Fail "目标目录不是空目录（防止覆盖）：$targetPath" 2 }
} else {
    New-Item -ItemType Directory -Path $targetPath -Force | Out-Null
}

# ---------------------------------------------------------------- 清单
$entries = @(Get-Content -LiteralPath $manifest -Encoding UTF8 |
    ForEach-Object { $_.Trim() } | Where-Object { $_ -and -not $_.StartsWith('#') })
if ($entries.Count -eq 0) { Fail "清单为空：$manifest" 3 }

function Test-Included([string]$RelativePath) {
    foreach ($entry in $entries) {
        if ($entry.EndsWith('/')) {
            if ($RelativePath.StartsWith($entry, [StringComparison]::Ordinal)) { return $true }
        } elseif ($RelativePath.Equals($entry, [StringComparison]::Ordinal)) {
            return $true
        }
    }
    return $false
}

$excludedPrefixes = @('.git/', '截图/', '_tmp/', 'release/', '.m2repo/', 'platform/docs/产品化/')
$excludedComponents = @('target', 'node_modules', 'dist')

function Test-Excluded([string]$RelativePath) {
    foreach ($prefix in $excludedPrefixes) {
        if ($RelativePath.StartsWith($prefix, [StringComparison]::Ordinal)) { return $true }
    }
    if ($RelativePath.StartsWith('platform/deploy/bundle/', [StringComparison]::Ordinal) -or
        $RelativePath.StartsWith('platform/backups/', [StringComparison]::Ordinal)) { return $true }
    foreach ($part in $RelativePath.Split('/')) {
        if ($excludedComponents -contains $part) { return $true }
    }
    return $false
}

$count = 0
[long]$bytes = 0

if ($NoGit) {
    Write-Warning '当前为 --no-git 模式，未跟踪文件无法区分，仅供分发副本使用。'
    foreach ($file in (Get-ChildItem -LiteralPath $repoRoot -Recurse -File -Force)) {
        $relative = $file.FullName.Substring($repoRoot.Length).TrimStart('\', '/') -replace '\\', '/'
        if (Test-Excluded $relative) { continue }
        if (-not (Test-Included $relative)) { continue }
        $destination = Join-Path $targetPath ($relative -replace '/', [IO.Path]::DirectorySeparatorChar)
        $parent = Split-Path -Parent $destination
        if ($parent -and -not (Test-Path -LiteralPath $parent)) { New-Item -ItemType Directory -Path $parent -Force | Out-Null }
        Copy-Item -LiteralPath $file.FullName -Destination $destination -Force
        $bytes += $file.Length
        $count++
    }
} else {
    $tracked = @(& git -C $repoRoot -c core.quotepath=false ls-files)
    if ($LASTEXITCODE -ne 0) { Fail 'git ls-files 失败（仓库状态异常？）' 3 }

    foreach ($entry in $entries) {
        if (-not $entry.EndsWith('/') -and -not ($tracked -contains $entry)) {
            Write-Warning "清单条目未命中（文件不存在，未导出）：$entry"
        }
    }

    $included = @($tracked | Where-Object { (Test-Included $_) -and -not (Test-Excluded $_) })
    if ($included.Count -eq 0) { Fail '清单没有命中任何已跟踪文件（检查 PUBLIC_PATHS.txt）' 3 }

    $dirty = @(& git -C $repoRoot status --porcelain)
    if ($dirty.Count -gt 0) { Write-Warning '工作区有未提交改动：导出的是已跟踪内容的索引版本（不含未提交改动）。' }

    $listFile = Join-Path ([IO.Path]::GetTempPath()) ('orgauth-export-' + [guid]::NewGuid().ToString('N') + '.list')
    try {
        $payload = [System.Text.Encoding]::UTF8.GetBytes(($included -join "`0") + "`0")
        [System.IO.File]::WriteAllBytes($listFile, $payload)
        $prefix = ($targetPath -replace '\\', '/') + '/'
        $cmdLine = "git -C `"$repoRoot`" -c core.autocrlf=false checkout-index -z --stdin --prefix=`"$prefix`" < `"$listFile`""
        & cmd /c $cmdLine
        if ($LASTEXITCODE -ne 0) { Fail 'git checkout-index 失败（导出中断）' 4 }
    } finally {
        Remove-Item -LiteralPath $listFile -Force -ErrorAction SilentlyContinue
    }

    foreach ($file in (Get-ChildItem -LiteralPath $targetPath -Recurse -File -Force)) {
        $bytes += $file.Length
        $count++
    }
}

if ($NoGit) {
    $written = @(Get-ChildItem -LiteralPath $targetPath -Recurse -File -Force)
    $count = $written.Count
    $bytes = 0
    foreach ($file in $written) { $bytes += $file.Length }
}

$hash = (Get-FileHash -LiteralPath $manifest -Algorithm SHA256).Hash.ToLowerInvariant()

Write-Host "[OK]   导出完成：$count 个文件，$bytes 字节" -ForegroundColor Green
Write-Host "[OK]   目标目录：$targetPath"
Write-Host "[OK]   PUBLIC_PATHS.txt sha256 = $hash"
Write-Host '[INFO] 未在目标目录执行 git init；是否建库/推送是人工决策点。' -ForegroundColor DarkGray
exit 0
