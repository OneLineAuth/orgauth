# =============================================================================
# OrgAuth · 外部存活探活 + 告警（Windows PowerShell 5.1，不依赖 PS7）
#
# 探测：org / assign / authz 的 /health、PostgreSQL SELECT 1，可选 verify 表数快查。
# 每项独立执行并输出一行；任一失败退出码 1。-Quiet 仅在异常时输出。
#
# 告警：ORGAUTH_ALERT_WEBHOOK（HTTP POST JSON）或 ORGAUTH_ALERT_CMD（任意命令）。
#       连续失败达到阈值（默认 2）才发；告警失败只记日志，不改探测退出码。
#
# 依赖：Windows 自带 curl.exe（HTTP）、psql（DB 探活）；不用 jq / nc。
# =============================================================================
#Requires -Version 5.1
[CmdletBinding()]
param(
    [string]$OrgUrl = '',
    [string]$AssignUrl = '',
    [string]$AuthzUrl = '',
    [string]$DbConnection = '',
    [string]$DbHost = '',
    [int]$DbPort = 0,
    [string]$DbName = '',
    [string]$DbUser = '',
    [string]$DbPassword = '',
    [string]$PsqlPath = '',
    [string]$CurlPath = '',
    [int]$TimeoutSec = 0,
    [switch]$Verify,
    [switch]$Quiet,
    [int]$FailureThreshold = 0,
    [string]$StateFile = '',
    [string]$AlertWebhook = '',
    [string]$AlertCmd = '',
    [string]$AlertFormat = '',
    [int]$AlertTimeoutSec = 0,
    [int]$AlertRetrySec = 0,
    [int]$ExpectedTables = 0
)

$ErrorActionPreference = 'Continue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

function Get-EnvDefault {
    param([string]$Name, [string]$Default)
    $value = [Environment]::GetEnvironmentVariable($Name)
    if ([string]::IsNullOrWhiteSpace($value)) { return $Default }
    return $value
}

function Get-EnvInt {
    param([string]$Name, [int]$Default)
    $raw = [Environment]::GetEnvironmentVariable($Name)
    $parsed = 0
    if ($raw -and [int]::TryParse($raw, [ref]$parsed)) { return $parsed }
    return $Default
}

function Resolve-Executable {
    param([string]$Candidate, [string]$Fallback)
    if ([string]::IsNullOrWhiteSpace($Candidate)) { $Candidate = $Fallback }
    $cmd = Get-Command $Candidate -ErrorAction SilentlyContinue
    if ($cmd -and $cmd.CommandType -eq 'Application') { return $cmd.Source }
    return $Candidate
}

function Write-Log {
    param([string]$Message)
    try { [Console]::Error.WriteLine("[health] $Message") } catch { }
}

function Format-Detail {
    param($Value)
    $text = ($Value | ForEach-Object { "$_" }) -join ' '
    $text = $text -replace '\s+', ' '
    if ($text.Length -gt 200) { $text = $text.Substring(0, 200) + '...' }
    return $text.Trim()
}

