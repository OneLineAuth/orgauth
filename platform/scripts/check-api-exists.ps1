<#
.SYNOPSIS
    前端调用路径 ↔ 后端真实路由一致性门禁

.DESCRIPTION
    背景：前端 api 层出现的 /api/v1/... 路径，后端可能根本没有对应控制器
    （集合详情、org-views、auth/act-as 都曾因此 404）。这类问题 typecheck 抓不到，
    只有用户点进页面才会暴露。本脚本做静态对齐：

      1) 从 frontend/src/api/**/*.ts 提取所有 '/api/v1/...' 字符串字面量
         （模板串 ${...} 与契约占位 {id} 统一归一化为 {}，忽略注释）；
      2) 从 backend/*/src/main/java/**/*Controller.java 提取路由：
         类级 @RequestMapping 前缀 + 方法级 @GetMapping/@PostMapping/
         @PutMapping/@DeleteMapping/@PatchMapping/@RequestMapping；
      3) 逐段比较（后端 {} 可匹配任意一段；前端 {} 必须对应后端 {}），
         前端路径找不到任何后端路由 → 逐条打印 "文件:行 路径"，退出码 1。

    扫描全部后端模块（org / assign / authz / common），不按服务拆分。

    允许清单：脚本顶部 $AllowList。每条必须写 Path + Reason；只允许放
    "后端确实没有、但按设计可接受"的特例（例如外部网关托管、仅 mock 用）。
    当前用例不匹配时默认报红，不要为了变绿随手加白。

    退出码：0 通过；1 存在前端调用但后端不存在的路径；2 脚本自身错误（路径缺失/白名单缺原因）。

.EXAMPLE
    ./check-api-exists.ps1
    ./check-api-exists.ps1 -FrontendRoot ..\frontend -BackendRoot ..\backend
#>
#Requires -Version 5.1
[CmdletBinding()]
param(
    [string]$FrontendRoot = '',
    [string]$BackendRoot = ''
)

$ErrorActionPreference = 'Stop'

# ---------------------------------------------------------------------------
# 允许清单（每条必须有原因）
# 格式：@{ Path = '/api/v1/xxx'; Reason = '为什么后端可以没有这个路径' }
# 默认 0 条：当前前端已与后端对齐；新增白名单请在 PR 里说明原因。
# ---------------------------------------------------------------------------
$script:AllowList = @(
    # 示例（不要直接取消注释，除非确有特例）：
    # @{ Path = '/api/v1/gateway-only/ping'; Reason = '由外部网关提供，不在本仓库后端实现' }
)

if ([string]::IsNullOrWhiteSpace($FrontendRoot)) {
    $FrontendRoot = [System.IO.Path]::GetFullPath((Join-Path (Split-Path -Parent $PSScriptRoot) 'frontend'))
}
if ([string]::IsNullOrWhiteSpace($BackendRoot)) {
    $BackendRoot = [System.IO.Path]::GetFullPath((Join-Path (Split-Path -Parent $PSScriptRoot) 'backend'))
}
$ApiDir = [System.IO.Path]::Combine($FrontendRoot, 'src', 'api')

foreach ($p in @($ApiDir, $BackendRoot)) {
    if (-not (Test-Path -LiteralPath $p)) {
        Write-Host "  [FAIL] 找不到路径：$p" -ForegroundColor Red
        exit 2
    }
}

