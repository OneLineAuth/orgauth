<#
.SYNOPSIS
    v1.5 P1 插件加载/隔离端到端实测。

.DESCRIPTION
    前置：
      1. 已建好 orgauth 库，并导入 T-DEMO 演示数据（demo-reset.sql + demo-seed-rbac.sql）
      2. authz 可执行 jar 已构建（含 orgauth-plugin-host）
      3. samples/demo-plugin 已 mvn package，或允许脚本自动构建

    流程：
      装插件 -> 启动 authz -> /check 匹配前缀（ALLOW，spi_used 含插件）
      -> /check 不匹配前缀（DENY）-> 删插件 -> 重启
      -> 同一请求回落 ALLOW 且 spi_used 为 NULL

.EXAMPLE
    .\platform\scripts\plugin-demo-e2e.ps1 `
      -AuthzJar .\_tmp\plugin-build\orgauth-authz\orgauth-authz-1.0.0-SNAPSHOT.jar
#>
[CmdletBinding()]
param(
    [string]$RepoRoot = '',
    [string]$AuthzJar = '',
    [string]$PsqlPath = 'D:\SoftWare\install\PostGreSQL13\bin\psql.exe',
    [string]$DbName = 'orgauth',
    [string]$PgUser = 'postgres',
    [string]$PgPassword = $env:ORGAUTH_PG_PASSWORD,
    [int]$Port = 18084,
    [string]$Tenant = 'T-DEMO',
    [string]$Party = 'P-DEMO-001',
    [string]$Assignment = '376912057481703424',
    [string]$ResourceOrg = '376913914413322240',
    [string]$PluginId = 'demo-plugin',
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($RepoRoot)) {
    $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
}
$pluginsRoot = Join-Path $RepoRoot 'plugins'
$pluginDir = Join-Path $pluginsRoot $PluginId
$sampleDir = Join-Path $RepoRoot 'samples\demo-plugin'
$settings = Join-Path $RepoRoot 'platform\backend\mvn-settings-local.xml'
$tmpDir = Join-Path $RepoRoot '_tmp'
New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null

function Resolve-AuthzJar {
    if (-not [string]::IsNullOrWhiteSpace($AuthzJar)) {
        if (-not (Test-Path -LiteralPath $AuthzJar)) { throw "authz jar 不存在：$AuthzJar" }
        return (Resolve-Path -LiteralPath $AuthzJar).Path
    }
    $candidates = @(
        (Join-Path $RepoRoot '_tmp\plugin-build\orgauth-authz\orgauth-authz-1.0.0-SNAPSHOT.jar'),
        (Join-Path $RepoRoot 'platform\backend\orgauth-authz\target\orgauth-authz-1.0.0-SNAPSHOT.jar')
    )
    foreach ($candidate in $candidates) {
        if (Test-Path -LiteralPath $candidate) { return (Resolve-Path -LiteralPath $candidate).Path }
    }
    throw '找不到 authz jar，请先 mvn package 或用 -AuthzJar 指定'
}

function Invoke-Check([string]$deptCode) {
    $body = @{
        tenant_id = $Tenant
        subject = @{ party_id = $Party; acting_assignment_id = $Assignment }
        action = 'order:delete'
        resource = @{
            type = 'order'
            id = 'O-PLUGIN-E2E'
            context_attributes = @{ org_id = $ResourceOrg; dept_code = $deptCode }
        }
        context = @{ as_of = $null; as_known_at = $null; dimension = $null }
    } | ConvertTo-Json -Depth 8
    $response = Invoke-RestMethod -Uri "http://127.0.0.1:$Port/api/v1/check" -Method Post `
        -Headers @{ 'X-Tenant-Id' = $Tenant } -ContentType 'application/json; charset=utf-8' `
        -Body ([Text.Encoding]::UTF8.GetBytes($body))
    return $response.data
}

function Start-Authz([string]$tag) {
    $log = Join-Path $tmpDir "plugin-e2e-$tag.log"
    $err = Join-Path $tmpDir "plugin-e2e-$tag.err.log"
    Remove-Item $log, $err -ErrorAction SilentlyContinue
    $env:ORGAUTH_INTERNAL_TOKEN = 'dev-internal-secret'
    $process = Start-Process -FilePath 'java' `
        -ArgumentList @('-Dfile.encoding=UTF-8', '-jar', $script:AuthzJar,
            '--spring.profiles.active=local', "--server.port=$Port") `
        -WorkingDirectory $RepoRoot -RedirectStandardOutput $log -RedirectStandardError $err `
        -PassThru -WindowStyle Hidden
    for ($i = 0; $i -lt 90; $i++) {
        Start-Sleep -Seconds 1
        if (Test-NetConnection -ComputerName 127.0.0.1 -Port $Port -InformationLevel Quiet -WarningAction SilentlyContinue) {
            return [pscustomobject]@{ Process = $process; Log = $log }
        }
    }
    Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue
    Write-Host '--- authz 启动失败，日志尾部 ---' -ForegroundColor Red
    Get-Content $log -Tail 60 -ErrorAction SilentlyContinue
    throw "authz 在 $Port 端口未就绪"
}

