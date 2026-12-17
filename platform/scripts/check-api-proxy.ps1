<#
.SYNOPSIS
    前端 API 前缀 ↔ Vite dev 代理一致性门禁

.DESCRIPTION
    背景：vite.config.ts 的 dev 代理按路径前缀分发到 org(18081)/assign(18083)/authz(18084)。
    少配一条，请求就会被 '/api' 兜底规则打到 org，表现为 500/404（"网络异常，加载失败"）。
    这类问题 typecheck 抓不到、单测也抓不到，只能在静态配置层做一致性校验。

    本脚本做两件事：
      1) 从 frontend/src/api/**/*.ts 提取所有 /api/v1/<seg> 前缀（忽略 // 与 /* */ 注释）；
      2) 从 frontend/vite.config.ts 提取 proxy 的 /api/v1/* 键。
      前端用到但代理未覆盖 → 逐条打印 "前缀 ← 首次引用位置"，退出码 1。
    额外校验声明顺序：较宽的规则不能排在更具体的规则前面（Vite 取第一个匹配项）。

    退出码：0 通过；1 不一致；2 路径/配置缺失等脚本自身错误。

.EXAMPLE
    ./check-api-proxy.ps1
    ./check-api-proxy.ps1 -FrontendRoot ..\frontend
#>
#Requires -Version 5.1
[CmdletBinding()]
param(
    [string]$FrontendRoot = '',
    [string]$ApiDir = '',
    [string]$ViteConfig = '',
    [string]$NginxConfig = ''
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($FrontendRoot)) {
    $FrontendRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\frontend'))
}
if ([string]::IsNullOrWhiteSpace($ApiDir)) { $ApiDir = Join-Path $FrontendRoot 'src\api' }
if ([string]::IsNullOrWhiteSpace($ViteConfig)) { $ViteConfig = Join-Path $FrontendRoot 'vite.config.ts' }
if ([string]::IsNullOrWhiteSpace($NginxConfig)) {
    $NginxConfig = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\deploy\nginx\orgauth.conf'))
}

foreach ($p in @($ApiDir, $ViteConfig, $NginxConfig)) {
    if (-not (Test-Path -LiteralPath $p)) {
        Write-Host "  [FAIL] 找不到路径：$p" -ForegroundColor Red
        exit 2
    }
}

# ---------------------------------------------------------------------------
# 去掉 TS 注释：块注释可跨行；行注释只在字符串字面量之外生效，
# 避免把 'http://...' 之类字符串里的 "//" 误判成注释。
# ---------------------------------------------------------------------------
function Remove-TsComments {
    param([string]$Text)

    $Text = [regex]::Replace($Text, '/\*[\s\S]*?\*/', '')
    $sb = New-Object System.Text.StringBuilder
    foreach ($line in ($Text -split "`r?`n")) {
        $quote = [char]0
        $escaped = $false
        $cut = -1
        for ($i = 0; $i -lt $line.Length; $i++) {
            $ch = $line[$i]
            if ($quote -ne [char]0) {
                if ($escaped) { $escaped = $false; continue }
                if ($ch -eq '\') { $escaped = $true; continue }
                if ($ch -eq $quote) { $quote = [char]0 }
                continue
            }
            if ($ch -eq '''' -or $ch -eq '"' -or $ch -eq '`') {
                $quote = $ch
                continue
            }
            if ($ch -eq '/' -and ($i + 1) -lt $line.Length -and $line[$i + 1] -eq '/') {
                $cut = $i
                break
            }
        }
        if ($cut -ge 0) {
            [void]$sb.AppendLine($line.Substring(0, $cut))
        } else {
            [void]$sb.AppendLine($line)
        }
    }
    return $sb.ToString()
}

# ---------------------------------------------------------------------------
# 目标 → 服务名。vite 用 orgTarget/assignTarget/authzTarget 变量，nginx 用
# upstream 名（orgauth_org 等）或字面量 127.0.0.1:端口，两种都要认。
# ---------------------------------------------------------------------------
function Get-ServiceName {
    param([string]$Target)
    if ([string]::IsNullOrWhiteSpace($Target)) { return $null }
    $t = $Target.Trim().Trim("'").Trim('"')
    if ($t -match '(?i)authz|18084') { return 'authz' }
    if ($t -match '(?i)assign|18083') { return 'assign' }
    if ($t -match '(?i)(^|[^a-z])org($|[^a-z])|orgTarget|18081') { return 'org' }
    return $null
}

# nginx 的注释以 # 到行尾；配置里没有含 # 的字符串，直接按行截断即可。
function Remove-NginxComments {
    param([string]$Text)
    $out = foreach ($line in ($Text -split "`r?`n")) {
        $idx = $line.IndexOf('#')
        if ($idx -ge 0) { $line.Substring(0, $idx) } else { $line }
    }
    return ($out -join "`n")
}

# 解析 nginx 的 API location：路径、proxy_pass 目标、目标服务。
# 只取 /api/v1/<seg>，刻意排除 '/api/' 兜底——否则任何缺前缀都会被兜底掩盖。
function Get-NginxApiLocations {
    param([string]$Text)
    $clean = Remove-NginxComments -Text $Text
    $lines = $clean -split "`r?`n"
    $locs = New-Object System.Collections.ArrayList

    for ($i = 0; $i -lt $lines.Length; $i++) {
        $line = $lines[$i]
        $lm = [regex]::Match($line, '^\s*location\s+(?:(=|\^~|~\*?)\s+)?([^\s{]+)\s*\{')
        if (-not $lm.Success) { continue }

        $path = $lm.Groups[2].Value.TrimEnd('/')
        if ($path -notmatch '^/api/v1/[A-Za-z0-9_-]+') { continue }

        $open = $line.IndexOf('{')
        $rest = if ($open -ge 0) { $line.Substring($open + 1) } else { '' }
        $depth = 1
        $target = ''
        $pm = [regex]::Match($rest, 'proxy_pass\s+http://([^;/\s]+)')
        if ($pm.Success) { $target = $pm.Groups[1].Value }
        $depth += ([regex]::Matches($rest, '\{')).Count - ([regex]::Matches($rest, '\}')).Count

        $j = $i + 1
        while ($j -lt $lines.Length -and $depth -gt 0) {
            $l = $lines[$j]
            if ([string]::IsNullOrWhiteSpace($target)) {
                $pm = [regex]::Match($l, 'proxy_pass\s+http://([^;/\s]+)')
                if ($pm.Success) { $target = $pm.Groups[1].Value }
            }
            $depth += ([regex]::Matches($l, '\{')).Count - ([regex]::Matches($l, '\}')).Count
            $j++
        }

        [void]$locs.Add([pscustomobject]@{
                Path    = $path
                Target  = $target
                Service = (Get-ServiceName -Target $target)
            })
    }
    return $locs
}

# ---------------------------------------------------------------------------
# 1. 前端前缀：/api/v1/<第一段>，按文件记录首次引用位置
# ---------------------------------------------------------------------------
$apiFiles = @(Get-ChildItem -LiteralPath $ApiDir -Recurse -File -Filter '*.ts' | Sort-Object FullName)
if ($apiFiles.Count -eq 0) {
    Write-Host "  [FAIL] $ApiDir 下没有 .ts 文件" -ForegroundColor Red
    exit 2
}

$prefixes = @{}
foreach ($file in $apiFiles) {
    $text = [System.IO.File]::ReadAllText($file.FullName, [System.Text.Encoding]::UTF8)
    $clean = Remove-TsComments -Text $text
    $lines = $clean -split "`r?`n"
    for ($i = 0; $i -lt $lines.Length; $i++) {
        foreach ($m in [regex]::Matches($lines[$i], '/api/v1/([A-Za-z0-9_-]+)')) {
            $prefix = $m.Groups[1].Value
            if (-not $prefixes.ContainsKey($prefix)) {
                $prefixes[$prefix] = New-Object System.Collections.ArrayList
            }
            $rel = $file.FullName.Substring($FrontendRoot.Length).TrimStart('\', '/')
            $loc = '{0}:{1}' -f $rel, ($i + 1)
            if (-not $prefixes[$prefix].Contains($loc)) { [void]$prefixes[$prefix].Add($loc) }
        }
    }
}

# ---------------------------------------------------------------------------
# 2. vite.config.ts 中已声明的代理键 + target（只看 "键": { 形式，忽略注释）
# ---------------------------------------------------------------------------
$viteText = [System.IO.File]::ReadAllText($ViteConfig, [System.Text.Encoding]::UTF8)
$viteClean = Remove-TsComments -Text $viteText
$proxyKeys = New-Object System.Collections.ArrayList
$viteRules = New-Object System.Collections.ArrayList
# 代理块内没有嵌套对象，用非贪婪匹配到第一个 '}' 即可覆盖整段配置。
foreach ($m in [regex]::Matches($viteClean, '["''](/api/v1/[^"'']*)["'']\s*:\s*\{([\s\S]*?)\}')) {
    $key = $m.Groups[1].Value.TrimEnd('/')
    $target = ''
    $tm = [regex]::Match($m.Groups[2].Value, 'target\s*:\s*([A-Za-z0-9_]+|["''][^"'']*["''])')
    if ($tm.Success) { $target = $tm.Groups[1].Value.Trim("'").Trim('"') }
    if (-not $proxyKeys.Contains($key)) {
        [void]$proxyKeys.Add($key)
        [void]$viteRules.Add([pscustomobject]@{
                Key     = $key
                Target  = $target
                Service = (Get-ServiceName -Target $target)
            })
    }
}
if ($proxyKeys.Count -eq 0) {
    Write-Host "  [FAIL] 未能从 $ViteConfig 解析出任何 /api/v1/* 代理配置" -ForegroundColor Red
    exit 2
}

# ---------------------------------------------------------------------------
# 3. 覆盖判定：'/api/v1/<seg>' 或更具体的 '/api/v1/<seg>/...' 都算覆盖
# ---------------------------------------------------------------------------
$missing = @()
foreach ($prefix in ($prefixes.Keys | Sort-Object)) {
    $full = "/api/v1/$prefix"
    $covered = $false
    foreach ($key in $proxyKeys) {
        if ($key -eq $full -or $key.StartsWith($full + '/')) {
            $covered = $true
            break
        }
    }
    if (-not $covered) {
        $missing += [pscustomobject]@{
            Prefix = $full
            Refs   = ($prefixes[$prefix] -join ', ')
        }
    }
}

# ---------------------------------------------------------------------------
# 4. 顺序判定：Vite 取第一个匹配项，宽规则排在具体规则前会吃掉后者
# ---------------------------------------------------------------------------
$orderIssues = @()
for ($i = 0; $i -lt $proxyKeys.Count; $i++) {
    for ($j = $i + 1; $j -lt $proxyKeys.Count; $j++) {
        $wide = $proxyKeys[$i]
        $narrow = $proxyKeys[$j]
        if ($narrow.StartsWith($wide + '/')) {
            $orderIssues += [pscustomobject]@{ Wide = $wide; Narrow = $narrow }
        }
    }
}

Write-Host ("  [INFO] 前端 /api/v1 前缀 {0} 个；vite 代理规则 {1} 条" -f $prefixes.Count, $proxyKeys.Count) -ForegroundColor DarkGray

if ($missing.Count -gt 0) {
    Write-Host ("  [FAIL] 前端使用但 vite.config.ts 未配置代理的前缀（{0} 个）：" -f $missing.Count) -ForegroundColor Red
    foreach ($item in $missing) {
        Write-Host ("    {0}    ← {1}" -f $item.Prefix, $item.Refs) -ForegroundColor Red
    }
    Write-Host '    处理：在 proxy 中补该前缀（按后端控制器归属选 target），并把更具体的规则排在前面。' -ForegroundColor Yellow
    exit 1
}

if ($orderIssues.Count -gt 0) {
    Write-Host ("  [FAIL] 代理顺序错误：更宽的规则排在更具体的规则之前（{0} 处）：" -f $orderIssues.Count) -ForegroundColor Red
    foreach ($item in $orderIssues) {
        Write-Host ("    {0} 会先于 {1} 命中，后者永远不生效" -f $item.Wide, $item.Narrow) -ForegroundColor Red
    }
    exit 1
}

# ---------------------------------------------------------------------------
# 5. nginx 部署配置：vite 声明过的每条 /api/v1/* 前缀，必须有一条同名
#    location 且指向同一个服务。
#
# 为什么单独查 nginx：生产没有 vite dev server，前端请求由 nginx 转发。
# 少一条 location 会被 '/api/' 兜底到 org（页面 404/500），而 typecheck、
# 单测、vite 门禁都发现不了。这里把"部署配置"纳入同一个门禁。
# ---------------------------------------------------------------------------
$nginxText = [System.IO.File]::ReadAllText($NginxConfig, [System.Text.Encoding]::UTF8)
$nginxClean = Remove-NginxComments -Text $nginxText
$nginxOpen = ([regex]::Matches($nginxClean, '\{')).Count
$nginxClose = ([regex]::Matches($nginxClean, '\}')).Count
if ($nginxOpen -ne $nginxClose) {
    Write-Host ("  [FAIL] nginx 花括号不配对：{{={0} }}={1}（$NginxConfig）" -f $nginxOpen, $nginxClose) -ForegroundColor Red
    exit 1
}
$nginxLocs = Get-NginxApiLocations -Text $nginxText
$nginxMap = @{}
$nginxDup = @()
$nginxUnknown = @()
foreach ($loc in $nginxLocs) {
    if ($nginxMap.ContainsKey($loc.Path)) {
        $nginxDup += $loc.Path
    } else {
        $nginxMap[$loc.Path] = $loc
    }
    if ([string]::IsNullOrWhiteSpace($loc.Target)) {
        $nginxUnknown += ("{0}（没有 proxy_pass）" -f $loc.Path)
    } elseif (-not $loc.Service) {
        $nginxUnknown += ("{0} → {1}（无法识别目标服务）" -f $loc.Path, $loc.Target)
    }
}

$nginxMissing = @()
$nginxMismatch = @()
foreach ($rule in $viteRules) {
    if (-not $nginxMap.ContainsKey($rule.Key)) {
        $nginxMissing += $rule
        continue
    }
    $loc = $nginxMap[$rule.Key]
    if ($rule.Service -and $loc.Service -and $rule.Service -ne $loc.Service) {
        $nginxMismatch += [pscustomobject]@{
            Prefix     = $rule.Key
            ViteTarget = $rule.Service
            NginxTarget = $loc.Service
        }
    }
}

Write-Host ("  [INFO] 前端 /api/v1 前缀 {0} 个；vite 代理规则 {1} 条；nginx API location {2} 条" -f `
        $prefixes.Count, $proxyKeys.Count, $nginxLocs.Count) -ForegroundColor DarkGray

if ($missing.Count -gt 0) {
    Write-Host ("  [FAIL] 前端使用但 vite.config.ts 未配置代理的前缀（{0} 个）：" -f $missing.Count) -ForegroundColor Red
    foreach ($item in $missing) {
        Write-Host ("    {0}    ← {1}" -f $item.Prefix, $item.Refs) -ForegroundColor Red
    }
    Write-Host '    处理：在 proxy 中补该前缀（按后端控制器归属选 target），并把更具体的规则排在前面。' -ForegroundColor Yellow
    exit 1
}

if ($orderIssues.Count -gt 0) {
    Write-Host ("  [FAIL] 代理顺序错误：更宽的规则排在更具体的规则之前（{0} 处）：" -f $orderIssues.Count) -ForegroundColor Red
    foreach ($item in $orderIssues) {
        Write-Host ("    {0} 会先于 {1} 命中，后者永远不生效" -f $item.Wide, $item.Narrow) -ForegroundColor Red
    }
    exit 1
}

if ($nginxDup.Count -gt 0) {
    Write-Host ("  [FAIL] nginx 存在重复 location（{0} 处，nginx -t 会直接报 duplicate location）：" -f $nginxDup.Count) -ForegroundColor Red
    foreach ($p in ($nginxDup | Sort-Object -Unique)) { Write-Host ("    {0}" -f $p) -ForegroundColor Red }
    exit 1
}

if ($nginxUnknown.Count -gt 0) {
    Write-Host ("  [FAIL] nginx API location 的 proxy_pass 缺失或目标无法识别（{0} 处）：" -f $nginxUnknown.Count) -ForegroundColor Red
    foreach ($p in $nginxUnknown) { Write-Host ("    {0}" -f $p) -ForegroundColor Red }
    exit 1
}

if ($nginxMissing.Count -gt 0) {
    Write-Host ("  [FAIL] nginx 缺少 vite 已声明的代理前缀（{0} 个）：" -f $nginxMissing.Count) -ForegroundColor Red
    foreach ($rule in $nginxMissing) {
        Write-Host ("    {0}  (vite target={1})" -f $rule.Key, $(if ($rule.Target) { $rule.Target } else { '?' })) -ForegroundColor Red
    }
    Write-Host "    处理：在 $NginxConfig 补同名 location，并在 platform/ci.ps1 重跑本门禁。" -ForegroundColor Yellow
    exit 1
}

if ($nginxMismatch.Count -gt 0) {
    Write-Host ("  [FAIL] nginx 与 vite 的目标服务不一致（{0} 处）：" -f $nginxMismatch.Count) -ForegroundColor Red
    foreach ($item in $nginxMismatch) {
        Write-Host ("    {0}  vite→{1}  nginx→{2}" -f $item.Prefix, $item.ViteTarget, $item.NginxTarget) -ForegroundColor Red
    }
    Write-Host '    处理：按后端控制器归属改正 nginx 的 proxy_pass（authz=18084 / assign=18083 / org=18081）。' -ForegroundColor Yellow
    exit 1
}

Write-Host ("  [PASS] API 代理一致性：{0} 个前端前缀被 vite 覆盖；nginx {1} 条 location 与 vite 的 {2} 条规则逐条同名同目标" -f `
        $prefixes.Count, $nginxLocs.Count, $proxyKeys.Count) -ForegroundColor Green
exit 0