# ---------------------------------------------------------------------------
# 默认值：参数 > 环境变量 > 约定默认
# ---------------------------------------------------------------------------
if ([string]::IsNullOrWhiteSpace($OrgUrl)) {
    $OrgUrl = Get-EnvDefault 'ORGAUTH_ORG_URL' ('http://127.0.0.1:' + (Get-EnvDefault 'ORGAUTH_ORG_PORT' '18081'))
}
if ([string]::IsNullOrWhiteSpace($AssignUrl)) {
    $AssignUrl = Get-EnvDefault 'ORGAUTH_ASSIGN_URL' ('http://127.0.0.1:' + (Get-EnvDefault 'ORGAUTH_ASSIGN_PORT' '18083'))
}
if ([string]::IsNullOrWhiteSpace($AuthzUrl)) {
    $AuthzUrl = Get-EnvDefault 'ORGAUTH_AUTHZ_URL' ('http://127.0.0.1:' + (Get-EnvDefault 'ORGAUTH_AUTHZ_PORT' '18084'))
}
if ([string]::IsNullOrWhiteSpace($DbConnection)) {
    $DbConnection = Get-EnvDefault 'ORGAUTH_DB_CONN' (Get-EnvDefault 'DATABASE_URL' '')
}
if ([string]::IsNullOrWhiteSpace($DbHost)) { $DbHost = Get-EnvDefault 'DB_HOST' '127.0.0.1' }
if ($DbPort -le 0) { $DbPort = Get-EnvInt 'DB_PORT' 5432 }
if ([string]::IsNullOrWhiteSpace($DbName)) { $DbName = Get-EnvDefault 'DB_NAME' 'orgauth' }
if ([string]::IsNullOrWhiteSpace($DbUser)) { $DbUser = Get-EnvDefault 'DB_USER' 'orgauth_app' }
if ([string]::IsNullOrWhiteSpace($DbPassword)) {
    $DbPassword = Get-EnvDefault 'DB_PASSWORD' (Get-EnvDefault 'PGPASSWORD' '')
}
if ([string]::IsNullOrWhiteSpace($PsqlPath)) { $PsqlPath = Get-EnvDefault 'ORGAUTH_PSQL' 'psql' }
if ([string]::IsNullOrWhiteSpace($CurlPath)) { $CurlPath = Get-EnvDefault 'ORGAUTH_CURL' 'curl.exe' }
if ($TimeoutSec -le 0) { $TimeoutSec = Get-EnvInt 'ORGAUTH_PROBE_TIMEOUT' 5 }
if ($FailureThreshold -le 0) { $FailureThreshold = Get-EnvInt 'ORGAUTH_ALERT_THRESHOLD' 2 }
if ([string]::IsNullOrWhiteSpace($AlertWebhook)) { $AlertWebhook = Get-EnvDefault 'ORGAUTH_ALERT_WEBHOOK' '' }
if ([string]::IsNullOrWhiteSpace($AlertCmd)) { $AlertCmd = Get-EnvDefault 'ORGAUTH_ALERT_CMD' '' }
if ([string]::IsNullOrWhiteSpace($AlertFormat)) { $AlertFormat = Get-EnvDefault 'ORGAUTH_ALERT_FORMAT' 'auto' }
if ($AlertTimeoutSec -le 0) { $AlertTimeoutSec = Get-EnvInt 'ORGAUTH_ALERT_TIMEOUT' 5 }
if ($AlertRetrySec -le 0) { $AlertRetrySec = Get-EnvInt 'ORGAUTH_ALERT_RETRY' 300 }
if ($ExpectedTables -le 0) { $ExpectedTables = Get-EnvInt 'ORGAUTH_EXPECTED_TABLES' 57 }

if ($TimeoutSec -lt 1 -or $FailureThreshold -lt 1 -or $AlertTimeoutSec -lt 1 -or $ExpectedTables -lt 1) {
    Write-Log '超时/阈值/表数下限必须为正整数'
    exit 2
}

if ([string]::IsNullOrWhiteSpace($StateFile)) {
    $base = $env:ProgramData
    if ([string]::IsNullOrWhiteSpace($base)) { $base = $env:TEMP }
    $preferredDir = Join-Path $base 'OrgAuth'
    try {
        if (-not (Test-Path -LiteralPath $preferredDir)) {
            New-Item -ItemType Directory -Force -Path $preferredDir -ErrorAction Stop | Out-Null
        }
        $StateFile = Join-Path $preferredDir 'health-probe.state'
    } catch {
        $StateFile = Join-Path $env:TEMP 'orgauth-health-probe.state'
    }
}
$stateDir = Split-Path -Parent $StateFile
if ($stateDir -and -not (Test-Path -LiteralPath $stateDir)) {
    try { New-Item -ItemType Directory -Force -Path $stateDir -ErrorAction Stop | Out-Null } catch { }
}

