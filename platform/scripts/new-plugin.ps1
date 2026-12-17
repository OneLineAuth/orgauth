<#
.SYNOPSIS
    从OrgAuth官方模板一键生成 ISV 插件工程。

.DESCRIPTION
    复制 samples/plugin-template，并把包名、插件 id、vendor 替换为传入值。
    生成结果只依赖 orgauth-spi，可直接 mvn package 并通过 plugin-conformance.ps1 自检。

.PARAMETER Id
    插件唯一标识，[A-Za-z0-9][A-Za-z0-9._-]{0,63}，例如 acme-scope。

.PARAMETER Vendor
    供应商标识，写进 manifest.json 的 vendor 字段。

.PARAMETER OutDir
    输出目录；必须不存在或为空目录，避免误覆盖已有工程。

.PARAMETER Package
    可选 Java 包名；默认 com.isv.<id 中非字母数字替换为下划线>。

.PARAMETER Version
    可选插件版本；默认 1.0.0（仅替换 manifest 与 pom 的工程版本）。

.EXAMPLE
    .\platform\scripts\new-plugin.ps1 -Id acme-scope -Vendor "ACME ISV" -OutDir .\samples\acme-scope
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Id,
    [Parameter(Mandatory = $true)][string]$Vendor,
    [Parameter(Mandatory = $true)][string]$OutDir,
    [string]$Package = '',
    [string]$Version = '1.0.0'
)

$ErrorActionPreference = 'Stop'

if ($Id -notmatch '^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$') {
    throw "Id 不合法：$Id（只允许字母/数字/._-，长度 1-64）"
}
if ([string]::IsNullOrWhiteSpace($Vendor)) {
    throw 'Vendor 不能为空'
}
if ($Version -notmatch '^\d+(\.\d+)*$') {
    throw "Version 不合法：$Version（数字点分版本，如 1.0.0）"
}

if ([string]::IsNullOrWhiteSpace($Package)) {
    $segment = ($Id.ToLowerInvariant() -replace '[^a-z0-9]', '_')
    if ($segment -match '^[0-9]') { $segment = 'p_' + $segment }
    $Package = "com.isv.$segment"
}
if ($Package -notmatch '^[A-Za-z_$][A-Za-z0-9_$]*(\.[A-Za-z_$][A-Za-z0-9_$]*)+$') {
    throw "Package 不合法：$Package（示例 com.acme.scope）"
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$template = Join-Path $repoRoot 'samples\plugin-template'
if (-not (Test-Path -LiteralPath $template)) {
    throw "找不到模板目录：$template"
}

$outFull = [IO.Path]::GetFullPath($OutDir)
if (Test-Path -LiteralPath $outFull) {
    $existing = @(Get-ChildItem -LiteralPath $outFull -Force)
    if ($existing.Count -gt 0) {
        throw "输出目录已存在且非空：$outFull（请换目录，或先手动清理）"
    }
} else {
    New-Item -ItemType Directory -Force -Path $outFull | Out-Null
}

# 1) 复制模板（排除 target/ 等构建产物）
Get-ChildItem -LiteralPath $template -Recurse -File -Force | Where-Object {
    $_.FullName -notmatch '\\target\\' -and $_.Name -ne '.plugin-template'
} | ForEach-Object {
    $relative = $_.FullName.Substring($template.Length).TrimStart('\', '/')
    $destination = Join-Path $outFull $relative
    $parent = Split-Path -Parent $destination
    if (-not (Test-Path -LiteralPath $parent)) {
        New-Item -ItemType Directory -Force -Path $parent | Out-Null
    }
    Copy-Item -LiteralPath $_.FullName -Destination $destination -Force
}

# 2) 先整体替换文本（用占位符避免新包名里再次包含旧包名）
$textExtensions = @('.xml', '.json', '.java', '.md', '.txt', '.properties', '.yml', '.yaml')
Get-ChildItem -LiteralPath $outFull -Recurse -File -Force | ForEach-Object {
    $isText = ($textExtensions -contains $_.Extension.ToLowerInvariant()) -or
              ($_.Name -like 'com.orgauth.spi.*')
    if (-not $isText) { return }

    $text = [IO.File]::ReadAllText($_.FullName, [Text.Encoding]::UTF8)
    $text = $text.Replace('com.example.orgauth.plugin', '__ORGAUTH_PKG__')
    $text = $text.Replace('com.example.orgauth', '__ORGAUTH_PKG__')
    $text = $text.Replace('plugin-template', $Id)
    $text = $text.Replace('Your Company', $Vendor)
    $text = $text.Replace('__ORGAUTH_PKG__', $Package)
    # 工程版本：只替换模板固定的 1.0.0 工程版本（SPI 契约 1.0 不受影响）
    if ($Version -ne '1.0.0') {
        $text = $text.Replace('<version>1.0.0</version>', "<version>$Version</version>")
        $text = $text.Replace('"version": "1.0.0"', "`"version`": `"$Version`"")
        $text = $text.Replace('@1.0.0', "@$Version")
    }
    [IO.File]::WriteAllText($_.FullName, $text, [Text.UTF8Encoding]::new($false))
}

# 3) 移动 Java 源文件到新包名（先挪到临时目录，避免新包名嵌套在旧包名里）
$oldRelative = 'com\example\orgauth\plugin'
$newRelative = $Package.Replace('.', '\')
foreach ($sourceRoot in @('src\main\java', 'src\test\java')) {
    $oldPath = Join-Path $outFull (Join-Path $sourceRoot $oldRelative)
    if (-not (Test-Path -LiteralPath $oldPath)) { continue }
    if ($newRelative -eq $oldRelative) { continue }

    $staging = Join-Path $outFull ('.pkgmove-' + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Force -Path $staging | Out-Null
    Move-Item -LiteralPath $oldPath -Destination $staging
    $newPath = Join-Path $outFull (Join-Path $sourceRoot $newRelative)
    New-Item -ItemType Directory -Force -Path $newPath | Out-Null

    $stagedRoot = Join-Path $staging 'plugin'
    Get-ChildItem -LiteralPath $stagedRoot -Recurse -File -Force | ForEach-Object {
        $relative = $_.FullName.Substring($stagedRoot.Length).TrimStart('\', '/')
        $destination = Join-Path $newPath $relative
        $parent = Split-Path -Parent $destination
        if (-not (Test-Path -LiteralPath $parent)) {
            New-Item -ItemType Directory -Force -Path $parent | Out-Null
        }
        Move-Item -LiteralPath $_.FullName -Destination $destination -Force
    }
    Remove-Item -LiteralPath $staging -Recurse -Force
}

# 4) 清理移动后留下的空目录
foreach ($sourceRoot in @('src\main\java', 'src\test\java')) {
    $rootPath = Join-Path $outFull $sourceRoot
    if (-not (Test-Path -LiteralPath $rootPath)) { continue }
    Get-ChildItem -LiteralPath $rootPath -Recurse -Directory |
        Sort-Object { $_.FullName.Length } -Descending |
        Where-Object { @(Get-ChildItem -LiteralPath $_.FullName -Force).Count -eq 0 } |
        Remove-Item -Force
}

Write-Host ''
Write-Host "[OK] 已生成插件工程：$outFull"
Write-Host "     插件 id : $Id"
Write-Host "     包名    : $Package"
Write-Host '     下一步  :'
Write-Host "       cd `"$outFull`""
Write-Host '       mvn -s <repo>\platform\backend\mvn-settings-local.xml -B package'
Write-Host "       <repo>\platform\scripts\plugin-conformance.ps1 -Jar `"$outFull\target\plugin.jar`""
