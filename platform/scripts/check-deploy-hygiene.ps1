#Requires -Version 5.1
<#
.SYNOPSIS
    部署卫生门禁：把"开发路径能跑、客户路径坏掉"的六类缺陷变成 CI 可拦截项。

.DESCRIPTION
    背景（2026-11-19 同批故障，全部是"只在开发路径验证过"）：
      1) application-local.yml 写死 migrator + 明文口令 -> 部署后以错误角色连库
      2) 前端用构建期 VITE_AUTH_MODE 决定登录方式 -> 发布包默认按 OIDC 渲染
      3) check-require-api-key=true 但 key 为空 -> 启动闸门拒绝启动（每次只报一项）
      4) 服务默认监听 [::]（全接口）
      5) verify-linux.sh 用 app 账号查迁移台账 -> 永远 FAIL
      6) 发布包里的 jar 与源码不同步（旧 jar 进包）

    本脚本逐项静态检查，命中时打印 "文件:行" 并以退出码 1 失败：
      G1 明文凭据        platform/backend/**/application*.yml|yaml
      G2 构建期行为开关  platform/frontend/src/**（VITE_* 含 AUTH_MODE/APP_ENV/DEPLOY/MODE）
      G3 服务监听地址    start.sh / start-all.ps1 必须显式默认 127.0.0.1
      G4 验证脚本角色    verify-linux.sh 的迁移台账查询必须用 ADMIN_DB_USER
      G5 发布包 jar 新鲜度  -StageDir 下 app/*.jar 不得早于对应模块 src/main/java
      G6 密钥泄露        private.pem / 私钥块

    白名单（$script:AllowList）：只允许"历史残留且已登记待办"的条目，每条必须写
    Reason + Todo（TS-DEPLOY-NNN）；缺任一字段直接判脚本自身错误（exit 2）。
    规则本身不放宽；新增白名单必须在提交说明里给出理由。

.PARAMETER Root
    仓库根，默认本脚本上两级（platform/scripts -> 仓库根）。

.PARAMETER StageDir
    发布包暂存目录（含 app/*.jar）。不传时 G5 跳过；build-release.ps1 打包时会强制传入。

.PARAMETER Only
    只跑指定检查（如 -Only G1,G2），用于反向验证/快速定位；默认全部。

.EXAMPLE
    ./check-deploy-hygiene.ps1
    ./check-deploy-hygiene.ps1 -Only G4
    ./check-deploy-hygiene.ps1 -StageDir ..\..\release\orgauth-1.0.0-20261119

    退出码：0 全部通过（或 G5 跳过）；1 有命中；2 脚本自身错误（路径/白名单不合法）。
#>
[CmdletBinding()]
param(
    [string]$Root = '',
    [string]$StageDir = '',
    [string[]]$Only = @()
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($Root)) {
    $Root = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
}
$Root = [System.IO.Path]::GetFullPath($Root)
if (-not (Test-Path -LiteralPath (Join-Path $Root 'platform'))) {
    Write-Host "  [FAIL] Root 不是OrgAuth仓库根（缺 platform/）：$Root" -ForegroundColor Red
    exit 2
}

# ---------------------------------------------------------------------------
# 白名单：每条必须有 Reason + Todo，且 Todo 必须是 TS-DEPLOY-NNN。
# 只登记"历史残留"，不登记"新写的同类问题"；规则不放宽。
# ---------------------------------------------------------------------------
$script:AllowList = @(
    [pscustomobject]@{
        Gate   = 'G1'
        Path   = 'platform/backend/orgauth-org/src/test/resources/application-move-it.yml'
        Name   = ''
        Reason = 'MOVE 集成测试固定连接本机 orgauth_move_it，账号口令是测试夹具而非客户配置；生产配置已全部改为环境变量占位'
        Todo   = 'TS-DEPLOY-001'
    },
    [pscustomobject]@{
        Gate   = 'G2'
        Path   = 'platform/frontend/src/views/LoginView.vue'
        Name   = 'VITE_APP_ENV'
        Reason = '仅用于登录页脚环境标识展示，不参与认证分支判定；认证方式已由 /api/v1/system/auth-config 在运行时决定'
        Todo   = 'TS-DEPLOY-002'
    }
)
foreach ($a in $script:AllowList) {
    if ([string]::IsNullOrWhiteSpace($a.Reason) -or $a.Todo -notmatch '^TS-DEPLOY-[0-9]{3}$') {
        Write-Host "  [FAIL] 白名单条目缺 Reason 或 Todo（TS-DEPLOY-NNN）：$($a.Gate) $($a.Path)" -ForegroundColor Red
        exit 2
    }
}
$script:AllowUsed = @{}

function Get-RelPath([string]$path) {
    if ($path.StartsWith($Root, [System.StringComparison]::OrdinalIgnoreCase)) {
        return $path.Substring($Root.Length).TrimStart('\', '/').Replace('\', '/')
    }
    return $path
}

function Find-Allow([string]$gate, [string]$relPath, [string]$name) {
    for ($i = 0; $i -lt $script:AllowList.Count; $i++) {
        $a = $script:AllowList[$i]
        if ($a.Gate -ne $gate) { continue }
        if ($a.Path -ne $relPath) { continue }
        if (-not [string]::IsNullOrWhiteSpace($a.Name) -and $a.Name -ne $name) { continue }
        $script:AllowUsed[$i] = $true
        return $a
    }
    return $null
}

# ---------------------------------------------------------------------------
# 门禁框架
# ---------------------------------------------------------------------------
$script:Gates = New-Object System.Collections.ArrayList
$script:CurId = ''
$script:CurFail = 0
$script:CurAllow = 0
$script:CurSkip = ''

function Start-Gate([string]$id, [string]$title) {
    $script:CurId = $id
    $script:CurFail = 0
    $script:CurAllow = 0
    $script:CurSkip = ''
    Write-Host "`n[$id] $title" -ForegroundColor Cyan
}
function Add-Fail([string]$message) {
    $script:CurFail++
    Write-Host "  [FAIL] $message" -ForegroundColor Red
}
function Add-Allow([string]$message, $entry) {
    $script:CurAllow++
    Write-Host "  [ALLOW] $message（$($entry.Reason)；待办 $($entry.Todo)）" -ForegroundColor Yellow
}
function End-Gate {
    $ok = ($script:CurFail -eq 0)
    if (-not $ok) {
        Write-Host "  [FAIL] $($script:CurId)：$($script:CurFail) 处命中（见上方 文件:行）" -ForegroundColor Red
    } elseif (-not [string]::IsNullOrWhiteSpace($script:CurSkip)) {
        Write-Host "  [SKIP] $($script:CurSkip)" -ForegroundColor DarkYellow
    } else {
        Write-Host "  [PASS] $($script:CurId)（白名单 $($script:CurAllow) 条）" -ForegroundColor Green
    }
    [void]$script:Gates.Add([pscustomobject]@{
        Id    = $script:CurId
        Ok    = $ok
        Fail  = $script:CurFail
        Allow = $script:CurAllow
        Skip  = $script:CurSkip
    })
}
function Should-Run([string]$id) {
    if ($Only.Count -eq 0) { return $true }
    foreach ($o in $Only) {
        if ($o -ieq $id) { return $true }
    }
    return $false
}

# YAML 行内注释剥离：只认引号外、前面是空白的 '#'，避免把口令里的 # 当注释。
function Remove-YamlComment([string]$line) {
    $sb = New-Object System.Text.StringBuilder
    $inSingle = $false
    $inDouble = $false
    for ($i = 0; $i -lt $line.Length; $i++) {
        $ch = $line[$i]
        if ($ch -eq "'" -and -not $inDouble) { $inSingle = -not $inSingle }
        elseif ($ch -eq '"' -and -not $inSingle) { $inDouble = -not $inDouble }
        elseif ($ch -eq '#' -and -not $inSingle -and -not $inDouble -and
                ($i -eq 0 -or [char]::IsWhiteSpace($line[$i - 1]))) { break }
        [void]$sb.Append($ch)
    }
    return $sb.ToString()
}
function Unquote-Yaml([string]$value) {
    $value = $value.Trim()
    if ($value.Length -ge 2) {
        if (($value.StartsWith('"') -and $value.EndsWith('"')) -or
            ($value.StartsWith("'") -and $value.EndsWith("'"))) {
            $value = $value.Substring(1, $value.Length - 2)
        }
    }
    return $value
}

Write-Host "部署卫生门禁（开发能跑 != 客户能跑）" -ForegroundColor White
Write-Host "  仓库: $Root" -ForegroundColor DarkGray
if (-not [string]::IsNullOrWhiteSpace($StageDir)) {
    Write-Host "  发布暂存: $StageDir" -ForegroundColor DarkGray
}

# ---------------------------------------------------------------------------
# G1 明文凭据
# ---------------------------------------------------------------------------
if (Should-Run 'G1') {
    Start-Gate 'G1' '明文凭据（application*.yml/yaml）'
    $backendDir = Join-Path $Root 'platform/backend'
    $files = @(Get-ChildItem -LiteralPath $backendDir -Recurse -File -ErrorAction SilentlyContinue |
        Where-Object {
            ($_.Name -like 'application*.yml' -or $_.Name -like 'application*.yaml') -and
            $_.FullName -notmatch '[\\/]target[\\/]'
        })
    if ($files.Count -eq 0) {
        Add-Fail "未找到 application*.yml/yaml：$backendDir"
    }
    foreach ($f in $files) {
        $rel = Get-RelPath $f.FullName
        $lineNo = 0
        foreach ($raw in (Get-Content -LiteralPath $f.FullName -Encoding UTF8)) {
            $lineNo++
            $line = Remove-YamlComment $raw
            $m = [regex]::Match($line, '^\s*(?<k>password|passwd|pwd)\s*:\s*(?<v>.*)$', 'IgnoreCase')
            if ($m.Success) {
                $value = Unquote-Yaml $m.Groups['v'].Value
                if ([string]::IsNullOrWhiteSpace($value) -or $value -eq '~' -or $value -ieq 'null') { continue }
                if ($value -match '^\$\{[^}]+\}$') { continue }
                $entry = Find-Allow 'G1' $rel ''
                $msg = "{0}:{1}: 明文凭据（{2} 的值不是环境变量占位）" -f $rel, $lineNo, $m.Groups['k'].Value
                if ($entry) { Add-Allow $msg $entry } else { Add-Fail $msg }
            }
            $m2 = [regex]::Match($line, '^\s*username\s*:\s*(?<v>.*)$', 'IgnoreCase')
            if ($m2.Success) {
                $value = Unquote-Yaml $m2.Groups['v'].Value
                if ($value -match '^orgauth_[A-Za-z0-9_]*$') {
                    $entry = Find-Allow 'G1' $rel ''
                    $msg = "{0}:{1}: 硬编码数据库角色 username: {2}" -f $rel, $lineNo, $value
                    if ($entry) { Add-Allow $msg $entry } else { Add-Fail $msg }
                }
            }
        }
    }
    End-Gate
}

# ---------------------------------------------------------------------------
# G2 构建期行为开关（必须运行时从后端取）
# ---------------------------------------------------------------------------
if (Should-Run 'G2') {
    Start-Gate 'G2' '构建期行为开关（frontend/src 的 VITE_*）'
    $srcDir = Join-Path $Root 'platform/frontend/src'
    if (-not (Test-Path -LiteralPath $srcDir)) {
        Add-Fail "找不到前端源码目录：$srcDir"
    } else {
        $files = @(Get-ChildItem -LiteralPath $srcDir -Recurse -File -ErrorAction SilentlyContinue |
            Where-Object { $_.Extension -in @('.ts', '.tsx', '.vue', '.js', '.jsx', '.mts', '.cts') })
        foreach ($f in $files) {
            $rel = Get-RelPath $f.FullName
            $lineNo = 0
            foreach ($raw in (Get-Content -LiteralPath $f.FullName -Encoding UTF8)) {
                $lineNo++
                $code = $raw
                $code = [regex]::Replace($code, '<!--.*?-->', '')
                $code = [regex]::Replace($code, '/\*.*?\*/', '')
                $slash = $code.IndexOf('//')
                if ($slash -ge 0) { $code = $code.Substring(0, $slash) }
                $trim = $code.TrimStart()
                if ($trim.StartsWith('*') -or $trim.StartsWith('/*')) { continue }
                foreach ($m in [regex]::Matches($code, 'import\.meta\.env\.VITE_(?<n>[A-Za-z0-9_]+)')) {
                    $name = $m.Groups['n'].Value
                    if ($name -notmatch '(?i)(AUTH_MODE|APP_ENV|DEPLOY|MODE)') { continue }
                    $varName = "VITE_$name"
                    $entry = Find-Allow 'G2' $rel $varName
                    $msg = "{0}:{1}: 构建期开关 import.meta.env.{2}（认证/部署行为必须在运行时从后端取）" -f $rel, $lineNo, $varName
                    if ($entry) { Add-Allow $msg $entry } else { Add-Fail $msg }
                }
            }
        }
    }
    End-Gate
}