# ---------------------------------------------------------------------------
# 去掉代码注释，保留字符串（单引号/双引号/反引号/Java 文本块），
# 输出与原文等长、换行不丢，便于按行号定位。
# ---------------------------------------------------------------------------
function Remove-CodeComments {
    param([string]$Text)

    $sb = New-Object System.Text.StringBuilder -ArgumentList $Text.Length
    $state = 'normal'
    $quote = [char]0
    $escaped = $false

    for ($i = 0; $i -lt $Text.Length; $i++) {
        $ch = $Text[$i]

        if ($state -eq 'normal') {
            if ($ch -eq '/' -and ($i + 1) -lt $Text.Length) {
                $next = $Text[$i + 1]
                if ($next -eq '/') {
                    [void]$sb.Append('  ')
                    $i++
                    $state = 'line'
                    continue
                }
                if ($next -eq '*') {
                    [void]$sb.Append('  ')
                    $i++
                    $state = 'block'
                    continue
                }
            }
            if ($ch -eq '"' -and ($i + 2) -lt $Text.Length -and
                $Text[$i + 1] -eq '"' -and $Text[$i + 2] -eq '"') {
                [void]$sb.Append('"""')
                $i += 2
                $state = 'textblock'
                continue
            }
            if ($ch -eq '"' -or $ch -eq '''' -or $ch -eq '`') {
                $quote = $ch
                $state = 'string'
                [void]$sb.Append($ch)
                continue
            }
            [void]$sb.Append($ch)
        }
        elseif ($state -eq 'line') {
            if ($ch -eq "`r" -or $ch -eq "`n") {
                [void]$sb.Append($ch)
                $state = 'normal'
            } else {
                [void]$sb.Append(' ')
            }
        }
        elseif ($state -eq 'block') {
            if ($ch -eq '*' -and ($i + 1) -lt $Text.Length -and $Text[$i + 1] -eq '/') {
                [void]$sb.Append('  ')
                $i++
                $state = 'normal'
                continue
            }
            if ($ch -eq "`r" -or $ch -eq "`n") {
                [void]$sb.Append($ch)
            } else {
                [void]$sb.Append(' ')
            }
        }
        elseif ($state -eq 'string') {
            [void]$sb.Append($ch)
            if ($escaped) {
                $escaped = $false
            } elseif ($ch -eq '\') {
                $escaped = $true
            } elseif ($ch -eq $quote) {
                $state = 'normal'
            }
        }
        elseif ($state -eq 'textblock') {
            if ($ch -eq '"' -and ($i + 2) -lt $Text.Length -and
                $Text[$i + 1] -eq '"' -and $Text[$i + 2] -eq '"') {
                [void]$sb.Append('"""')
                $i += 2
                $state = 'normal'
                continue
            }
            [void]$sb.Append($ch)
        }
    }
    return $sb.ToString()
}

# ---------------------------------------------------------------------------
# 路径归一化：去查询串、${...}/{x} → {}、折叠重复斜杠、去尾斜杠
# ---------------------------------------------------------------------------
function Normalize-ApiPath {
    param([string]$Path)

    if ([string]::IsNullOrWhiteSpace($Path)) { return '' }
    $p = $Path.Trim()
    $p = [regex]::Replace($p, '\?.*$', '')
    $p = [regex]::Replace($p, '\$\{[^}]*\}', '{}')
    $p = [regex]::Replace($p, '\{[^/{}]+\}', '{}')
    $p = [regex]::Replace($p, '/{2,}', '/')
    if (-not $p.StartsWith('/')) { $p = '/' + $p }
    if ($p.Length -gt 1) { $p = $p.TrimEnd('/') }
    return $p
}

# 后端 {} 可匹配任意非空段；前端 {} 只能匹配后端 {}（防止把字面量路由当变量）
function Test-RouteMatch {
    param([string]$FrontPath, [string]$RoutePath)

    $fs = $FrontPath.Split('/')
    $rs = $RoutePath.Split('/')
    if ($fs.Count -ne $rs.Count) { return $false }

    for ($i = 0; $i -lt $fs.Count; $i++) {
        $f = $fs[$i]
        $r = $rs[$i]
        if ($r -eq '{}') {
            if ([string]::IsNullOrEmpty($f)) { return $false }
            continue
        }
        if ($f -eq '{}') { return $false }
        if ($f -ne $r) { return $false }
    }
    return $true
}

# ---------------------------------------------------------------------------
# 1. 后端：解析所有 Controller 的类级前缀 + 方法级路由
# ---------------------------------------------------------------------------
$controllerFiles = @(
    Get-ChildItem -LiteralPath $BackendRoot -Recurse -File -Filter '*Controller.java' -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -match '[\\/]src[\\/]main[\\/]java[\\/]' } |
        Sort-Object FullName
)
if ($controllerFiles.Count -eq 0) {
    Write-Host "  [FAIL] $BackendRoot 下没有 src\main\java\**\*Controller.java" -ForegroundColor Red
    exit 2
}

$annotationRegex = [regex]'@(RequestMapping|GetMapping|PostMapping|PutMapping|DeleteMapping|PatchMapping)\b'
$routes = New-Object System.Collections.ArrayList
$routeSet = @{}

foreach ($file in $controllerFiles) {
    $raw = [System.IO.File]::ReadAllText($file.FullName, [System.Text.Encoding]::UTF8)
    $text = Remove-CodeComments -Text $raw

    $classMatch = [regex]::Match($text, '\b(?:class|interface)\s+[A-Za-z_]\w*')
    $classIndex = if ($classMatch.Success) { $classMatch.Index } else { 0 }

    # 逐个注解取参数（括号配平，字符串里的括号不计数）
    $annotations = New-Object System.Collections.ArrayList
    foreach ($m in $annotationRegex.Matches($text)) {
        $kind = $m.Groups[1].Value
        $i = $m.Index + $m.Length
        while ($i -lt $text.Length -and [char]::IsWhiteSpace($text[$i])) { $i++ }

        $argsText = ''
        if ($i -lt $text.Length -and $text[$i] -eq '(') {
            $start = $i + 1
            $depth = 1
            $j = $start
            $inString = $false
            $inEscape = $false
            while ($j -lt $text.Length) {
                $c = $text[$j]
                if ($inString) {
                    if ($inEscape) { $inEscape = $false }
                    elseif ($c -eq '\') { $inEscape = $true }
                    elseif ($c -eq '"') { $inString = $false }
                } else {
                    if ($c -eq '"') { $inString = $true }
                    elseif ($c -eq '(') { $depth++ }
                    elseif ($c -eq ')') {
                        $depth--
                        if ($depth -eq 0) { break }
                    }
                }
                $j++
            }
            if ($depth -eq 0) { $argsText = $text.Substring($start, $j - $start) }
        }

        [void]$annotations.Add([pscustomobject]@{
            Kind  = $kind
            Index = $m.Index
            Args  = $argsText
        })
    }

    $basePaths = @('')
    $classAnns = @($annotations | Where-Object { $_.Index -lt $classIndex -and $_.Kind -eq 'RequestMapping' })
    if ($classAnns.Count -gt 0) {
        $classAnn = $classAnns[$classAnns.Count - 1]
        $baseVals = @([regex]::Matches($classAnn.Args, '"((?:[^"\\]|\\.)*)"') |
            ForEach-Object { $_.Groups[1].Value } |
            Where-Object { $_.StartsWith('/') })
        if ($baseVals.Count -gt 0) { $basePaths = $baseVals }
    }

    foreach ($ann in @($annotations | Where-Object { $_.Index -gt $classIndex })) {
        $methodPaths = @([regex]::Matches($ann.Args, '"((?:[^"\\]|\\.)*)"') |
            ForEach-Object { $_.Groups[1].Value } |
            Where-Object { $_.StartsWith('/') })
        if ($methodPaths.Count -eq 0) { $methodPaths = @('') }

        foreach ($mp in $methodPaths) {
            foreach ($bp in $basePaths) {
                $base = $bp.TrimEnd('/')
                $tail = $mp.Trim()
                if ($tail -eq '') {
                    $combined = $base
                } else {
                    $combined = $base + '/' + $tail.TrimStart('/')
                }
                if ($combined -eq '') { $combined = '/' }
                $route = Normalize-ApiPath -Path $combined
                if (-not $routeSet.ContainsKey($route)) {
                    $routeSet[$route] = $true
                    [void]$routes.Add($route)
                }
            }
        }
    }
}

if ($routes.Count -eq 0) {
    Write-Host '  [FAIL] 未能从后端 Controller 解析出任何路由' -ForegroundColor Red
    exit 2
}

# ---------------------------------------------------------------------------
# 2. 前端：提取 api 目录下所有 /api/v1 字符串字面量，记录 文件:行
# ---------------------------------------------------------------------------
$apiFiles = @(Get-ChildItem -LiteralPath $ApiDir -Recurse -File -Filter '*.ts' | Sort-Object FullName)
if ($apiFiles.Count -eq 0) {
    Write-Host "  [FAIL] $ApiDir 下没有 .ts 文件" -ForegroundColor Red
    exit 2
}

$stringPatterns = @(
    "'(?:\\.|[^'\\])*'",
    '"(?:\\.|[^"\\])*"',
    '`(?:\\.|[^`\\])*`'
)

$frontEntries = New-Object System.Collections.ArrayList
$entryKeys = @{}
$frontPathSet = @{}

foreach ($file in $apiFiles) {
    $raw = [System.IO.File]::ReadAllText($file.FullName, [System.Text.Encoding]::UTF8)
    $clean = Remove-CodeComments -Text $raw
    $lines = $clean -split "`r?`n"
    $rel = $file.FullName.Substring($FrontendRoot.Length).TrimStart('\', '/')

    for ($i = 0; $i -lt $lines.Length; $i++) {
        foreach ($pattern in $stringPatterns) {
            foreach ($m in [regex]::Matches($lines[$i], $pattern)) {
                $body = $m.Value.Substring(1, $m.Value.Length - 2)
                if (-not $body.Trim().StartsWith('/api/v1')) { continue }

                $path = Normalize-ApiPath -Path $body
                if ($path -notmatch '^/api/v1(/|$)') { continue }

                $key = '{0}|{1}|{2}' -f $rel, ($i + 1), $path
                if ($entryKeys.ContainsKey($key)) { continue }
                $entryKeys[$key] = $true
                $frontPathSet[$path] = $true
                [void]$frontEntries.Add([pscustomobject]@{
                    File = $rel
                    Line = ($i + 1)
                    Path = $path
                })
            }
        }
    }
}

if ($frontEntries.Count -eq 0) {
    Write-Host "  [FAIL] 未从 $ApiDir 提取到任何 /api/v1 路径字面量" -ForegroundColor Red
    exit 2
}

# ---------------------------------------------------------------------------
# 3. 允许清单校验
# ---------------------------------------------------------------------------
$allowIndex = @{}
foreach ($item in @($script:AllowList)) {
    if ($null -eq $item) { continue }
    $allowPath = $null
    $reason = $null
    if ($item -is [hashtable]) {
        if ($item.ContainsKey('Path')) { $allowPath = [string]$item['Path'] }
        if ($item.ContainsKey('Reason')) { $reason = [string]$item['Reason'] }
    } else {
        $allowPath = [string]$item
    }
    if ([string]::IsNullOrWhiteSpace($allowPath) -or [string]::IsNullOrWhiteSpace($reason)) {
        Write-Host '  [FAIL] 允许清单条目缺少 Path 或 Reason（每条必须写原因）' -ForegroundColor Red
        exit 2
    }
    $allowIndex[(Normalize-ApiPath -Path $allowPath)] = $reason
}

# ---------------------------------------------------------------------------
# 4. 比对
# ---------------------------------------------------------------------------
$unmatched = New-Object System.Collections.ArrayList
$allowedHits = New-Object System.Collections.ArrayList

foreach ($entry in $frontEntries) {
    if ($allowIndex.ContainsKey($entry.Path)) {
        [void]$allowedHits.Add([pscustomobject]@{
            Entry  = $entry
            Reason = $allowIndex[$entry.Path]
        })
        continue
    }

    $found = $false
    foreach ($route in $routes) {
        if (Test-RouteMatch -FrontPath $entry.Path -RoutePath $route) {
            $found = $true
            break
        }
    }
    if (-not $found) { [void]$unmatched.Add($entry) }
}

Write-Host ("  [INFO] 前端 .ts {0} 个；路径字面量 {1} 处（唯一 {2} 条）；后端路由 {3} 条；允许清单 {4} 条" -f `
    $apiFiles.Count, $frontEntries.Count, $frontPathSet.Count, $routes.Count, $allowIndex.Count) -ForegroundColor DarkGray

foreach ($hit in $allowedHits) {
    Write-Host ("  [ALLOW] {0}:{1}  {2}  ← {3}" -f `
        $hit.Entry.File, $hit.Entry.Line, $hit.Entry.Path, $hit.Reason) -ForegroundColor Yellow
}

if ($unmatched.Count -gt 0) {
    Write-Host ("  [FAIL] 前端调用了后端不存在的接口（{0} 条）：" -f $unmatched.Count) -ForegroundColor Red
    foreach ($item in $unmatched) {
        Write-Host ("    {0}:{1}  {2}" -f $item.File, $item.Line, $item.Path) -ForegroundColor Red
    }
    Write-Host '    修复：在后端对应 Controller 补路由；确属特例才在脚本顶部 $AllowList 加白并写明原因。' -ForegroundColor Yellow
    exit 1
}

Write-Host ("  [PASS] 前端 {0} 条 /api/v1 路径全部能在后端路由中找到（含允许清单 {1} 条）" -f `
    $frontPathSet.Count, $allowedHits.Count) -ForegroundColor Green
exit 0
