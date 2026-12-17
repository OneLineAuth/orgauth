#Requires -Version 5.1
<#
.SYNOPSIS
    OrgAuth · 一键把演示库重置为模板库状态（Windows）。

.DESCRIPTION
    背景：D9 门禁已回收业务表的 DELETE/TRUNCATE 权限，不能“清空再灌”。
    本脚本用模板库重建演示库：
      1. 安全闸：-Confirm + 库名白名单（orgauth*，拒绝 prod/prd/生产）
      2. 停三个后端服务（复用平台/backend/start-all.ps1 -Stop）
      3. DROP DATABASE <演示库> WITH (FORCE)
         CREATE DATABASE <演示库> TEMPLATE <模板库>
      4. 起服务（start-all.ps1）
      5. 冒烟：登录 + 一次 /check，断言响应里有 decision；失败打印日志路径并 exit 2
      6. 写 platform/.demo/reset.log（时间、耗时、结果、表数、演示环境声明）

    幂等：可反复执行；重复执行仍是“drop + 从模板重建”。

.EXAMPLE
    $env:ORGAUTH_PG_PASSWORD='******'
    pwsh -File platform/scripts/demo-reset.ps1 -Confirm
#>
[CmdletBinding()]
param(
    [string]$DbName = 'orgauth',
    [string]$TemplateDb = 'orgauth_demo_template',
    [string]$DbHost = '127.0.0.1',
    [int]$DbPort = 5432,
    [string]$PgUser = 'orgauth_migrator',
    [string]$Password = '',
    [string]$MaintenanceDb = 'postgres',
    [string]$PsqlPath = '',
    [string]$StartAllPath = '',
    [int]$OrgPort = 18081,
    [int]$AssignPort = 18083,
    [int]$AuthzPort = 18084,
    [string]$AdminUser = 'admin',
    [string]$AdminPassword = 'admin',
    [string]$DemoTenant = 'T-DEMO',
    [string]$DemoParty = 'P-DEMO-001',
    [string]$DemoAssignmentId = '',
    [string]$DemoOrgCode = 'OC-GROUP',
    [string]$LogDir = '',
    [switch]$SkipServices,
    [switch]$Confirm
)

$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
$env:PGCLIENTENCODING = 'UTF8'