# ---------------------------------------------------------------------------
# G3 服务监听地址：必须显式默认 127.0.0.1（Spring 默认 [::] = 全接口）
# ---------------------------------------------------------------------------
if (Should-Run 'G3') {
    Start-Gate 'G3' '服务监听地址（start.sh / start-all.ps1）'
    $platformDir = Join-Path $Root 'platform'
    $candidates = @(Get-ChildItem -LiteralPath $platformDir -Recurse -File -ErrorAction SilentlyContinue |
        Where-Object {
            ($_.Name -eq 'start.sh' -or $_.Name -eq 'start-all.ps1') -and
            ((Get-RelPath $_.FullName) -notmatch '(^|/)(_tmp|target|node_modules|bundle|backups|dist|\.sandbox)(/|$)')
        })
    if ($candidates.Count -eq 0) {
        Add-Fail "未找到 start.sh / start-all.ps1：$platformDir"
    }
    foreach ($f in $candidates) {
        $rel = Get-RelPath $f.FullName
        $lineNo = 0
        $declared = 0
        foreach ($raw in (Get-Content -LiteralPath $f.FullName -Encoding UTF8)) {
            $lineNo++
            if ($raw -notmatch 'SERVER_ADDRESS|server\.address') { continue }
            if ($raw -notmatch '127\.0\.0\.1') { continue }
            if ($raw -match 'SERVER_ADDRESS\s*=' -or $raw -match 'SERVER_ADDRESS:-' -or
                $raw -match '--server\.address' -or $raw -match '-Dserver\.address' -or
                $raw -match 'server\.address\s*[:=]\s*127') {
                $declared = $lineNo
                break
            }
        }
        if ($declared -gt 0) {
            Write-Host "  [OK] ${rel}:${declared} 显式默认 127.0.0.1" -ForegroundColor DarkGray
        } else {
            Add-Fail "${rel}:1: 未显式设置 SERVER_ADDRESS 默认 127.0.0.1（Spring 默认监听 [::] 全接口）"
        }
    }
    End-Gate
}

