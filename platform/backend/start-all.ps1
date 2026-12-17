<#
.SYNOPSIS
    OrgAuth后端一键启动 / 停止（本地开发）

.DESCRIPTION
    默认端口（不常用）：
      orgauth-org    18081
      orgauth-assign 18083
      orgauth-authz  18084
      frontend(vite) 15173

    端口可自定义，优先级：
      1) 命令行参数 -OrgPort / -AssignPort / -AuthzPort / -FrontendPort
      2) 环境变量 ORGAUTH_ORG_PORT / ORGAUTH_ASSIGN_PORT / ORGAUTH_AUTHZ_PORT / ORGAUTH_FRONTEND_PORT
      3) 上面的默认值

    org 调用 assign 的地址也可自定义：
      -AssignBaseUrl，或环境变量 ORGAUTH_ASSIGN_BASE_URL；
      未指定时按 -AssignPort 自动推导为 http://127.0.0.1:<AssignPort>。

    本脚本：
      1. 已启动的服务跳过（幂等，可反复执行）
      2. 未启动的按依赖无关顺序拉起
      3. 统一注入 ORGAUTH_INTERNAL_TOKEN（assign 入站校验 + org 出站签名）
      4. 拉起前端 vite（默认开启，用 -NoFrontend 关闭）
      5. 等端口就绪后打印状态表

    ⚠️ 前端需要 Node ≥ 18。Vite 5 在 Node 16 上会报
       TypeError: crypto$2.getRandomValues is not a function。
       本脚本会先检查 node -v，主版本 < 18 直接给出明确错误，不再只印"前端未启动"。
       本机默认 node 太旧时，先用 nvm 切到 18+（nvm use 20），或用 -NodePath 指向新版 node：
         ./start-all.ps1 -NodePath '<node.exe 路径>'
       （等价环境变量 NODE_BIN；前端用 <node> node_modules/vite/bin/vite.js 启动，不依赖 npm）

.PARAMETER Stop
    改为停止服务（按 jar 名/监听端口匹配，不影响其他 java 进程；vite 按 node + vite 命令行匹配）

.PARAMETER Token
    内部接口共享密钥，默认取 ORGAUTH_INTERNAL_TOKEN，否则 dev-internal-secret（仅本地）

.PARAMETER NodePath
    启动前端 vite 用的 node 可执行文件路径。缺省取环境变量 NODE_BIN，再缺省用 PATH 里的 node。
    指向的 node 主版本必须 ≥ 18。

.PARAMETER NoFrontend
    只起后端，不检查/不启动前端。

.EXAMPLE
    ./start-all.ps1
    ./start-all.ps1 -Stop
    ./start-all.ps1 -NodePath 'C:\Program Files\nodejs\node.exe'
    ./start-all.ps1 -OrgPort 28081 -AssignPort 28083 -AuthzPort 28084
    $env:ORGAUTH_ORG_PORT=38081; ./start-all.ps1
