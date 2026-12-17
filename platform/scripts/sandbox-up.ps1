#Requires -Version 5.1
<#
.SYNOPSIS
    OrgAuth· 一键沙箱（Windows）

.DESCRIPTION
    一条命令完成：前置检查（PG / JDK）→ 建或复用库 → 跑迁移 → 灌演示数据
    → 起三个服务 → 调用快照回填 → 跑一次 /check 并打印结果。

    幂等：重复执行不会重复建库、不会重复灌数据，已在运行的服务直接复用；
    迁移脚本本身幂等，每次重跑只是补齐台账。

    演示数据租户：T-DEMO；主体：P-DEMO-001；组织根：376908495238336512。
    不包含任何真实密钥：API Key 与管理员口令都是沙箱占位值。

.PARAMETER DbName
    沙箱库名，默认 orgauth_sandbox（与日常开发库 orgauth 隔离）。

.PARAMETER PgUser
    建库/迁移账号，默认 postgres。已有开发环境可传 orgauth_migrator。

.PARAMETER PgPassword
    数据库口令。不传则读 ORGAUTH_PG_PASSWORD / PGPASSWORD；仍为空则交互输入。

.PARAMETER PsqlPath
    psql 可执行文件；不传则从 PATH 与常见安装目录自动探测。

.PARAMETER Stop
    停止本脚本启动的三个服务（按 .sandbox/*.pid 精确匹配），不删库。

.EXAMPLE
    $env:ORGAUTH_PG_PASSWORD='******'
    pwsh -File platform/scripts/sandbox-up.ps1 -PgUser postgres

.EXAMPLE
    pwsh -File platform/scripts/sandbox-up.ps1 -PgUser orgauth_migrator -PgPassword '******'

.NOTES
    失败时会打印：哪个组件没起来 + 对应日志绝对路径 + 下一步命令。
    退出码：2 前置 / 3 建库 / 4 迁移 / 5 演示数据 / 6 服务 / 7 回填 / 8 判定。
#>
[CmdletBinding()]
param(
    [string]$DbHost = '127.0.0.1',
    [int]$DbPort = 5432,
    [string]$DbName = 'orgauth_sandbox',
    [string]$PgUser = 'postgres',
    [string]$PgPassword = '',
    [string]$PsqlPath = '',
    [int]$OrgPort = 18081,
    [int]$AssignPort = 18083,
    [int]$AuthzPort = 18084,
    [string]$AdminUser = 'admin',
    [string]$AdminPassword = 'admin',
    [string]$StateDir = '',
    [switch]$SkipBuild,
    [switch]$Stop
)

$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$ScriptDir   = $PSScriptRoot
$PlatformDir = Split-Path -Parent $ScriptDir
$BackendDir  = Join-Path $PlatformDir 'backend'
$SqlDir      = Join-Path $PlatformDir 'sql'
$SandboxDir  = if ($StateDir) { $StateDir } else { Join-Path $PlatformDir '.sandbox' }
$LogDir      = Join-Path $SandboxDir 'logs'
$StateFile   = Join-Path $SandboxDir 'state.json'
$TenantId    = 'T-DEMO'
$PartyId     = 'P-DEMO-001'
$OrgId       = '376908495238336512'
$SandboxApiKey = 'orgauth-sandbox-demo-key'

New-Item -ItemType Directory -Force -Path $SandboxDir, $LogDir | Out-Null

function Say([string]$Message) { Write-Host "`n==> $Message" -ForegroundColor Cyan }
function Ok([string]$Message) { Write-Host "  [OK]   $Message" -ForegroundColor Green }
function Info([string]$Message) { Write-Host "  [INFO] $Message" -ForegroundColor DarkGray }
function Warn([string]$Message) { Write-Host "  [WARN] $Message" -ForegroundColor Yellow }

function Fail([string]$Message, [string]$Hint, [int]$Code) {
    Write-Host ''
    Write-Host '============================================================' -ForegroundColor Red
    Write-Host " [FAIL] $Message" -ForegroundColor Red
    if ($Hint) { Write-Host " 下一步：$Hint" -ForegroundColor Yellow }
    Write-Host " 日志目录：$LogDir" -ForegroundColor Yellow
    Write-Host '============================================================' -ForegroundColor Red
    exit $Code
}

function Show-LogTail([string]$Path, [int]$Lines = 20) {
    if (Test-Path -LiteralPath $Path) {
        Write-Host "  ---- $Path（末 $Lines 行）----" -ForegroundColor DarkYellow
        Get-Content -LiteralPath $Path -Tail $Lines -ErrorAction SilentlyContinue |
            ForEach-Object { Write-Host "  $_" -ForegroundColor DarkYellow }
    }
}

function Resolve-PsqlPath {
    if ($PsqlPath) {
        if (-not (Test-Path -LiteralPath $PsqlPath)) { Fail "psql 不存在：$PsqlPath" '用 -PsqlPath 指向 psql.exe（PostgreSQL 安装目录的 bin 下）' 2 }
        return $PsqlPath
    }
    $cmd = Get-Command psql -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $candidates = @()
    $candidates += 'D:\SoftWare\install\PostGreSQL13\bin\psql.exe'
    $candidates += (Get-ChildItem 'C:\Program Files\PostgreSQL\*\bin\psql.exe' -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName })
    foreach ($c in $candidates) { if ($c -and (Test-Path -LiteralPath $c)) { return $c } }
    Fail '找不到 psql（PostgreSQL 客户端）' '安装 PostgreSQL 14+ 并把 bin 加入 PATH，或传 -PsqlPath "C:\...\psql.exe"' 2
}

function Test-InteractiveHost {
    # Read-Host 在「进程有控制台但窗口被隐藏」时同样会永久阻塞（Start-Process -WindowStyle Hidden）。
    # 因此除了 UserInteractive / 输入重定向，还要确认控制台窗口真的可见。
    if (-not [Environment]::UserInteractive) { return $false }
    if ([Console]::IsInputRedirected) { return $false }
    try {
        if (-not ('OrgAuth.ConsoleWindowProbe' -as [type])) {
            Add-Type -Namespace OrgAuth -Name ConsoleWindowProbe -MemberDefinition @'
[System.Runtime.InteropServices.DllImport("kernel32.dll")] public static extern System.IntPtr GetConsoleWindow();
[System.Runtime.InteropServices.DllImport("user32.dll")] public static extern bool IsWindowVisible(System.IntPtr hWnd);
'@
        }
        $hwnd = [OrgAuth.ConsoleWindowProbe]::GetConsoleWindow()
        if ($hwnd -eq [IntPtr]::Zero -or -not [OrgAuth.ConsoleWindowProbe]::IsWindowVisible($hwnd)) {
            return $false
        }
    } catch {
        # 探测失败按不可交互处理：宁可要求显式传口令，也不能让脚本挂死
        return $false
    }
    return $true
}

function Test-PortOpen([int]$Port) {
    try {
        $client = New-Object Net.Sockets.TcpClient
        $client.Connect('127.0.0.1', $Port)
        $client.Close()
        return $true
    } catch {
        return $false
    }
}

function Test-Health([int]$Port) {
    try {
        $r = Invoke-WebRequest -Uri ("http://127.0.0.1:{0}/health" -f $Port) -UseBasicParsing -TimeoutSec 3
        return ($r.StatusCode -eq 200)
    } catch {
        return $false
    }
}

function Wait-Health([int]$Port, [int]$Seconds, [string]$Name, [string]$LogPath) {
    $deadline = (Get-Date).AddSeconds($Seconds)
    do {
        if (Test-Health $Port) { return $true }
        Start-Sleep -Milliseconds 800
    } while ((Get-Date) -lt $deadline)
    return $false
}

function Get-RandomToken([int]$Bytes = 24) {
    $buffer = New-Object byte[] $Bytes
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    $rng.GetBytes($buffer)
    $rng.Dispose()
    return [Convert]::ToBase64String($buffer).TrimEnd('=').Replace('+', 'A').Replace('/', 'B')
}

function Get-State {
    if (-not (Test-Path -LiteralPath $StateFile)) { return $null }
    try { return (Get-Content -LiteralPath $StateFile -Raw | ConvertFrom-Json) } catch { return $null }
}

function Save-State($State) {
    $State | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $StateFile -Encoding UTF8
}

function Get-ServicePidFile([string]$Name) { return (Join-Path $SandboxDir "$Name.pid") }

# ---------------------------------------------------------------------------
# 停止模式
# ---------------------------------------------------------------------------
if ($Stop) {
    $stopped = 0
    foreach ($name in 'orgauth-org', 'orgauth-assign', 'orgauth-authz') {
        $pidFile = Get-ServicePidFile $name
        if (-not (Test-Path -LiteralPath $pidFile)) { continue }
        $servicePid = (Get-Content -LiteralPath $pidFile -Raw).Trim()
        if ($servicePid -match '^\d+$') {
            $proc = Get-Process -Id ([int]$servicePid) -ErrorAction SilentlyContinue
            if ($proc) {
                Stop-Process -Id ([int]$servicePid) -Force -ErrorAction SilentlyContinue
                Ok "已停止 $name（PID $servicePid）"
                $stopped++
            }
        }
        Remove-Item -LiteralPath $pidFile -Force -ErrorAction SilentlyContinue
    }
    if (Test-Path -LiteralPath $StateFile) { Remove-Item -LiteralPath $StateFile -Force }
    if ($stopped -eq 0) { Info '没有由本脚本记录的服务在运行。' }
    exit 0
}

# ---------------------------------------------------------------------------
# 1. 前置检查
# ---------------------------------------------------------------------------
Say '1/7 前置检查（PostgreSQL 客户端 / JDK 17+）'
$Psql = Resolve-PsqlPath
if (-not $Psql) { Fail '找不到 psql' '安装 PostgreSQL 客户端或传 -PsqlPath' 2 }
Ok "psql: $Psql"

$javaCmd = Get-Command java -ErrorAction SilentlyContinue
if (-not $javaCmd) { Fail '找不到 java' '安装 JDK 17+ 并配置 JAVA_HOME / PATH' 2 }
$prevEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$javaVersion = (& $javaCmd.Source -version 2>&1 | Select-Object -First 1)
$ErrorActionPreference = $prevEap
if ($javaVersion -notmatch 'version "(\d+)') {
    Fail "无法识别 Java 版本：$javaVersion" '确认 java -version 可执行且为 JDK 17+' 2
}
$javaMajor = [int]$Matches[1]
if ($javaMajor -lt 17) {
    Fail "JDK 版本过低：$javaMajor（需要 17+）" '安装 JDK 17 并把 JAVA_HOME 指向它' 2
}
Ok "java: $($javaCmd.Source)（$javaMajor）"

if ($DbName -notmatch '^[A-Za-z0-9_]+$') {
    Fail "库名不合法：$DbName" '库名只能包含字母、数字、下划线' 2
}

if (-not $PgPassword) {
    $PgPassword = $env:ORGAUTH_PG_PASSWORD
    if (-not $PgPassword) { $PgPassword = $env:PGPASSWORD }
}
if (-not $PgPassword) {
    # 非交互环境（CI / 计划任务 / Start-Process -WindowStyle Hidden）绝不能走到 Read-Host：
    # 没有控制台输入时它会永久阻塞，而不是报错退出。
    if (-not (Test-InteractiveHost)) {
        Fail '未提供数据库口令且当前环境不可交互' '传 -PgPassword，或设置环境变量 ORGAUTH_PG_PASSWORD' 2
    }
    Write-Host '  需要数据库口令（不会落盘、不会打印）。' -ForegroundColor Yellow
    $secure = Read-Host ("  请输入 {0}@{1}:{2} 的口令" -f $PgUser, $DbHost, $DbPort) -AsSecureString
    $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    try { $PgPassword = [Runtime.InteropServices.Marshal]::PtrToStringAuto($bstr) }
    finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr) }
}
if (-not $PgPassword) { Fail '数据库口令为空' '设置环境变量 ORGAUTH_PG_PASSWORD，或传 -PgPassword' 2 }
$env:PGPASSWORD = $PgPassword
$env:PGCLIENTENCODING = 'UTF8'

$prevEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$versionText = (& $Psql -h $DbHost -p $DbPort -U $PgUser -d postgres -tAc 'SHOW server_version;' 2>&1 | Out-String).Trim()
$pgProbeCode = $LASTEXITCODE
$ErrorActionPreference = $prevEap
if ($pgProbeCode -ne 0) {
    Fail "连不上 PostgreSQL（$DbHost`:$DbPort，用户 $PgUser）" '确认 PG 服务已启动、端口/账号/口令正确；可先执行 psql -h 127.0.0.1 -U postgres -c "select 1"' 2
}
$pgMajor = 0
if ($versionText -match '^(\d+)') { $pgMajor = [int]$Matches[1] }
if ($pgMajor -gt 0 -and $pgMajor -lt 13) {
    Fail "PostgreSQL 版本过低：$versionText（需要 13+，生产基线 16）" '升级到 PostgreSQL 14+（生产 16）' 2
}
if ($pgMajor -eq 13) {
    Warn "PostgreSQL 13 仅用于本地沙箱；生产/CI 必须 14+（基线 16）"
}
Ok "PostgreSQL: $versionText"

# ---------------------------------------------------------------------------
# 2. 建库 / 复用
# ---------------------------------------------------------------------------
Say "2/7 数据库 $DbName"
$prevEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$dbExists = (& $Psql -h $DbHost -p $DbPort -U $PgUser -d postgres -tAc "SELECT 1 FROM pg_database WHERE datname = '$DbName';" 2>&1 | Out-String).Trim()
$dbProbeCode = $LASTEXITCODE
$ErrorActionPreference = $prevEap
if ($dbProbeCode -ne 0) { Fail '查询数据库列表失败' '确认账号可连接 postgres 库；建库需要 CREATEDB 权限' 3 }
if ($dbExists -eq '1') {
    Ok "已存在，复用：$DbName（不会重复建库）"
} else {
    Info "创建数据库 $DbName ..."
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & $Psql -h $DbHost -p $DbPort -U $PgUser -d postgres -v ON_ERROR_STOP=1 -c "CREATE DATABASE `"$DbName`";" 2>&1 | Out-Null
    $createCode = $LASTEXITCODE
    $ErrorActionPreference = $prevEap
    if ($createCode -ne 0) { Fail "建库失败：$DbName" "确认 $PgUser 有 CREATEDB 权限，或让 DBA 先执行 CREATE DATABASE $DbName" 3 }
    Ok "已创建：$DbName"
}

# ---------------------------------------------------------------------------
# 3. 迁移（Windows 用 run-all.ps1）
# ---------------------------------------------------------------------------
Say '3/7 执行数据库迁移（V1..V36，幂等）'
$runAll = Join-Path $SqlDir 'run-all.ps1'
if (-not (Test-Path -LiteralPath $runAll)) { Fail "缺少迁移运行器：$runAll" '检查仓库完整性（platform/sql/run-all.ps1）' 4 }
$migLog = Join-Path $LogDir 'migrate.log'
$conn = "host=$DbHost port=$DbPort dbname=$DbName user=$PgUser sslmode=disable"
$shellExe = Join-Path $PSHOME $(if ($PSVersionTable.PSEdition -eq 'Core') { 'pwsh.exe' } else { 'powershell.exe' })
if (-not (Test-Path -LiteralPath $shellExe)) { $shellExe = 'powershell.exe' }
Info "运行器日志：$migLog"
$prevEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
& $shellExe -NoProfile -ExecutionPolicy Bypass -File $runAll -ConnectionString $conn -Password $PgPassword -PsqlPath $Psql 2>&1 |
    Tee-Object -FilePath $migLog | ForEach-Object { if ("$_".Trim()) { Write-Host "  $_" -ForegroundColor DarkGray } }
$migCode = $LASTEXITCODE
$ErrorActionPreference = $prevEap
if ($migCode -ne 0) {
    Show-LogTail $migLog 30
    Fail "迁移失败（exit=$migCode）" "看 $migLog 中 FAIL 前一屏；修复后重跑本脚本即可（迁移幂等）" 4
}
Ok '迁移完成且台账齐平'

# ---------------------------------------------------------------------------
# 4. 演示数据（T-DEMO，幂等）
# ---------------------------------------------------------------------------
Say '4/7 灌演示数据（T-DEMO）'
$seed = Join-Path $SqlDir 'init-demo.sql'
if (-not (Test-Path -LiteralPath $seed)) { Fail "缺少演示数据脚本：$seed" '检查 platform/sql/init-demo.sql 是否存在' 5 }
$seedLog = Join-Path $LogDir 'seed.log'
$prevEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
& $Psql -h $DbHost -p $DbPort -U $PgUser -d $DbName -v ON_ERROR_STOP=1 -f $seed 2>&1 |
    Tee-Object -FilePath $seedLog | ForEach-Object { if ("$_".Trim()) { Write-Host "  $_" -ForegroundColor DarkGray } }
$seedCode = $LASTEXITCODE
$ErrorActionPreference = $prevEap
if ($seedCode -ne 0) {
    Show-LogTail $seedLog 25
    Fail "演示数据写入失败（exit=$seedCode）" "看 $seedLog；常见原因：迁移没跑完、RLS 上下文缺失、库不是本脚本新建的" 5
}
Ok '演示数据就绪（重复执行不会重复插入）'

# ---------------------------------------------------------------------------
# 5. 构建（仅缺 jar 时）与启动三个服务
# ---------------------------------------------------------------------------
Say '5/7 启动三个服务'
$services = @(
    @{ Name = 'orgauth-org';    Port = $OrgPort;    Jar = (Join-Path $BackendDir 'orgauth-org\target\orgauth-org-1.0.0-SNAPSHOT.jar') },
    @{ Name = 'orgauth-assign'; Port = $AssignPort; Jar = (Join-Path $BackendDir 'orgauth-assign\target\orgauth-assign-1.0.0-SNAPSHOT.jar') },
    @{ Name = 'orgauth-authz';  Port = $AuthzPort;  Jar = (Join-Path $BackendDir 'orgauth-authz\target\orgauth-authz-1.0.0-SNAPSHOT.jar') }
)

$missingJars = @($services | Where-Object { -not (Test-Path -LiteralPath $_.Jar) })
if ($missingJars.Count -gt 0 -and -not $SkipBuild) {
    $mvn = Get-Command mvn -ErrorAction SilentlyContinue
    if (-not $mvn) {
        $missing = ($missingJars | ForEach-Object { $_.Name }) -join ', '
        Fail "缺少服务 jar：$missing" '安装 Maven 3.9+ 后重跑，或先执行：cd platform/backend; mvn -Dmaven.test.skip=true -pl orgauth-org,orgauth-assign,orgauth-authz -am package' 6
    }
    $buildLog = Join-Path $LogDir 'build.log'
    Info "缺少 jar，首次构建（日志：$buildLog）..."
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    Push-Location $BackendDir
    try {
        & $mvn.Source -q '-Dmaven.test.skip=true' -pl orgauth-org,orgauth-assign,orgauth-authz -am package 2>&1 |
            Tee-Object -FilePath $buildLog | ForEach-Object { if ("$_".Trim()) { Write-Host "  $_" -ForegroundColor DarkGray } }
        $buildCode = $LASTEXITCODE
    } finally {
        Pop-Location
        $ErrorActionPreference = $prevEap
    }
    if ($buildCode -ne 0) {
        Show-LogTail $buildLog 30
        Fail "构建失败（exit=$buildCode）" "看 $buildLog；也可在 platform/backend 手工执行 mvn -Dmaven.test.skip=true -pl orgauth-org,orgauth-assign,orgauth-authz -am package" 6
    }
    Ok '构建完成'
} elseif ($missingJars.Count -gt 0) {
    Fail "缺少服务 jar 且指定了 -SkipBuild" '去掉 -SkipBuild 让脚本自动构建，或先手工 mvn package' 6
}

$state = Get-State
$stateMatches = $state -and $state.db_name -eq $DbName -and $state.db_host -eq $DbHost -and
    [int]$state.db_port -eq $DbPort -and [int]$state.org_port -eq $OrgPort -and
    [int]$state.assign_port -eq $AssignPort -and [int]$state.authz_port -eq $AuthzPort

if ($stateMatches) {
    $allUp = (Test-Health $OrgPort) -and (Test-Health $AssignPort) -and (Test-Health $AuthzPort)
    if ($allUp) {
        Ok '三个服务已在运行，复用（不会重复启动）'
    }
} else {
    $occupied = @()
    foreach ($svc in $services) { if (Test-PortOpen $svc.Port) { $occupied += "$($svc.Name):$($svc.Port)" } }
    if ($occupied.Count -gt 0) {
        Fail ("端口已被其他进程占用：{0}" -f ($occupied -join ', ')) '换端口重试，例如 -OrgPort 28081 -AssignPort 28083 -AuthzPort 28084；或先停掉占用进程' 6
    }
}

if (-not $stateMatches) {
    $state = [pscustomobject]@{
        db_name        = $DbName
        db_host        = $DbHost
        db_port        = $DbPort
        org_port       = $OrgPort
        assign_port    = $AssignPort
        authz_port     = $AuthzPort
        internal_token = (Get-RandomToken 24)
        admin_secret   = (Get-RandomToken 24)
        api_key        = $SandboxApiKey
    }
    Save-State $state
}

# 三个服务共用同一套环境变量；子进程继承
$env:DB_HOST = $DbHost
$env:DB_PORT = "$DbPort"
$env:DB_NAME = $DbName
$env:DB_USER = $PgUser
$env:DB_PASSWORD = $PgPassword
$env:ORGAUTH_INTERNAL_TOKEN = $state.internal_token
$env:ORGAUTH_ADMIN_AUTH_MODE = 'local'
$env:ORGAUTH_ADMIN_TOKEN_SECRET = $state.admin_secret
$env:ORGAUTH_LOCAL_ADMIN_USERNAME = $AdminUser
$env:ORGAUTH_LOCAL_ADMIN_PASSWORD = $AdminPassword
$env:ORGAUTH_LOCAL_ADMIN_TENANT = $TenantId
$env:ORGAUTH_LOCAL_ADMIN_PARTY = $PartyId
$env:ORGAUTH_LOCAL_ADMIN_ROLE = 'platform_admin'
$env:ORGAUTH_CHECK_REQUIRE_API_KEY = 'true'
$env:ORGAUTH_CHECK_API_KEY = $SandboxApiKey
$env:ORGAUTH_CHECK_API_KEY_NAME = 'SANDBOX-DEMO'
$env:ORGAUTH_RATE_LIMIT_ENABLED = 'false'
$env:ORGAUTH_ORG_PORT = "$OrgPort"
$env:ORGAUTH_ASSIGN_PORT = "$AssignPort"
$env:ORGAUTH_AUTHZ_PORT = "$AuthzPort"
$env:ORGAUTH_ORG_BASE_URL = "http://127.0.0.1:$OrgPort"
$env:ORGAUTH_ASSIGN_BASE_URL = "http://127.0.0.1:$AssignPort"
$env:JAVA_TOOL_OPTIONS = '-Dfile.encoding=UTF-8'

foreach ($svc in $services) {
    if (Test-Health $svc.Port) { continue }
    $log = Join-Path $LogDir "$($svc.Name).log"
    $err = Join-Path $LogDir "$($svc.Name).err.log"
    $javaArgs = @(
        '-jar', $svc.Jar,
        '--spring.profiles.active=sandbox',
        '--spring.flyway.enabled=false',
        ("--server.port={0}" -f $svc.Port)
    )
    $proc = Start-Process -FilePath $javaCmd.Source -ArgumentList $javaArgs -WorkingDirectory $BackendDir `
        -WindowStyle Hidden -RedirectStandardOutput $log -RedirectStandardError $err -PassThru
    $proc.Id | Set-Content -LiteralPath (Get-ServicePidFile $svc.Name) -Encoding ASCII
    Info "启动 $($svc.Name)（PID $($proc.Id)，端口 $($svc.Port)）"
}

$down = @()
foreach ($svc in $services) {
    if (-not (Wait-Health $svc.Port 120 $svc.Name (Join-Path $LogDir "$($svc.Name).log"))) {
        $down += $svc.Name
    }
}
if ($down.Count -gt 0) {
    foreach ($name in $down) {
        Show-LogTail (Join-Path $LogDir "$name.log") 25
        Show-LogTail (Join-Path $LogDir "$name.err.log") 15
    }
    Fail ("服务未就绪：{0}" -f ($down -join ', ')) "看上面日志；常见原因：端口占用、数据库连接失败（DB_* 环境变量）、Flyway 未关闭" 6
}
Ok "三个服务就绪：org=$OrgPort assign=$AssignPort authz=$AuthzPort"

# ---------------------------------------------------------------------------
# 6. 快照回填（/check 只读快照表，不读源表）
# ---------------------------------------------------------------------------
Say '6/7 回填权限快照（/check 依赖快照表）'
$bfPath = '/internal/v1/authz/snapshot/backfill'
$ts = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds().ToString()
$payload = "$ts`n$TenantId`n$bfPath"
$hmac = New-Object System.Security.Cryptography.HMACSHA256
$hmac.Key = [System.Text.Encoding]::UTF8.GetBytes($state.internal_token)
$sig = [Convert]::ToBase64String($hmac.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($payload)))
$hmac.Dispose()

$bfOk = $false
$bfBody = ''
try {
    $bfResp = Invoke-WebRequest -Uri ("http://127.0.0.1:{0}{1}?tenant_id={2}" -f $AuthzPort, $bfPath, $TenantId) `
        -Method Post -UseBasicParsing -TimeoutSec 120 `
        -Headers @{ 'X-Internal-Timestamp' = $ts; 'X-Internal-Token' = $sig; 'X-Tenant-Id' = $TenantId }
    $bfBody = $bfResp.Content
    $bfOk = ($bfResp.StatusCode -eq 200 -and $bfBody -match '"code"\s*:\s*"OK"')
} catch {
    $bfBody = if ($_.ErrorDetails) { $_.ErrorDetails.Message } else { $_.Exception.Message }
}
if (-not $bfOk) {
    Show-LogTail (Join-Path $LogDir 'orgauth-authz.log') 25
    Show-LogTail (Join-Path $LogDir 'orgauth-assign.log') 15
    Fail "快照回填失败：$bfBody" '确认三个服务都连同一个库、ORGAUTH_INTERNAL_TOKEN 一致；空快照时 /check 会返回 1005' 7
}
Ok "快照回填成功：$bfBody"

# ---------------------------------------------------------------------------
# 7. 登录 + 第一次判定
# ---------------------------------------------------------------------------
Say '7/7 登录并跑第一次判定'
$loginBody = @{ username = $AdminUser; password = $AdminPassword } | ConvertTo-Json
$token = ''
try {
    $loginResp = Invoke-WebRequest -Uri ("http://127.0.0.1:{0}/api/v1/auth/login" -f $AuthzPort) `
        -Method Post -ContentType 'application/json; charset=utf-8' -Body $loginBody -UseBasicParsing -TimeoutSec 20
    $login = $loginResp.Content | ConvertFrom-Json
    $token = $login.data.access_token
} catch {
    $msg = if ($_.ErrorDetails) { $_.ErrorDetails.Message } else { $_.Exception.Message }
    Fail "登录失败：$msg" "确认服务以 ORGAUTH_ADMIN_AUTH_MODE=local 启动（本脚本已设置）；看 $(Join-Path $LogDir 'orgauth-authz.log')" 8
}
if (-not $token) { Fail '登录响应没有 access_token' '检查本地管理员账号配置（ORGAUTH_LOCAL_ADMIN_*）' 8 }
Ok "登录成功（Bearer，TTL $($login.data.expires_in)s）"

$checkBody = @{
    subject  = @{ party_id = $PartyId }
    action   = 'org:read'
    resource = @{ type = 'org'; id = $OrgId; context_attributes = @{ org_id = $OrgId } }
} | ConvertTo-Json -Depth 8

$checkResp = $null
$checkCode = 0
try {
    $checkResp = Invoke-WebRequest -Uri ("http://127.0.0.1:{0}/api/v1/check" -f $AuthzPort) `
        -Method Post -ContentType 'application/json; charset=utf-8' -Body $checkBody -UseBasicParsing -TimeoutSec 20 `
        -Headers @{ Authorization = "Bearer $token" }
    $checkCode = [int]$checkResp.StatusCode
} catch {
    $checkCode = 0
    $checkBodyText = if ($_.ErrorDetails) { $_.ErrorDetails.Message } else { $_.Exception.Message }
    Fail "判定请求失败：$checkBodyText" "看 $(Join-Path $LogDir 'orgauth-authz.log')；若返回 401 检查 Bearer，若 1005 重跑回填" 8
}

$result = $checkResp.Content | ConvertFrom-Json
Write-Host ''
Write-Host '------------------------------------------------------------' -ForegroundColor Green
Write-Host " [check] HTTP $checkCode  decision = $($result.data.decision)" -ForegroundColor Green
Write-Host " reason  = $($result.data.reason)" -ForegroundColor Green
Write-Host " subject = 任职 $($result.data.subject_context.assignment_id) / 组织 $($result.data.subject_context.org_unit_id)" -ForegroundColor Green
Write-Host " filters = $($result.data.row_filters | ConvertTo-Json -Compress -Depth 4)" -ForegroundColor Green
Write-Host '------------------------------------------------------------' -ForegroundColor Green
Write-Host $checkResp.Content
if ($checkCode -ne 200) { Fail "判定返回 HTTP $checkCode（期望 200）" '看响应 code/data，按错误码修请求；DESIGN：DENY 也是 200' 8 }

Say '沙箱就绪'
Write-Host ("  authz      http://127.0.0.1:{0}" -f $AuthzPort)
Write-Host ("  org        http://127.0.0.1:{0}" -f $OrgPort)
Write-Host ("  assign     http://127.0.0.1:{0}" -f $AssignPort)
Write-Host ("  登录       {0} / {1}（沙箱占位口令）" -f $AdminUser, $AdminPassword)
Write-Host ("  API Key    {0}（沙箱占位值，非真实密钥）" -f $SandboxApiKey)
Write-Host ("  Postman    baseUrl=http://127.0.0.1:{0} tenantId={1} partyId={2} orgId={3}" -f $AuthzPort, $TenantId, $PartyId, $OrgId)
Write-Host ("  日志       {0}" -f $LogDir)
Write-Host ''
Write-Host '  重复执行本脚本：不会重复建库/灌数据，服务已运行则直接复用。' -ForegroundColor DarkGray
Write-Host ("  停止服务：pwsh -File {0} -Stop" -f $PSCommandPath) -ForegroundColor DarkGray
exit 0