# ---------------------------------------------------------------------------
# G4 验证脚本角色：迁移台账必须用 ADMIN_DB_USER；DB_USER 只允许在
#    "先 has_table_privilege 证明可见" 的受保护回退里读。
# ---------------------------------------------------------------------------
if (Should-Run 'G4') {
    Start-Gate 'G4' '验证脚本角色（verify-linux.sh 迁移台账）'
    $file = Join-Path $Root 'platform/deploy/verify-linux.sh'
    if (-not (Test-Path -LiteralPath $file)) {
        Add-Fail "找不到验证脚本：$file"
    } else {
        $rel = Get-RelPath $file
        $lines = @(Get-Content -LiteralPath $file -Encoding UTF8)
        $adminLedger = $false
        $guardFound = 0
        for ($i = 0; $i -lt $lines.Count; $i++) {
            $line = $lines[$i]
            if ($line -notmatch 'schema_migration') { continue }
            # 权限探测本身不是"读台账"，跳过
            if ($line -match 'has_table_privilege') { continue }
            $user = ''
            $psqlLine = -1
            for ($j = $i; $j -ge [Math]::Max(0, $i - 8); $j--) {
                $pm = [regex]::Match($lines[$j], 'psql_query\s+"\$(?:\{)?(?<u>[A-Za-z_][A-Za-z0-9_]*)\}?"')
                if ($pm.Success) {
                    $user = $pm.Groups['u'].Value
                    $psqlLine = $j
                    break
                }
            }
            if ($user -eq 'ADMIN_DB_USER') { $adminLedger = $true }
            if ($user -ne 'DB_USER') { continue }
            $guarded = $false
            for ($j = $psqlLine; $j -ge [Math]::Max(0, $psqlLine - 12); $j--) {
                if ($lines[$j] -match 'has_table_privilege' -and $lines[$j] -match 'schema_migration') {
                    $guarded = $true
                    break
                }
            }
            if ($guarded) {
                $guardFound++
                Write-Host "  [OK] ${rel}:$($i + 1) DB_USER 读台账前有 has_table_privilege 守卫（受保护回退）" -ForegroundColor DarkGray
                continue
            }
            Add-Fail ("{0}:{1}: 用 DB_USER 查 orgauth_core.schema_migration（app 账号不可见，必然 FAIL；必须用 ADMIN_DB_USER）" -f $rel, ($i + 1))
        }
        if (-not $adminLedger) {
            Add-Fail "${rel}:1: 未找到用 ADMIN_DB_USER 查询迁移台账的语句（全局状态必须走管理连接）"
        } elseif ($guardFound -eq 0) {
            Write-Host '  [OK] 迁移台账主路径使用 ADMIN_DB_USER' -ForegroundColor DarkGray
        }
    }
    End-Gate
}