$script:Curl = Resolve-Executable $CurlPath 'curl.exe'
$script:Psql = Resolve-Executable $PsqlPath 'psql'
$script:PsqlFound = $null -ne (Get-Command $script:Psql -ErrorAction SilentlyContinue)
$script:Failed = 0
$script:FailDetails = @()
$script:TmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ('orgauth-probe-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force -Path $script:TmpDir -ErrorAction SilentlyContinue | Out-Null

function Add-Pass {
    param([string]$Name, [string]$Detail)
    if (-not $Quiet) { Write-Output ("[PASS] {0,-8} {1}" -f $Name, $Detail) }
}

function Add-Fail {
    param([string]$Name, [string]$Detail)
    $script:Failed++
    $script:FailDetails += ("$Name`: $Detail")
    Write-Output ("[FAIL] {0,-8} {1}" -f $Name, $Detail)
}

function Invoke-Native {
    param([string]$Exe, [string[]]$Arguments)
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $output = @()
    $code = 1
    try {
        $output = @(& $Exe @Arguments 2>&1)
        $code = $LASTEXITCODE
    } catch {
        $output = @($_.Exception.Message)
        $code = 127
    } finally {
        $ErrorActionPreference = $previous
    }
    return [pscustomobject]@{ ExitCode = $code; Output = $output }
}

# ---------------------------------------------------------------------------
# 1) 三个服务 /health
# ---------------------------------------------------------------------------
function Test-Service {
    param([string]$Name, [string]$BaseUrl)
    $bodyFile = Join-Path $script:TmpDir ("$Name.body")
    $url = $BaseUrl.TrimEnd('/') + '/health'
    $result = Invoke-Native $script:Curl @(
        '-sS', '--connect-timeout', "$TimeoutSec", '--max-time', "$TimeoutSec",
        '-o', $bodyFile, '-w', '%{http_code}', $url
    )
    $body = ''
    if (Test-Path -LiteralPath $bodyFile) {
        try { $body = [System.IO.File]::ReadAllText($bodyFile) } catch { }
    }
    if ($result.ExitCode -ne 0) {
        Add-Fail $Name ("curl exit {0}: {1}" -f $result.ExitCode, (Format-Detail $result.Output))
        return
    }
    $code = (Format-Detail $result.Output)
    if ($code -ne '200') {
        Add-Fail $Name ("HTTP {0}: {1}" -f $code, (Format-Detail $body))
        return
    }
    if ($body -notmatch '"status"\s*:\s*"UP"') {
        Add-Fail $Name ("HTTP 200 but status!=UP: " + (Format-Detail $body))
        return
    }
    if ($body -notmatch '"db"\s*:\s*"UP"') {
        Add-Fail $Name ("HTTP 200 but db!=UP: " + (Format-Detail $body))
        return
    }
    Add-Pass $Name '/health 200 status=UP db=UP'
}

# ---------------------------------------------------------------------------
# 2) PostgreSQL SELECT 1 / 可选 verify 表数快查
# ---------------------------------------------------------------------------
function Invoke-Psql {
    param([string]$Sql)
    $arguments = @('-X', '-q', '-A', '-t', '-w')
    if ($DbConnection) {
        $arguments += @('-d', $DbConnection)
    } else {
        $arguments += @('-h', $DbHost, '-p', "$DbPort", '-U', $DbUser, '-d', $DbName)
    }
    $arguments += @('-c', $Sql)

    $oldPassword = $env:PGPASSWORD
    $oldTimeout = $env:PGCONNECT_TIMEOUT
    $oldOptions = $env:PGOPTIONS
    try {
        if ($DbPassword) { $env:PGPASSWORD = $DbPassword }
        $env:PGCONNECT_TIMEOUT = "$TimeoutSec"
        $env:PGOPTIONS = "-c statement_timeout=$($TimeoutSec * 1000)"
        return Invoke-Native $script:Psql $arguments
    } finally {
        $env:PGPASSWORD = $oldPassword
        $env:PGCONNECT_TIMEOUT = $oldTimeout
        $env:PGOPTIONS = $oldOptions
    }
}

function Test-Db {
    if (-not $script:PsqlFound) {
        Add-Fail 'db' ("psql not found: {0}（安装 PostgreSQL 客户端或设 ORGAUTH_PSQL）" -f $script:Psql)
        return
    }
    $result = Invoke-Psql 'SELECT 1;'
    if ($result.ExitCode -ne 0) {
        Add-Fail 'db' ("psql exit {0}: {1}" -f $result.ExitCode, (Format-Detail $result.Output))
        return
    }
    $one = ((($result.Output | ForEach-Object { "$_" }) -join '') -replace '\s', '')
    if ($one -eq '1') {
        Add-Pass 'db' 'SELECT 1 -> 1'
    } else {
        Add-Fail 'db' ("unexpected SELECT 1 result: " + (Format-Detail $result.Output))
    }
}

function Test-Verify {
    if (-not $script:PsqlFound) {
        Add-Fail 'verify' ("psql not found: {0}" -f $script:Psql)
        return
    }
    $sql = "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int') AND c.relkind IN ('r','p') AND NOT c.relispartition AND NOT (n.nspname = 'orgauth_core' AND c.relname = 'schema_migration');"
    $result = Invoke-Psql $sql
    if ($result.ExitCode -ne 0) {
        Add-Fail 'verify' ("psql exit {0}: {1}" -f $result.ExitCode, (Format-Detail $result.Output))
        return
    }
    $countText = ((($result.Output | ForEach-Object { "$_" }) -join '') -replace '\s', '')
    $count = 0
    if (-not [int]::TryParse($countText, [ref]$count)) {
        Add-Fail 'verify' ("non-numeric table count: " + (Format-Detail $result.Output))
        return
    }
    if ($count -ge $ExpectedTables) {
        Add-Pass 'verify' ("tables=$count (>= $ExpectedTables)")
    } else {
        Add-Fail 'verify' ("tables=$count (< $ExpectedTables，迁移可能没跑全)")
    }
}

# ---------------------------------------------------------------------------
# 3) 连续失败状态（纯文本，便于排查）
# ---------------------------------------------------------------------------
$script:FailCount = 0
$script:Alerted = 0
$script:LastAttempt = 0

function Read-State {
    $script:FailCount = 0
    $script:Alerted = 0
    $script:LastAttempt = 0
    if (-not (Test-Path -LiteralPath $StateFile)) { return }
    try {
        Get-Content -LiteralPath $StateFile -ErrorAction Stop | ForEach-Object {
            $line = "$_"
            $index = $line.IndexOf('=')
            if ($index -le 0) { return }
            $key = $line.Substring(0, $index)
            $value = $line.Substring($index + 1)
            switch ($key) {
                'failures' {
                    $n = 0
                    if ([int]::TryParse($value, [ref]$n)) { $script:FailCount = $n }
                }
                'alerted' {
                    if ($value -eq '0' -or $value -eq '1') { $script:Alerted = [int]$value }
                }
                'last_attempt' {
                    $stamp = 0L
                    if ([long]::TryParse($value, [ref]$stamp)) { $script:LastAttempt = $stamp }
                }
            }
        }
    } catch {
        Write-Log ("WARN 无法读取状态文件 {0}: {1}" -f $StateFile, $_.Exception.Message)
    }
}

function Save-State {
    $text = "failures=$($script:FailCount)`nalerted=$($script:Alerted)`nlast_attempt=$($script:LastAttempt)`n"
    $tmp = "$StateFile.tmp.$PID"
    try {
        [System.IO.File]::WriteAllText($tmp, $text, (New-Object System.Text.UTF8Encoding($false)))
        Move-Item -LiteralPath $tmp -Destination $StateFile -Force -ErrorAction Stop
    } catch {
        Write-Log ("WARN 无法写状态文件 {0}: {1}" -f $StateFile, $_.Exception.Message)
        Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
    }
}

# ---------------------------------------------------------------------------
# 4) 告警出口：webhook / 命令；失败只记日志
# ---------------------------------------------------------------------------
function Get-Epoch {
    $epochBase = [DateTime]::SpecifyKind([DateTime]'1970-01-01', [DateTimeKind]::Utc)
    return [long](([DateTime]::UtcNow - $epochBase).TotalSeconds)
}

function Resolve-AlertFormat {
    if ([string]::IsNullOrWhiteSpace($AlertFormat) -or $AlertFormat -eq 'auto') {
        if ($AlertWebhook -match 'qyapi\.weixin\.qq\.com|wecom') { return 'wecom' }
        if ($AlertWebhook -match 'oapi\.dingtalk\.com|dingtalk') { return 'dingtalk' }
        return 'text'
    }
    switch ($AlertFormat.Trim().ToLowerInvariant()) {
        'text' { return 'text' }
        'generic' { return 'text' }
        'wecom' { return 'wecom' }
        'dingtalk' { return 'dingtalk' }
        default {
            Write-Log ("WARN 未知 alert-format: {0}，按 text 发送" -f $AlertFormat)
            return 'text'
        }
    }
}

function Send-Webhook {
    param([string]$Message)
    if ([string]::IsNullOrWhiteSpace($AlertWebhook)) { return $false }
    $format = Resolve-AlertFormat
    if ($format -eq 'text') {
        $payload = [ordered]@{ text = $Message }
    } else {
        $payload = [ordered]@{ msgtype = 'text'; text = [ordered]@{ content = $Message } }
    }
    $json = $payload | ConvertTo-Json -Depth 5 -Compress

    $payloadFile = Join-Path $script:TmpDir 'alert.json'
    try {
        [System.IO.File]::WriteAllText($payloadFile, $json, (New-Object System.Text.UTF8Encoding($false)))
    } catch {
        Write-Log ("WARN 无法写 webhook 请求体: {0}" -f $_.Exception.Message)
        return $false
    }

    $result = Invoke-Native $script:Curl @(
        '-sS', '--max-time', "$AlertTimeoutSec",
        '-o', 'NUL', '-w', '%{http_code}', '-X', 'POST',
        '-H', 'Content-Type: application/json',
        '--data-binary', "@$payloadFile", $AlertWebhook
    )
    if ($result.ExitCode -ne 0) {
        Write-Log ("WARN webhook curl exit {0}: {1}" -f $result.ExitCode, (Format-Detail $result.Output))
        return $false
    }
    $code = (Format-Detail $result.Output)
    if ($code -match '^2\d\d$') {
        Write-Log "ALERT webhook HTTP $code"
        return $true
    }
    Write-Log ("WARN webhook HTTP {0}" -f $code)
    return $false
}

function Send-AlertCommand {
    param([string]$Message, [string]$Subject)
    if ([string]::IsNullOrWhiteSpace($AlertCmd)) { return $false }

    $shell = $env:ComSpec
    if ([string]::IsNullOrWhiteSpace($shell)) { $shell = 'cmd.exe' }
    $oldMessage = $env:ORGAUTH_ALERT_MESSAGE
    $oldSubject = $env:ORGAUTH_ALERT_SUBJECT
    try {
        $env:ORGAUTH_ALERT_MESSAGE = $Message
        $env:ORGAUTH_ALERT_SUBJECT = $Subject
        $result = Invoke-Native $shell @('/c', $AlertCmd)
        if ($result.ExitCode -eq 0) {
            Write-Log 'ALERT cmd OK'
            return $true
        }
        Write-Log ("WARN alert cmd exit {0}: {1}" -f $result.ExitCode, (Format-Detail $result.Output))
        return $false
    } finally {
        $env:ORGAUTH_ALERT_MESSAGE = $oldMessage
        $env:ORGAUTH_ALERT_SUBJECT = $oldSubject
    }
}

function Send-Alert {
    $detail = ($script:FailDetails -join '; ')
    if ($detail.Length -gt 500) { $detail = $detail.Substring(0, 500) + '...' }
    $hostName = $env:COMPUTERNAME
    $timestamp = [DateTime]::UtcNow.ToString('yyyy-MM-ddTHH:mm:ssZ')
    $message = "[OrgAuth告警] host=$hostName time=$timestamp 连续失败=$($script:FailCount)(阈值=$FailureThreshold); $detail"
    $subject = "[OrgAuth] 健康探测连续失败 $($script:FailCount) 次 @ $hostName"

    $attempted = $false
    $ok = $false
    if ($AlertWebhook) {
        $attempted = $true
        if (Send-Webhook $message) { $ok = $true }
    }
    if ($AlertCmd) {
        $attempted = $true
        if (Send-AlertCommand $message $subject) { $ok = $true }
    }

    if (-not $attempted) {
        Write-Log 'WARN 未配置告警出口（ORGAUTH_ALERT_WEBHOOK / ORGAUTH_ALERT_CMD），本次仅记录'
        $script:Alerted = 1
        return
    }
    $script:LastAttempt = Get-Epoch
    if ($ok) {
        $script:Alerted = 1
    } else {
        Write-Log ("WARN 告警投递失败（failures={0}），{1}s 后重试" -f $script:FailCount, $AlertRetrySec)
    }
}

# ---------------------------------------------------------------------------
# 5) 主流程：所有探测跑完再判定；告警永远不影响退出码
# ---------------------------------------------------------------------------
Test-Service 'org' $OrgUrl
Test-Service 'assign' $AssignUrl
Test-Service 'authz' $AuthzUrl
Test-Db
if ($Verify) { Test-Verify }

Read-State
if ($script:Failed -eq 0) {
    $script:FailCount = 0
    $script:Alerted = 0
    $script:LastAttempt = 0
    Save-State
    Remove-Item -LiteralPath $script:TmpDir -Recurse -Force -ErrorAction SilentlyContinue
    exit 0
}

$script:FailCount++
$now = Get-Epoch
if ($script:FailCount -ge $FailureThreshold -and $script:Alerted -eq 0 -and ($now - $script:LastAttempt) -ge $AlertRetrySec) {
    Send-Alert
}
Save-State

Remove-Item -LiteralPath $script:TmpDir -Recurse -Force -ErrorAction SilentlyContinue
exit 1