#>
#Requires -Version 5.1
[CmdletBinding()]
param(
    [switch]$Stop,
    [string]$Token = '',
    [int]$OrgPort = 0,
    [int]$AssignPort = 0,
    [int]$AuthzPort = 0,
    [int]$FrontendPort = 0,
    [string]$AssignBaseUrl = '',
    [string]$NodePath = '',
    [switch]$NoFrontend
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$frontendDir = [IO.Path]::GetFullPath((Join-Path $root '..\frontend'))
$minNodeMajor = 18

function Resolve-Port([int]$value, [string]$envName, [int]$default) {
    if ($value -gt 0) { return $value }
    $raw = [Environment]::GetEnvironmentVariable($envName)
    $parsed = 0
    if ($raw -and [int]::TryParse($raw, [ref]$parsed) -and $parsed -gt 0) {
        return $parsed
    }
    return $default
}

$OrgPort = Resolve-Port $OrgPort 'ORGAUTH_ORG_PORT' 18081
$AssignPort = Resolve-Port $AssignPort 'ORGAUTH_ASSIGN_PORT' 18083
$AuthzPort = Resolve-Port $AuthzPort 'ORGAUTH_AUTHZ_PORT' 18084
$FrontendPort = Resolve-Port $FrontendPort 'ORGAUTH_FRONTEND_PORT' 15173

if ([string]::IsNullOrWhiteSpace($Token)) {
    $Token = if ($env:ORGAUTH_INTERNAL_TOKEN) { $env:ORGAUTH_INTERNAL_TOKEN } else { 'dev-internal-secret' }
}

# ---------------------------------------------------------------------------
# DB_* → Spring 标准属性
# application-local.yml 已不再写死账号/口令，必须在这里显式导出，
# 否则 local profile 取不到 DB_USER / DB_PASSWORD（默认 migrator + 空口令）。
# ---------------------------------------------------------------------------
$dbHost = if ([string]::IsNullOrWhiteSpace($env:DB_HOST)) { 'localhost' } else { $env:DB_HOST }
$dbPort = if ([string]::IsNullOrWhiteSpace($env:DB_PORT)) { '5432' } else { $env:DB_PORT }
$dbName = if ([string]::IsNullOrWhiteSpace($env:DB_NAME)) { 'orgauth' } else { $env:DB_NAME }
$dbUser = if ([string]::IsNullOrWhiteSpace($env:DB_USER)) { 'orgauth_migrator' } else { $env:DB_USER }
$dbPassword = if ($null -eq $env:DB_PASSWORD) { '' } else { $env:DB_PASSWORD }

if ([string]::IsNullOrWhiteSpace($env:SPRING_DATASOURCE_URL)) {
    $env:SPRING_DATASOURCE_URL = "jdbc:postgresql://${dbHost}:${dbPort}/${dbName}"
}
if ([string]::IsNullOrWhiteSpace($env:SPRING_DATASOURCE_USERNAME)) {
    $env:SPRING_DATASOURCE_USERNAME = $dbUser
}
if ([string]::IsNullOrWhiteSpace($env:SPRING_DATASOURCE_PASSWORD)) {
    $env:SPRING_DATASOURCE_PASSWORD = $dbPassword
}
if ([string]::IsNullOrEmpty($dbPassword)) {
    Write-Host '  [WARN] 未设置 DB_PASSWORD：application-local.yml 已移除明文口令，服务将无法登录数据库' -ForegroundColor Yellow
    Write-Host '         请先 $env:DB_PASSWORD="本机口令" 再重跑；DB_USER 默认 orgauth_migrator。' -ForegroundColor DarkGray
}

$services = @(
    @{ Name = 'orgauth-org';    Port = $OrgPort;    Jar = 'orgauth-org\target\orgauth-org-1.0.0-SNAPSHOT.jar' },
    @{ Name = 'orgauth-assign'; Port = $AssignPort; Jar = 'orgauth-assign\target\orgauth-assign-1.0.0-SNAPSHOT.jar' },
    @{ Name = 'orgauth-authz';  Port = $AuthzPort;  Jar = 'orgauth-authz\target\orgauth-authz-1.0.0-SNAPSHOT.jar' }
)

function Test-Port([int]$port) {
    try {
        $c = New-Object Net.Sockets.TcpClient
        $c.Connect('127.0.0.1', $port)
        $c.Close()
        return $true
    } catch {
        return $false
    }
}

# 解析 node：-NodePath > $env:NODE_BIN > PATH 中的 node。
# 返回 Exe（用户写的，用于报错）/ FullPath（实际可执行）/ Version / Major。
function Get-NodeInfo([string]$explicitPath) {
    $exe = if (-not [string]::IsNullOrWhiteSpace($explicitPath)) { $explicitPath }
           elseif (-not [string]::IsNullOrWhiteSpace($env:NODE_BIN)) { $env:NODE_BIN }
           else { 'node' }

    $cmd = $exe
    if (Test-Path -LiteralPath $exe -PathType Leaf) {
        $cmd = (Resolve-Path -LiteralPath $exe).Path
    } elseif ($exe -ne 'node' -and $exe -notmatch '[\\/]') {
        $found = Get-Command $exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($found) { $cmd = $found.Source }
    }

    $ver = $null
    try {
        $out = & $cmd -v 2>$null
        if ($LASTEXITCODE -eq 0 -and $out) { $ver = ("$(@($out)[0])").Trim() }
    } catch {
        $ver = $null
    }

    $major = 0
    if ($ver -and ($ver -match '^v?(\d+)\.')) { $major = [int]$Matches[1] }

    return [pscustomobject]@{
        Exe      = $exe
        Cmd      = $cmd
        Version  = $ver
        Major    = $major
        IsOld    = ($ver -and $major -lt $minNodeMajor)
    }
}

# Node < 18 的统一错误文案（前端步骤专用，避免只印"未启动"把人带偏）
function Write-NodeTooOld([object]$node) {
    Write-Host ("  [FAIL] 前端需要 Node ≥ {0}，当前 {1}；请安装或通过 -NodePath 指定" -f $minNodeMajor, $node.Version) `
        -ForegroundColor Red
    Write-Host ("         当前 node：{0}" -f $node.Cmd) -ForegroundColor DarkGray
    Write-Host "         Vite 5 在旧 Node 上会报 TypeError: crypto`$2.getRandomValues is not a function" -ForegroundColor DarkGray
    Write-Host "         —— 报这个就是 Node 太旧，不是前端代码问题。" -ForegroundColor DarkGray
    Write-Host "         建议：nvm use 20（或 18+）后重跑，或安装 Node 18+，或用 -NodePath <path> 指定" -ForegroundColor DarkGray
    Write-Host "         例：nvm use 20; ./start-all.ps1   或   ./start-all.ps1 -NodePath '<node.exe 路径>'" -ForegroundColor DarkGray
}

# ---------------------------------------------------------------------------
# 停止模式
# ---------------------------------------------------------------------------
if ($Stop) {
    # 首选按 jar 名匹配；受限会话里 Get-CimInstance 可能被拒绝，不能因此让停服失败。
    try {
        $javaProcs = @(Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction Stop)
        foreach ($svc in $services) {
            $javaProcs |
                Where-Object { $_.CommandLine -like "*$($svc.Name)*" } |
                ForEach-Object {
                    Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue
                    Write-Host ("  已停止 {0}（PID {1}）" -f $svc.Name, $_.ProcessId) -ForegroundColor Yellow
                }
        }
    } catch {
        Write-Host ("  [WARN] 无法按命令行枚举进程（{0}），改用监听端口停止" -f $_.Exception.Message) -ForegroundColor Yellow
    }

    # 端口兜底（幂等）：按监听端口找 PID 再停，覆盖 CIM 不可用的受限环境。
    $netstat = & netstat.exe -ano 2>$null
    $portStopped = 0
    foreach ($svc in $services) {
        foreach ($line in @($netstat | Select-String -Pattern (':{0}\s' -f $svc.Port) | Select-String 'LISTENING')) {
            $parts = ($line.Line -split '\s+') | Where-Object { $_ -ne '' }
            $procId = 0
            if ([int]::TryParse($parts[-1], [ref]$procId) -and $procId -gt 0) {
                Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue
                Write-Host ("  已停止 {0}（端口 {1}，PID {2}）" -f $svc.Name, $svc.Port, $procId) -ForegroundColor Yellow
                $portStopped++
            }
        }
    }
    if ($portStopped -eq 0) { Write-Host '  [INFO] 没有监听中的后端端口（可能已停止）' -ForegroundColor DarkGray }

    # 前端 vite：只停 node 且命令行含 vite 的进程，避免误杀其他 node。
    if (Test-Port $FrontendPort) {
        $stoppedFe = $false
        try {
            $nodeProcs = @(Get-CimInstance Win32_Process -Filter "Name='node.exe'" -ErrorAction Stop)
            foreach ($p in @($nodeProcs | Where-Object { $_.CommandLine -like '*vite*' })) {
                Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
                Write-Host ("  已停止 frontend(vite)（PID {0}）" -f $p.ProcessId) -ForegroundColor Yellow
                $stoppedFe = $true
            }
        } catch {
            $stoppedFe = $false
        }
        if (-not $stoppedFe) {
            Write-Host ("  [INFO] frontend(vite) 仍在 :{0} 监听，请手动结束该 node 进程" -f $FrontendPort) -ForegroundColor DarkGray
        }
    }
    Write-Host '[OK] 服务已停止'
    return
}

# ---------------------------------------------------------------------------
# 启动模式
# ---------------------------------------------------------------------------
$env:ORGAUTH_ORG_PORT = "$OrgPort"
$env:ORGAUTH_ASSIGN_PORT = "$AssignPort"
$env:ORGAUTH_AUTHZ_PORT = "$AuthzPort"
$env:ORGAUTH_FRONTEND_PORT = "$FrontendPort"
$env:ORGAUTH_INTERNAL_TOKEN = $Token
$env:JAVA_TOOL_OPTIONS = '-Dfile.encoding=UTF-8'
# 部署卫生门禁 G3：显式默认只监听回环地址。Spring Boot 未配置时默认绑定 [::]（全接口），
# 开发机不易察觉，部署到客户机就是"端口直接暴露在公网"。跨机访问请显式覆盖 SERVER_ADDRESS。
if ([string]::IsNullOrWhiteSpace($env:SERVER_ADDRESS)) { $env:SERVER_ADDRESS = '127.0.0.1' }

# org -> assign 的地址：显式参数 > 外部环境变量 > 按 assign 端口推导
if (-not [string]::IsNullOrWhiteSpace($AssignBaseUrl)) {
    $env:ORGAUTH_ASSIGN_BASE_URL = $AssignBaseUrl
} elseif (-not $env:ORGAUTH_ASSIGN_BASE_URL) {
    $env:ORGAUTH_ASSIGN_BASE_URL = "http://127.0.0.1:$AssignPort"
}

# assign -> authz 的回填地址：调岗提交后同步触发既有快照回填。
if (-not $env:ORGAUTH_AUTHZ_BASE_URL) {
    $env:ORGAUTH_AUTHZ_BASE_URL = "http://127.0.0.1:$AuthzPort"
}

Write-Host '============================================================'
Write-Host ' OrgAuth后端启动'
Write-Host " org=$OrgPort  assign=$AssignPort  authz=$AuthzPort  frontend=$FrontendPort"
Write-Host " assign-base-url=$($env:ORGAUTH_ASSIGN_BASE_URL)  authz-base-url=$($env:ORGAUTH_AUTHZ_BASE_URL)"
Write-Host '============================================================'

foreach ($svc in $services) {
    $jarPath = Join-Path $root $svc.Jar
    if (-not (Test-Path -LiteralPath $jarPath)) {
        Write-Host ("  [SKIP] {0}：jar 不存在，请先 mvn package -pl {0} -am" -f $svc.Name) -ForegroundColor Yellow
        continue
    }
    if (Test-Port $svc.Port) {
        Write-Host ("  [UP]   {0} 已在 {1} 运行，跳过" -f $svc.Name, $svc.Port) -ForegroundColor DarkGray
        continue
    }
    Start-Process -FilePath 'java' `
        -ArgumentList '-jar', $jarPath, '--spring.profiles.active=local', ("--server.port={0}" -f $svc.Port) `
        -WorkingDirectory $root -WindowStyle Hidden
    Write-Host ("  [START] {0} → 端口 {1}" -f $svc.Name, $svc.Port) -ForegroundColor Green
}

# 等端口就绪（Spring Boot 约 3-15 秒，给 40 秒）
Write-Host "`n等待端口就绪..." -NoNewline
$deadline = (Get-Date).AddSeconds(40)
do {
    Start-Sleep -Milliseconds 800
    Write-Host '.' -NoNewline
    $pending = @($services | Where-Object { -not (Test-Port $_.Port) })
} while ($pending.Count -gt 0 -and (Get-Date) -lt $deadline)
Write-Host ''

# ---------------------------------------------------------------------------
# 前端（vite）：先校验 Node 版本，再用指定 node 直接跑 vite.js（不依赖 npm）
# ---------------------------------------------------------------------------
$frontendUp = Test-Port $FrontendPort
$frontendFailed = $false
$nodeInfo = $null

if (-not $frontendUp -and -not $NoFrontend) {
    $nodeInfo = Get-NodeInfo $NodePath

    if (-not $nodeInfo.Version) {
        $frontendFailed = $true
        Write-Host ("  [FAIL] 找不到可用 node（{0}）；前端需要 Node ≥ {1}" -f $nodeInfo.Exe, $minNodeMajor) -ForegroundColor Red
        Write-Host "         请安装 Node 18+（推荐 20 LTS），或用 -NodePath 指定 node 可执行文件" -ForegroundColor DarkGray
        Write-Host "         nvm 用户：nvm use 20 后重跑本脚本" -ForegroundColor DarkGray
    } elseif ($nodeInfo.IsOld) {
        $frontendFailed = $true
        Write-NodeTooOld $nodeInfo
    } else {
        $viteJs = Join-Path $frontendDir 'node_modules\vite\bin\vite.js'
        if (-not (Test-Path -LiteralPath $viteJs)) {
            $frontendFailed = $true
            Write-Host ("  [FAIL] 前端依赖未安装：{0} 不存在" -f $viteJs) -ForegroundColor Red
            Write-Host ("         先执行：cd `"{0}`"; npm install" -f $frontendDir) -ForegroundColor DarkGray
        } else {
            Write-Host ("  [START] frontend(vite) → 端口 {0}（node {1}）" -f $FrontendPort, $nodeInfo.Version) -ForegroundColor Green
            $feLog = Join-Path ([IO.Path]::GetTempPath()) 'orgauth-frontend-vite.log'
            $feErr = Join-Path ([IO.Path]::GetTempPath()) 'orgauth-frontend-vite.err.log'
            Remove-Item -LiteralPath $feLog, $feErr -ErrorAction SilentlyContinue
            Start-Process -FilePath $nodeInfo.Cmd -ArgumentList $viteJs `
                -WorkingDirectory $frontendDir -WindowStyle Hidden `
                -RedirectStandardOutput $feLog -RedirectStandardError $feErr
            $feDeadline = (Get-Date).AddSeconds(60)
            do {
                Start-Sleep -Milliseconds 800
                $frontendUp = Test-Port $FrontendPort
            } while (-not $frontendUp -and (Get-Date) -lt $feDeadline)
            if (-not $frontendUp) {
                $frontendFailed = $true
                Write-Host ("  [FAIL] 前端 60s 内未监听 :{0}（node {1}）" -f $FrontendPort, $nodeInfo.Version) -ForegroundColor Red
                foreach ($lf in @($feErr, $feLog)) {
                    if (Test-Path -LiteralPath $lf) {
                        $tail = @(Get-Content -LiteralPath $lf -Tail 15 -ErrorAction SilentlyContinue)
                        if ($tail.Count -gt 0) {
                            Write-Host ("         --- {0} 末尾 ---" -f $lf) -ForegroundColor DarkGray
                            foreach ($ln in $tail) { Write-Host ("         | " + $ln) -ForegroundColor DarkGray }
                        }
                    }
                }
                Write-Host ("         手动排查：& '{0}' '{1}'" -f $nodeInfo.Cmd, $viteJs) -ForegroundColor DarkGray
            }
        }
    }
}

# ---------------------------------------------------------------------------
# 状态表
# ---------------------------------------------------------------------------
Write-Host ''
foreach ($svc in $services) {
    $up = Test-Port $svc.Port
    $flag = if ($up) { 'UP  ' } else { 'DOWN' }
    $color = if ($up) { 'Green' } else { 'Red' }
    Write-Host ("  {0}  {1,-16} :{2}" -f $flag, $svc.Name, $svc.Port) -ForegroundColor $color
}

$frontendUp = Test-Port $FrontendPort
Write-Host ("  {0}  {1,-16} :{2}" -f $(if ($frontendUp) { 'UP  ' } else { 'DOWN' }), 'frontend(vite)', $FrontendPort) `
    -ForegroundColor $(if ($frontendUp) { 'Green' } else { 'DarkGray' })
if (-not $frontendUp -and -not $frontendFailed) {
    if ($NoFrontend) {
        Write-Host ("      前端未启动（-NoFrontend）：cd frontend; `$env:ORGAUTH_FRONTEND_PORT=$FrontendPort; npm run dev") -ForegroundColor DarkGray
    } else {
        Write-Host ("      前端未启动：cd frontend; `$env:ORGAUTH_FRONTEND_PORT=$FrontendPort; npm run dev") -ForegroundColor DarkGray
        Write-Host "      注意：npm 用的 node 必须 ≥ 18，否则 Vite 报 crypto.getRandomValues is not a function" -ForegroundColor DarkGray
    }
}

if ($pending.Count -gt 0) {
    Write-Host "`n[WARN] 仍有服务未就绪，检查 jar 是否最新或端口是否被占用" -ForegroundColor Yellow
    exit 1
}
if ($frontendFailed) {
    Write-Host "`n[FAIL] 前端未就绪（见上）。后端已在运行。" -ForegroundColor Red
    exit 1
}
Write-Host "`n[OK] 后端就绪（内部接口密钥已注入当前进程环境）" -ForegroundColor Green