# ---------------------------------------------------------------------------
# G5 发布包 jar 新鲜度：app/*.jar 不得早于对应模块 src/main/java 最新改动
# ---------------------------------------------------------------------------
if (Should-Run 'G5') {
    Start-Gate 'G5' '发布包 jar 新鲜度（app/*.jar vs src/main/java）'
    if ([string]::IsNullOrWhiteSpace($StageDir)) {
        $script:CurSkip = '未指定 -StageDir：默认不扫描历史发布目录；build-release.ps1 打包时会强制传入并校验'
    } else {
        $stage = if ([System.IO.Path]::IsPathRooted($StageDir)) {
            [System.IO.Path]::GetFullPath($StageDir)
        } else {
            [System.IO.Path]::GetFullPath((Join-Path $Root $StageDir))
        }
        $appDir = Join-Path $stage 'app'
        if (-not (Test-Path -LiteralPath $appDir)) {
            Add-Fail "发布暂存目录缺 app/：$appDir"
        } else {
            $jars = @(Get-ChildItem -LiteralPath $appDir -File -Filter 'orgauth-*.jar' -ErrorAction SilentlyContinue)
            if ($jars.Count -eq 0) { Add-Fail "app/ 下没有 orgauth-*.jar：$appDir" }
            foreach ($jar in $jars) {
                $module = [System.IO.Path]::GetFileNameWithoutExtension($jar.Name)
                $srcDir = Join-Path $Root "platform/backend/$module/src/main/java"
                $relJar = Get-RelPath $jar.FullName
                if (-not (Test-Path -LiteralPath $srcDir)) {
                    Add-Fail "${relJar}:1: 找不到对应模块源码目录（$module/src/main/java），无法证明 jar 新鲜"
                    continue
                }
                $srcFiles = @(Get-ChildItem -LiteralPath $srcDir -Recurse -File -Filter '*.java' -ErrorAction SilentlyContinue)
                if ($srcFiles.Count -eq 0) {
                    Add-Fail "${relJar}:1: 模块 $module 的 src/main/java 下没有 .java，无法证明 jar 新鲜"
                    continue
                }
                $latest = ($srcFiles | Measure-Object -Property LastWriteTimeUtc -Maximum).Maximum
                if ($jar.LastWriteTimeUtc -lt $latest) {
                    Add-Fail ("{0}:1: 旧 jar 早于源码（jar={1:yyyy-MM-dd HH:mm:ss}Z，源码最新={2:yyyy-MM-dd HH:mm:ss}Z，模块={3}）" -f `
                        $relJar, $jar.LastWriteTimeUtc, $latest, $module)
                } else {
                    Write-Host "  [OK] ${relJar} 不早于 $module 源码最新改动" -ForegroundColor DarkGray
                }
            }
        }
    }
    End-Gate
}

# ---------------------------------------------------------------------------
# G6 密钥泄露
# ---------------------------------------------------------------------------
if (Should-Run 'G6') {
    Start-Gate 'G6' '密钥泄露（private.pem / 私钥块）'
    $all = @(Get-ChildItem -LiteralPath $Root -Recurse -File -ErrorAction SilentlyContinue |
        Where-Object { (Get-RelPath $_.FullName) -notmatch '(^|/)(_tmp|node_modules|target|\.git|\.m2repo|dist|bundle)(/|$)' })
    $badNames = @($all | Where-Object { $_.Name -match '(?i)^(private.*\.pem|private\.key|id_rsa|id_ed25519)$' })
    foreach ($f in $badNames) {
        Add-Fail ("{0}:1: 仓库内出现私钥文件" -f (Get-RelPath $f.FullName))
    }
    $textExt = @('.md', '.txt', '.sh', '.ps1', '.json', '.yml', '.yaml', '.example', '.env', '.conf',
                 '.service', '.sql', '.java', '.ts', '.tsx', '.vue', '.js', '.jsx', '.properties',
                 '.xml', '.pem', '.key', '.cmd', '.bat', '.gradle', '.toml', '.ini')
    foreach ($f in $all) {
        if ($textExt -notcontains $f.Extension.ToLowerInvariant()) { continue }
        if ($f.Length -gt 2MB) { continue }
        $lineNo = 0
        try {
            $content = @(Get-Content -LiteralPath $f.FullName -Encoding UTF8 -ErrorAction Stop)
        } catch {
            continue
        }
        foreach ($line in $content) {
            $lineNo++
            if ($line -match 'BEGIN (?:[A-Z0-9]+ )?PRIVATE KEY') {
                Add-Fail ("{0}:{1}: 文件内含私钥块" -f (Get-RelPath $f.FullName), $lineNo)
            }
        }
    }
    End-Gate
}

# ---------------------------------------------------------------------------
# 白名单清理提示 + 汇总
# ---------------------------------------------------------------------------
if ($Only.Count -eq 0) {
    for ($i = 0; $i -lt $script:AllowList.Count; $i++) {
        if (-not $script:AllowUsed.ContainsKey($i)) {
            $a = $script:AllowList[$i]
            Write-Host "  [WARN] 白名单未命中（问题可能已修复，请清理）：$($a.Gate) $($a.Path)" -ForegroundColor Yellow
        }
    }
}

$failed = @($script:Gates | Where-Object { -not $_.Ok })
Write-Host "`n============================================================"
if ($failed.Count -eq 0) {
    Write-Host (" [PASS] 部署卫生门禁全部通过（{0} 项，白名单 {1} 条）" -f $script:Gates.Count, $script:AllowList.Count) -ForegroundColor Green
    Write-Host '============================================================'
    exit 0
}
Write-Host (" [FAIL] {0} 项未通过：" -f $failed.Count) -ForegroundColor Red
foreach ($g in $failed) {
    Write-Host ("   - {0}（{1} 处命中）" -f $g.Id, $g.Fail) -ForegroundColor Red
}
Write-Host '============================================================'
exit 1
