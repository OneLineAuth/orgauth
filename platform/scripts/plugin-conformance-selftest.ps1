<#
.SYNOPSIS
    契约检查器自测：1 个合规插件 + 3 个违规插件。

.DESCRIPTION
    用 JDK 自带 javac/jar 编译 samples/plugin-conformance-fixtures 下的样例，
    逐个跑 plugin-conformance.ps1，断言退出码与 FAIL 项编号：
      good        -> 5/5 PASS，退出码 0
      controller  -> 仅第 2 项 FAIL（@RestController）
      infra       -> 仅第 3 项 FAIL（引用 **.infra..）
      ddl         -> 仅第 4 项 FAIL（CREATE TABLE）
    全部符合预期则退出 0，否则退出 5。

.EXAMPLE
    .\platform\scripts\plugin-conformance-selftest.ps1
#>
[CmdletBinding()]
param(
    [string]$RepoRoot = '',
    [switch]$Keep
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($RepoRoot)) {
    $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
}
$fixtures = Join-Path $RepoRoot 'samples\plugin-conformance-fixtures'
$checker = Join-Path $PSScriptRoot 'plugin-conformance.ps1'
$tmpRoot = Join-Path $RepoRoot '_tmp\plugin-conformance-selftest'

$spiJar = Join-Path $RepoRoot '.m2repo\com\orgauth\orgauth-spi\1.0.0-SNAPSHOT\orgauth-spi-1.0.0-SNAPSHOT.jar'
if (-not (Test-Path -LiteralPath $spiJar)) {
    $spiJar = Join-Path $RepoRoot 'platform\backend\orgauth-spi\target\orgauth-spi-1.0.0-SNAPSHOT.jar'
}
if (-not (Test-Path -LiteralPath $spiJar)) {
    throw "找不到 orgauth-spi jar；请先在 platform\backend 执行 mvn -pl orgauth-spi -am install"
}
$javac = (Get-Command javac -ErrorAction SilentlyContinue)
$jarExe = (Get-Command jar -ErrorAction SilentlyContinue)
if ($null -eq $javac -or $null -eq $jarExe) {
    throw '找不到 javac/jar，请确认 JDK 17+ 在 PATH 中'
}

if (Test-Path -LiteralPath $tmpRoot) {
    Remove-Item -LiteralPath $tmpRoot -Recurse -Force
}
New-Item -ItemType Directory -Force -Path $tmpRoot | Out-Null

[Console]::OutputEncoding = [Text.Encoding]::UTF8

$cases = @(
    @{ Name = 'good';       ExpectCode = 0; ExpectFail = '' },
    @{ Name = 'controller'; ExpectCode = 5; ExpectFail = '2' },
    @{ Name = 'infra';      ExpectCode = 5; ExpectFail = '3' },
    @{ Name = 'ddl';        ExpectCode = 5; ExpectFail = '4' }
)

$allOk = $true
foreach ($case in $cases) {
    $name = $case.Name
    $sourceDir = Join-Path $fixtures "$name\src"
    $caseDir = Join-Path $tmpRoot $name
    $classes = Join-Path $caseDir 'classes'
    $jarPath = Join-Path $caseDir 'plugin.jar'
    New-Item -ItemType Directory -Force -Path $classes | Out-Null

    $sources = @(Get-ChildItem -LiteralPath $sourceDir -Recurse -Filter '*.java' | ForEach-Object { $_.FullName })
    if ($sources.Count -eq 0) {
        throw "样例 $name 没有 Java 源码：$sourceDir"
    }
    & $javac '-encoding' 'UTF-8' '-cp' $spiJar '-d' $classes $sources
    if ($LASTEXITCODE -ne 0) {
        throw "样例 $name 编译失败（javac 退出码 $LASTEXITCODE）"
    }

    & $jarExe '--create' '--file' $jarPath '-C' $classes '.'
    if ($LASTEXITCODE -ne 0) {
        throw "样例 $name 打包失败（jar 退出码 $LASTEXITCODE）"
    }
    Copy-Item -LiteralPath (Join-Path $fixtures "$name\manifest.json") -Destination (Join-Path $caseDir 'manifest.json') -Force

    $output = (& $checker -Jar $jarPath 2>&1 | Out-String)
    $code = $LASTEXITCODE

    Write-Host ''
    Write-Host "===== 样例：$name（期望退出码 $($case.ExpectCode)）====="
    Write-Host $output.TrimEnd()

    $failMatches = [regex]::Matches($output, '\[FAIL\] (\d)\.')
    $actualFails = @($failMatches | ForEach-Object { $_.Groups[1].Value })
    $ok = ($code -eq $case.ExpectCode)
    if ([string]::IsNullOrWhiteSpace($case.ExpectFail)) {
        $ok = $ok -and ($failMatches.Count -eq 0) -and ($output -match '通过 5/5')
    } else {
        $ok = $ok -and ($actualFails.Count -eq 1) -and ($actualFails[0] -eq $case.ExpectFail)
    }

    if ($ok) {
        Write-Host "[OK] $name 符合预期"
    } else {
        $allOk = $false
        Write-Host "[NG] $name 不符合预期：exit=$code，FAIL 项=[$($actualFails -join ',')]"
    }
}

if (-not $Keep) {
    Remove-Item -LiteralPath $tmpRoot -Recurse -Force
}

Write-Host ''
if ($allOk) {
    Write-Host '===== 契约检查器自测通过：合规样例 5/5，三个违规样例均被准确指出 ====='
    exit 0
}
Write-Host '===== 契约检查器自测失败 ====='
exit 5
