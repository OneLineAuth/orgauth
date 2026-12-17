<#
.SYNOPSIS
    OrgAuth插件契约自检（v1.5 P4）。

.DESCRIPTION
    对插件 jar 逐项检查平台契约，输出 PASS/FAIL：
      1. manifest.json 存在、字段齐全、spiContract 主版本匹配当前平台
      2. jar 内不得有 @RestController / @Controller
      3. jar 内不得引用 **.infra.. / **.domain..
      4. jar 内不得包含 DDL（CREATE/ALTER/DROP/TRUNCATE ...）
      5. jar 内至少实现一个 com.orgauth.spi 接口
    退出码：0 通过；5 不通过。

.PARAMETER Jar
    插件 jar 路径；默认读取同目录 manifest.json。

.PARAMETER Manifest
    manifest.json 路径；不传时用 jar 同目录的 manifest.json。

.PARAMETER Contract
    平台 SPI 契约版本；不传时自动从平台源码读取，读不到按 1.0。

.EXAMPLE
    .\platform\scripts\plugin-conformance.ps1 -Jar .\samples\demo-plugin\target\plugin.jar
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Jar,
    [string]$Manifest = '',
    [string]$Contract = '',
    [string]$JavaExe = 'java'
)

$ErrorActionPreference = 'Stop'

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$checker = Join-Path $PSScriptRoot 'java\PluginConformance.java'
if (-not (Test-Path -LiteralPath $checker)) {
    throw "找不到契约检查器：$checker"
}

if (-not (Test-Path -LiteralPath $Jar)) {
    throw "插件 jar 不存在：$Jar"
}
$jarPath = (Resolve-Path -LiteralPath $Jar).Path

$manifestPath = ''
if (-not [string]::IsNullOrWhiteSpace($Manifest)) {
    if (-not (Test-Path -LiteralPath $Manifest)) {
        throw "manifest.json 不存在：$Manifest"
    }
    $manifestPath = (Resolve-Path -LiteralPath $Manifest).Path
}

if ([string]::IsNullOrWhiteSpace($Contract)) {
    $spiSource = Join-Path $repoRoot 'platform\backend\orgauth-spi\src\main\java\com\orgauth\spi\ScopeResolver.java'
    if (Test-Path -LiteralPath $spiSource) {
        $match = [regex]::Match(
            [IO.File]::ReadAllText($spiSource),
            '@SpiContract\s*\(\s*version\s*=\s*"([^"]+)"\s*\)')
        if ($match.Success) {
            $Contract = $match.Groups[1].Value
        }
    }
    if ([string]::IsNullOrWhiteSpace($Contract)) {
        $Contract = '1.0'
    }
}

$javaCommand = Get-Command $JavaExe -ErrorAction SilentlyContinue
if ($null -eq $javaCommand) {
    throw "找不到 Java 可执行文件：$JavaExe（需要 JDK 17+）"
}

# Java 输出固定 UTF-8；控制台也切到 UTF-8，避免中文乱码。
[Console]::OutputEncoding = [Text.Encoding]::UTF8
$javaArgs = @('-Dfile.encoding=UTF-8', $checker, '-Jar', $jarPath, '-Contract', $Contract)
if (-not [string]::IsNullOrWhiteSpace($manifestPath)) {
    $javaArgs += @('-Manifest', $manifestPath)
}

& $JavaExe @javaArgs
exit $LASTEXITCODE