$ScriptDir = $PSScriptRoot
$PlatformDir = Split-Path -Parent $ScriptDir
if ([string]::IsNullOrWhiteSpace($StartAllPath)) {
    $StartAllPath = Join-Path $PlatformDir 'backend\start-all.ps1'
}
if ([string]::IsNullOrWhiteSpace($LogDir)) {
    $LogDir = Join-Path $PlatformDir '.demo\logs'
}
try {
    New-Item -ItemType Directory -Force -Path $LogDir | Out-Null
} catch {
    # 受限环境（只读目录/沙箱）下退回系统临时目录，日志功能不阻断重置
    $LogDir = Join-Path $env:TEMP ('orgauth-demo-logs-' + [Guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Force -Path $LogDir | Out-Null
}
$ResetLog = Join-Path (Split-Path -Parent $LogDir) 'reset.log'

$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$transcriptPath = Join-Path $LogDir "reset-$stamp.transcript.log"
$startedAt = Get-Date
$script:ExitCode = 0
$script:FailMessage = ''
$script:TableCount = 'n/a'
$script:TranscriptOn = $false
$script:InMain = $false
$script:TargetLocked = $false

function Say([string]$m) { Write-Host "`n==> $m" -ForegroundColor Cyan }
function Ok([string]$m) { Write-Host "  [OK]   $m" -ForegroundColor Green }
function Info([string]$m) { Write-Host "  [INFO] $m" -ForegroundColor DarkGray }
function Warn([string]$m) { Write-Host "  [WARN] $m" -ForegroundColor Yellow }
function Fail([string]$m, [int]$Code = 1) {
    $script:ExitCode = $Code
    $script:FailMessage = $m
    if (-not $script:InMain) {
        Write-Host "  [FAIL] $m" -ForegroundColor Red
        exit $Code
    }
    throw $m
}

function Write-ResetLog([string]$Result) {
    $elapsed = ((Get-Date) - $startedAt).TotalSeconds
    $line = ('{0} | result={1} | duration={2:n1}s | tables={3} | db={4} | template={5} | note=本环境为演示环境，数据已被重置（重置前不归档） | message={6}' -f `
        (Get-Date).ToString('yyyy-MM-ddTHH:mm:sszzz'), $Result, $elapsed, $script:TableCount, $DbName, $TemplateDb, ($script:FailMessage -replace '\s+', ' '))
    try { Add-Content -LiteralPath $ResetLog -Value $line -Encoding UTF8 } catch { }
}

# ---------------------------------------------------------------------------
# 安全闸
# ---------------------------------------------------------------------------
function Assert-SafeDbName([string]$Name, [string]$Role) {
    if ([string]::IsNullOrWhiteSpace($Name)) { Fail "$Role 库名不能为空" }
    if ($Name -match '(?i)prod|prd|生产') {
        Fail ("拒绝：{0} 库名『{1}』含生产字样（prod/prd/生产）——本工具绝不用于生产" -f $Role, $Name)
    }
    if ($Name -notmatch '^orgauth') {
        Fail ("拒绝：{0} 库名『{1}』不在白名单（只允许 orgauth*）" -f $Role, $Name)
    }
    if ($Name -notmatch '^[A-Za-z0-9_]+$') {
        Fail ("拒绝：{0} 库名『{1}』含非法字符（只允许字母/数字/下划线）" -f $Role, $Name)
    }
}
Assert-SafeDbName $DbName '演示'
Assert-SafeDbName $TemplateDb '模板'
if ($DbName -eq $TemplateDb) { Fail '演示库与模板库不能同名' }

if (-not $Confirm) {
    Write-Host ''
    Write-Host '  [安全闸] 重置会删除演示库并从模板重建，必须显式加 -Confirm。' -ForegroundColor Yellow
    Write-Host ("  演示库：{0}    ← TEMPLATE    {1}" -f $DbName, $TemplateDb) -ForegroundColor Yellow
    Write-Host '  重新执行：pwsh -File platform/scripts/demo-reset.ps1 -Confirm' -ForegroundColor Yellow
    exit 1
}
if (-not (Test-Path -LiteralPath $StartAllPath)) { Fail "找不到 start-all.ps1：$StartAllPath" }

try {
    $script:InMain = $true
    try { Start-Transcript -LiteralPath $transcriptPath -Force | Out-Null; $script:TranscriptOn = $true } catch { }

    # -----------------------------------------------------------------------
    # psql
    # -----------------------------------------------------------------------
    function Resolve-Psql([string]$Candidate) {
        if (-not [string]::IsNullOrWhiteSpace($Candidate) -and (Test-Path -LiteralPath $Candidate)) {
            return (Resolve-Path -LiteralPath $Candidate).Path
        }
        $cmd = Get-Command 'psql' -ErrorAction SilentlyContinue
        if ($cmd -and $cmd.CommandType -eq 'Application') { return $cmd.Source }
        foreach ($p in @('D:\SoftWare\install\PostGreSQL13\bin\psql.exe',
                         'C:\Program Files\PostgreSQL\16\bin\psql.exe',
                         'C:\Program Files\PostgreSQL\15\bin\psql.exe')) {
            if (Test-Path -LiteralPath $p) { return $p }
        }
        Fail '找不到 psql：请用 -PsqlPath 指向 psql.exe'
    }
    $script:Psql = Resolve-Psql $PsqlPath
    if ([string]::IsNullOrWhiteSpace($Password)) {
        $Password = if ($env:ORGAUTH_PG_PASSWORD) { $env:ORGAUTH_PG_PASSWORD } elseif ($env:PGPASSWORD) { $env:PGPASSWORD } else { '' }
    }
    if ([string]::IsNullOrWhiteSpace($Password)) {
        Fail '未提供数据库口令：设置 ORGAUTH_PG_PASSWORD / PGPASSWORD，或传 -Password'
    }
    $env:PGPASSWORD = $Password

    function Invoke-Psql {
        param([string]$Database, [string[]]$Arguments, [switch]$AllowFail)
        $all = @('-h', $DbHost, '-p', "$DbPort", '-U', $PgUser, '-d', $Database, '-X', '-v', 'ON_ERROR_STOP=1') + $Arguments
        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            $output = & $script:Psql @all 2>&1
            $code = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevEap
        }
        if ($code -ne 0 -and -not $AllowFail) {
            $text = ($output | ForEach-Object { "$_" }) -join "`n"
            Fail ("psql 失败（库 {0}，exit={1}）：{2}" -f $Database, $code, $text)
        }
        return [pscustomobject]@{ ExitCode = $code; Output = @($output) }
    }
    function Get-Scalar([string]$Database, [string]$Sql) {
        $r = Invoke-Psql $Database @('-tA', '-q', '-c', $Sql)
        return (($r.Output | ForEach-Object { "$_" }) -join "`n").Trim()
    }
    function Get-TableCount {
        try {
            return Get-Scalar $DbName ("SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int') AND c.relkind IN ('r','p') AND NOT c.relispartition")
        } catch { return 'n/a' }
    }

    Say '0/6 前置检查'
    Info "psql：$script:Psql"
    Info ("目标：{0}:{1}  用户：{2}  演示库：{3}  模板：{4}" -f $DbHost, $DbPort, $PgUser, $DbName, $TemplateDb)
    $null = Get-Scalar $MaintenanceDb 'SELECT 1'
    $tplExists = Get-Scalar $MaintenanceDb ("SELECT 1 FROM pg_database WHERE datname = '{0}'" -f $TemplateDb)
    if ($tplExists -ne '1') {
        Fail ("模板库不存在：{0}。先执行：pwsh -File platform/scripts/demo-snapshot.ps1 -Confirm" -f $TemplateDb)
    }
    Ok '数据库连接正常，模板库存在'

    # -----------------------------------------------------------------------
    # 1. 停服务
    # -----------------------------------------------------------------------
    if (-not $SkipServices) {
        Say '1/6 停止三个后端服务'
        $shellExe = Join-Path $PSHOME $(if ($PSVersionTable.PSEdition -eq 'Core') { 'pwsh.exe' } else { 'powershell.exe' })
        if (-not (Test-Path -LiteralPath $shellExe)) { $shellExe = 'powershell.exe' }
        & $shellExe -NoProfile -ExecutionPolicy Bypass -File $StartAllPath -Stop | Out-Null
        # 兜底：按监听端口找 PID 再停（某些受限会话里 Get-CimInstance 不可用）
        $netstat = & netstat.exe -ano 2>$null
        foreach ($p in @($OrgPort, $AssignPort, $AuthzPort)) {
            foreach ($line in @($netstat | Select-String -Pattern (':{0}\s' -f $p) | Select-String 'LISTENING')) {
                $parts = ($line.Line -split '\s+') | Where-Object { $_ -ne '' }
                $procId = 0
                if ([int]::TryParse($parts[-1], [ref]$procId) -and $procId -gt 0) {
                    Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue
                }
            }
        }
        $deadline = (Get-Date).AddSeconds(30)
        do {
            Start-Sleep -Milliseconds 500
            $open = @(@($OrgPort, $AssignPort, $AuthzPort) | Where-Object {
                    try { $c = New-Object Net.Sockets.TcpClient; $c.Connect('127.0.0.1', $_); $c.Close(); $true } catch { $false }
                })
        } while ($open.Count -gt 0 -and (Get-Date) -lt $deadline)
        if ($open.Count -gt 0) { Warn ("端口仍被占用：{0}（继续尝试重置）" -f ($open -join ',')) }
        Ok '服务已停止'
    } else {
        Say '1/6 跳过停服务（-SkipServices）'
    }

    # -----------------------------------------------------------------------
    # 2. 断连接
    # -----------------------------------------------------------------------
    Say '2/6 断开数据库连接'
    $targetExists = Get-Scalar $MaintenanceDb ("SELECT 1 FROM pg_database WHERE datname = '{0}'" -f $DbName)
    if ($targetExists -eq '1') {
        # 禁止新连接，避免应用连接池在 DROP/CREATE 期间反复重连
        $null = Invoke-Psql $MaintenanceDb @('-c', ("ALTER DATABASE ""{0}"" WITH ALLOW_CONNECTIONS false" -f $DbName))
        $script:TargetLocked = $true
    }
    $connSql = "SELECT count(*) FROM pg_stat_activity WHERE datname IN ('{0}','{1}')" -f $DbName, $TemplateDb
    $conns = Get-Scalar $MaintenanceDb $connSql
    if ([int]$conns -gt 0) {
        Warn ("仍有 {0} 个连接，正在终止" -f $conns)
        $null = Invoke-Psql $MaintenanceDb @('-c', ("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname IN ('{0}','{1}') AND pid <> pg_backend_pid()" -f $DbName, $TemplateDb))
        Start-Sleep -Milliseconds 800
    }
    $conns = Get-Scalar $MaintenanceDb $connSql
    if ([int]$conns -gt 0) { Fail "仍有 $conns 个连接，无法重建演示库" }
    Ok '已无连接'

    # -----------------------------------------------------------------------
    # 3. DROP + CREATE TEMPLATE
    # -----------------------------------------------------------------------
    Say '3/6 从模板重建演示库'
    $null = Invoke-Psql $MaintenanceDb @('-c', ("DROP DATABASE IF EXISTS ""{0}"" WITH (FORCE)" -f $DbName))
    Ok "已删除演示库：$DbName"
    $null = Invoke-Psql $MaintenanceDb @('-c', ("CREATE DATABASE ""{0}"" TEMPLATE ""{1}""" -f $DbName, $TemplateDb))
    Ok ("已从模板重建：{0} ← TEMPLATE {1}" -f $DbName, $TemplateDb)
    $null = Invoke-Psql $MaintenanceDb @('-c', ("ALTER DATABASE ""{0}"" WITH ALLOW_CONNECTIONS true" -f $DbName))
    $script:TargetLocked = $false
    $script:TableCount = Get-TableCount
    Info "当前表数：$script:TableCount"

    # -----------------------------------------------------------------------
    # 4. 起服务
    # -----------------------------------------------------------------------
    if (-not $SkipServices) {
        Say '4/6 启动三个后端服务'
        # 演示环境固定本地管理员模式（登录冒烟需要）；不用于生产。
        $env:DB_HOST = $DbHost
        $env:DB_PORT = "$DbPort"
        $env:DB_NAME = $DbName
        $env:DB_USER = $PgUser
        $env:DB_PASSWORD = $Password
        $env:SPRING_DATASOURCE_URL = "jdbc:postgresql://${DbHost}:${DbPort}/${DbName}"
        $env:SPRING_DATASOURCE_USERNAME = $PgUser
        $env:SPRING_DATASOURCE_PASSWORD = $Password
        $env:ORGAUTH_INTERNAL_TOKEN = 'demo-reset-internal-secret'
        $env:ORGAUTH_ADMIN_AUTH_MODE = 'local'
        $env:ORGAUTH_ADMIN_TOKEN_SECRET = 'demo-reset-token-secret'
        $env:ORGAUTH_LOCAL_ADMIN_USERNAME = $AdminUser
        $env:ORGAUTH_LOCAL_ADMIN_PASSWORD = $AdminPassword
        $env:ORGAUTH_LOCAL_ADMIN_TENANT = $DemoTenant
        $env:ORGAUTH_LOCAL_ADMIN_PARTY = $DemoParty
        $env:ORGAUTH_CHECK_REQUIRE_API_KEY = 'false'
        $env:ORGAUTH_RATE_LIMIT_ENABLED = 'false'
        $env:ORGAUTH_ORG_PORT = "$OrgPort"
        $env:ORGAUTH_ASSIGN_PORT = "$AssignPort"
        $env:ORGAUTH_AUTHZ_PORT = "$AuthzPort"
        $env:ORGAUTH_ORG_BASE_URL = "http://127.0.0.1:$OrgPort"
        $env:ORGAUTH_ASSIGN_BASE_URL = "http://127.0.0.1:$AssignPort"

        $shellExe = Join-Path $PSHOME $(if ($PSVersionTable.PSEdition -eq 'Core') { 'pwsh.exe' } else { 'powershell.exe' })
        if (-not (Test-Path -LiteralPath $shellExe)) { $shellExe = 'powershell.exe' }
        # 不用 Start-Process 重定向：Java 子进程会继承管道，脚本退出后可能随管道关闭而退出。
        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            & $shellExe -NoProfile -ExecutionPolicy Bypass -File $StartAllPath `
                -OrgPort "$OrgPort" -AssignPort "$AssignPort" -AuthzPort "$AuthzPort"
            $startCode = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevEap
        }
        if ($null -eq $startCode) { $startCode = 0 }   # 受限会话里 ExitCode 可能为空，以端口/健康检查为准
        if ($startCode -ne 0) {
            foreach ($f in @($transcriptPath)) {
                if (Test-Path -LiteralPath $f) {
                    Get-Content -LiteralPath $f -Tail 40 -Encoding UTF8 -ErrorAction SilentlyContinue |
                        ForEach-Object { Write-Host "  $_" -ForegroundColor DarkGray }
                }
            }
            Fail ("服务启动失败（start-all exit={0}）。日志：{1}" -f $startCode, $transcriptPath)
        }
        Ok '三个服务已启动'
    } else {
        Say '4/6 跳过启动服务（-SkipServices）'
    }

    if ($SkipServices) {
        Say '5/6 跳过冒烟（-SkipServices）'
        Say '6/6 完成'
        $script:ExitCode = 0
    } else {
        # -------------------------------------------------------------------
        # 5. 冒烟：登录 + /check
        # -------------------------------------------------------------------
        Say '5/6 冒烟（登录 + /check）'
        $healthDeadline = (Get-Date).AddSeconds(60)
        do {
            Start-Sleep -Milliseconds 800
            try {
                $r = Invoke-WebRequest -Uri ("http://127.0.0.1:{0}/health" -f $AuthzPort) -UseBasicParsing -TimeoutSec 3
                $authzUp = ($r.StatusCode -eq 200)
            } catch { $authzUp = $false }
        } while (-not $authzUp -and (Get-Date) -lt $healthDeadline)
        if (-not $authzUp) {
            foreach ($f in @($transcriptPath, $ResetLog)) {
                if (Test-Path -LiteralPath $f) {
                    Write-Host ''
                    Write-Host "  --- $f (tail) ---" -ForegroundColor DarkGray
                    Get-Content -LiteralPath $f -Tail 40 -Encoding UTF8 -ErrorAction SilentlyContinue |
                        ForEach-Object { Write-Host "  $_" -ForegroundColor DarkGray }
                }
            }
            Fail ("authz /health 未就绪。日志：{0}；{1}" -f $transcriptPath, $ResetLog) 2
        }

        $orgId = ''
        try {
            $orgResult = Invoke-Psql $DbName @('-tA', '-q', '-c', ("SELECT set_config('app.current_tenant', '{0}', false); SELECT org_unit_id FROM orgauth_org.org_unit WHERE tenant_id = '{0}' AND org_code = '{1}' AND transaction_to = 'infinity' LIMIT 1" -f $DemoTenant, $DemoOrgCode))
            $orgLines = @($orgResult.Output | ForEach-Object { "$_" } | Where-Object { $_ -match '\S' })
            if ($orgLines.Count -gt 0) { $orgId = $orgLines[-1].Trim() }
        } catch { $orgId = '' }
        if ([string]::IsNullOrWhiteSpace($orgId) -or $orgId -match '\s') {
            Fail ("未找到演示组织（tenant={0}, org_code={1}）" -f $DemoTenant, $DemoOrgCode)
        }

        $decision = ''
        $lastError = ''
        $usedLogin = $false
        for ($attempt = 1; $attempt -le 3; $attempt++) {
            $token = ''
            try {
                $loginBody = @{ username = $AdminUser; password = $AdminPassword } | ConvertTo-Json -Compress
                $login = Invoke-RestMethod -Uri ("http://127.0.0.1:{0}/api/v1/auth/login" -f $AuthzPort) `
                    -Method Post -ContentType 'application/json; charset=utf-8' -Body $loginBody -TimeoutSec 20
                $token = $login.data.access_token
                if ([string]::IsNullOrWhiteSpace($token)) { throw '登录响应没有 data.access_token' }
            } catch {
                # dev 模式没有本地登录端点：退回 X-Tenant-Id/X-Actor-Id（仅本机演示）
                $lastError = if ($_.ErrorDetails -and $_.ErrorDetails.Message) { $_.ErrorDetails.Message } else { $_.Exception.Message }
            }
            try {
                $checkBody = @{
                    subject  = @{ party_id = $DemoParty }
                    action   = 'org:read'
                    resource = @{ type = 'org'; id = $orgId; context_attributes = @{ org_id = $orgId } }
                }
                if (-not [string]::IsNullOrWhiteSpace($DemoAssignmentId)) {
                    $checkBody.subject.acting_assignment_id = $DemoAssignmentId
                }
                $checkBody = $checkBody | ConvertTo-Json -Depth 8 -Compress
                $headers = @{}
                if (-not [string]::IsNullOrWhiteSpace($token)) {
                    $headers['Authorization'] = "Bearer $token"
                } else {
                    $headers['X-Tenant-Id'] = $DemoTenant
                    $headers['X-Actor-Id'] = $DemoParty
                }
                $resp = Invoke-RestMethod -Uri ("http://127.0.0.1:{0}/api/v1/check" -f $AuthzPort) `
                    -Method Post -ContentType 'application/json; charset=utf-8' -Body $checkBody -TimeoutSec 20 `
                    -Headers $headers
                $decision = "$($resp.data.decision)"
                if ([string]::IsNullOrWhiteSpace($decision)) { throw '响应缺少 data.decision' }
                $usedLogin = -not [string]::IsNullOrWhiteSpace($token)
                $lastError = ''
                break
            } catch {
                $lastError = if ($_.ErrorDetails -and $_.ErrorDetails.Message) { $_.ErrorDetails.Message } else { $_.Exception.Message }
                Start-Sleep -Seconds 2
            }
        }
        if ([string]::IsNullOrWhiteSpace($decision)) {
            Write-Host ''
            Write-Host '  [FAIL] 冒烟失败：登录或 /check 未返回 decision' -ForegroundColor Red
            Write-Host "  reason：$lastError" -ForegroundColor Red
            Write-Host '  日志路径：' -ForegroundColor Yellow
            foreach ($f in @($transcriptPath, $ResetLog)) {
                Write-Host ("    - {0}" -f $f) -ForegroundColor Yellow
            }
            Fail ("冒烟失败：登录或 /check 未返回 decision（{0}）" -f $lastError) 2
        }
        Ok ("冒烟通过：decision = {0}（tenant={1}, party={2}, org={3}, auth={4}）" -f $decision, $DemoTenant, $DemoParty, $orgId, $(if ($usedLogin) { 'login' } else { 'dev-header' }))

        Say '6/6 完成'
        Write-Host ("  演示库 {0} 已重置为模板 {1} 的初始态（重置前未归档）" -f $DbName, $TemplateDb) -ForegroundColor Green
        Write-Host '  注意：本环境为演示环境，数据已被重置。' -ForegroundColor Yellow
        $script:ExitCode = 0
    }
} catch {
    if ($script:ExitCode -eq 0) { $script:ExitCode = 1 }
    Write-Host ''
    Write-Host ("  [FAIL] {0}" -f $_.Exception.Message) -ForegroundColor Red
    if ($script:ExitCode -eq 2) {
        Write-Host '  冒烟失败，退出码 2。请按上面的日志路径排查。' -ForegroundColor Yellow
    }
} finally {
    if ($script:TranscriptOn) { try { Stop-Transcript | Out-Null } catch { } }
    if ($script:TargetLocked -and (Get-Command Get-Scalar -ErrorAction SilentlyContinue)) {
        try {
            $exists = Get-Scalar $MaintenanceDb ("SELECT 1 FROM pg_database WHERE datname = '{0}'" -f $DbName)
            if ($exists -eq '1') {
                $null = Invoke-Psql $MaintenanceDb @('-c', ("ALTER DATABASE ""{0}"" WITH ALLOW_CONNECTIONS true" -f $DbName)) -AllowFail
            }
        } catch { }
    }
    if (Get-Command Get-TableCount -ErrorAction SilentlyContinue) {
        try { $script:TableCount = Get-TableCount } catch { }
    }
    Write-ResetLog $(if ($script:ExitCode -eq 0) { 'OK' } else { 'FAIL' })
}
exit $script:ExitCode