function Stop-Authz($handle) {
    if ($null -ne $handle -and $null -ne $handle.Process) {
        Stop-Process -Id $handle.Process.Id -Force -ErrorAction SilentlyContinue
    }
    for ($i = 0; $i -lt 30; $i++) {
        Start-Sleep -Milliseconds 500
        if (-not (Test-NetConnection -ComputerName 127.0.0.1 -Port $Port -InformationLevel Quiet -WarningAction SilentlyContinue)) {
            return
        }
    }
}

function Get-LatestDecision {
    $env:PGPASSWORD = $PgPassword
    $sql = "select decision from orgauth_authz.authz_decision_log where tenant_id='$Tenant' order by created_at desc limit 1;"
    $value = & $PsqlPath -h 127.0.0.1 -U $PgUser -d $DbName -t -A -c $sql 2>$null
    return ($value | Out-String).Trim()
}

function Get-LatestSpiUsed {
    $env:PGPASSWORD = $PgPassword
    $sql = "select coalesce(spi_used::text,'') from orgauth_authz.authz_decision_log where tenant_id='$Tenant' order by created_at desc limit 1;"
    $value = & $PsqlPath -h 127.0.0.1 -U $PgUser -d $DbName -t -A -c $sql 2>$null
    return ($value | Out-String).Trim()
}

function Assert-Decision([string]$actual, [string]$expected, [string]$scene) {
    if ($actual -ne $expected) {
        throw "[$scene] 期望 decision=$expected，实际=$actual"
    }
    Write-Host ("  [OK] {0} -> {1}" -f $scene, $actual) -ForegroundColor Green
}

if (-not (Test-Path -LiteralPath $PsqlPath)) { throw "psql 不存在：$PsqlPath" }
$script:AuthzJar = Resolve-AuthzJar

if (-not (Test-Path -LiteralPath (Join-Path $sampleDir 'target\plugin.jar'))) {
    if ($SkipBuild) { throw 'samples/demo-plugin/target/plugin.jar 不存在，且指定了 -SkipBuild' }
    Write-Host '[BUILD] 构建 demo 插件...' -ForegroundColor Cyan
    Push-Location $sampleDir
    try {
        & mvn -s $settings -B package
        if ($LASTEXITCODE -ne 0) { throw 'demo 插件构建失败' }
    } finally {
        Pop-Location
    }
}

Write-Host '[INSTALL] 安装 demo 插件到 plugins/' -ForegroundColor Cyan
New-Item -ItemType Directory -Force -Path $pluginDir | Out-Null
Copy-Item (Join-Path $sampleDir 'target\plugin.jar') (Join-Path $pluginDir 'plugin.jar') -Force
Copy-Item (Join-Path $sampleDir 'manifest.json') (Join-Path $pluginDir 'manifest.json') -Force

$handle = $null
try {
    Write-Host '[START] 启动 authz（插件已安装）...' -ForegroundColor Cyan
    $handle = Start-Authz 'with-plugin'
    Write-Host '--- 插件加载日志 ---'
    Select-String -Path $handle.Log -Pattern '\[plugins\]|L2 扩展点 ScopeResolver' | ForEach-Object { $_.Line }

    $match = Invoke-Check 'OU-DEMO-A'
    Assert-Decision $match.decision 'ALLOW' '匹配前缀 OU-DEMO-A'
    Start-Sleep -Milliseconds 800
    $spi = Get-LatestSpiUsed
    if ($spi -notmatch 'demo-plugin:DeptPrefixScopeResolver') {
        throw "spi_used 未记录插件实现：$spi"
    }
    Write-Host "  [OK] spi_used 含插件实现：$spi" -ForegroundColor Green

    $miss = Invoke-Check 'HR-'
    Assert-Decision $miss.decision 'DENY' '不匹配前缀 HR-'
    if ($miss.reason -notmatch 'SPI_SCOPE_EMPTY') {
        throw "期望 SPI_SCOPE_EMPTY，实际：$($miss.reason)"
    }

    Stop-Authz $handle
    $handle = $null

    Write-Host '[REMOVE] 删除插件并重启...' -ForegroundColor Cyan
    Remove-Item $pluginDir -Recurse -Force
    $handle = Start-Authz 'without-plugin'
    Select-String -Path $handle.Log -Pattern '\[plugins\]|L2 扩展点 ScopeResolver' | ForEach-Object { $_.Line }

    $fallback = Invoke-Check 'HR-'
    Assert-Decision $fallback.decision 'ALLOW' '删插件后同一请求'
    Start-Sleep -Milliseconds 800
    $spiAfter = Get-LatestSpiUsed
    if (-not [string]::IsNullOrWhiteSpace($spiAfter)) {
        throw "删插件后 spi_used 应为 NULL，实际：$spiAfter"
    }
    Write-Host '  [OK] 删插件后 spi_used 为 NULL，行为回落默认实现' -ForegroundColor Green

    Write-Host ''
    Write-Host '===== 实测通过 =====' -ForegroundColor Green
    Write-Host '  装插件：ALLOW / spi_used=demo-plugin:DeptPrefixScopeResolver@1.0.0'
    Write-Host '  不匹配：DENY / SPI_SCOPE_EMPTY'
    Write-Host '  删插件：ALLOW / spi_used=NULL'
} finally {
    Stop-Authz $handle
    if (Test-Path -LiteralPath $pluginDir) {
        Remove-Item $pluginDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}
