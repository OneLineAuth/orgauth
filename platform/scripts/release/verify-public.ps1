# =============================================================================
# OrgAuth · 公开仓库自检（Windows）
#
# 七项检查，任一失败 exit 1：
#   1. 内部资料未泄漏：目标目录里没有内部资料目录、没有工作截图目录
#   2. 全树敏感词清零：导出树里所有文本文件都不含内部文档名（源码注释/SQL/脚本/Markdown）
#   3. 治理六件齐全：LICENSE / NOTICE / TRADEMARK / CONTRIBUTING / SECURITY / OPEN_CORE
#   4. 无构建产物：没有 target/ / node_modules/ / dist/
#   5. 可构建：把导出树复制到临时目录后跑
#        mvn -DskipTests -pl orgauth-authz -am package
#        pnpm install --frozen-lockfile
#        pnpm run typecheck
#      构建在**副本**里做，导出目录保持干净（否则第二次自检会因 target/ 失败）。
#   6. 商业版模块未泄漏：公开树内不得出现 platform/backend/orgauth-license
#   7. 无占位内容：弱凭据 / 占位邮箱 / 对外文档未完成标记
#
# 用法：
#   powershell -File platform/scripts/release/verify-public.ps1 -Target D:\myProject\01-OrgAuth\orgauth-public
#
# 说明：
#   第 2 项只把"内部文档名"当敏感词；不把"内部"本身当敏感词——
#   它是正常技术词（内部 token / 内部调用），全树清零既无意义也不可行。
#   敏感词在脚本里按字符拼出，避免自检脚本自己命中。
# =============================================================================
#Requires -Version 5.1
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true, Position = 0)]
    [string]$Target,
    # 目标环境没有 Maven/Node 时跳过第 5 项；输出显式打印 [skip]，结果不写成 5/5。
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false) } catch { }

function Fail([string]$Message, [int]$Code) {
    Write-Host "[FAIL] $Message" -ForegroundColor Red
    exit $Code
}

if (-not (Test-Path -LiteralPath $Target -PathType Container)) {
    Fail "目标目录不存在：$Target" 2
}
$targetPath = (Resolve-Path -LiteralPath $Target).Path

# 内部资料目录名临时拼出来：自检脚本本身也要进公开仓库，不能自己触发敏感词检查
$internalDocName = ('产' + '品' + '化')
$shotDirName = '截图'

# 敏感词同样在运行时拼装，避免脚本自身命中
$sensitivePattern = @(
    ('产' + '品' + '化'),
    ('交付' + '说明'),
    ('实施' + '提示词'),
    ('文章' + '发布' + '列表'),
    ('发布' + '列表'),
    ('任务' + '卡')
) | ForEach-Object { [regex]::Escape($_) }
$sensitiveRegex = New-Object System.Text.RegularExpressions.Regex (($sensitivePattern) -join '|')

# 允许的例外：仅"排除清单"用途，不引用内部文档内容。
# 例外必须显式、逐条列出，且只能覆盖这两个文件——白名单之外的任何命中仍然 FAIL。
$AllowedInternalRefs = @(
    @{ File = 'platform/scripts/docs-index.ps1';   Reason = '文档站索引需排除内部目录' },
    @{ File = 'platform/scripts/build-release.ps1'; Reason = '打包时需剔除内部说明文件' },
    @{ File = 'platform/scripts/release/export-public.ps1'; Reason = '导出脚本需按清单排除内部目录' },
    @{ File = 'platform/scripts/release/export-public.sh';  Reason = '导出脚本需按清单排除内部目录' },
    @{ File = 'PUBLIC_PATHS.txt'; Reason = '清单头部显式声明不导出目录' }
)
$allowedInternalMap = @{}
foreach ($allowed in $AllowedInternalRefs) { $allowedInternalMap[$allowed.File] = $allowed.Reason }

$failures = New-Object System.Collections.Generic.List[string]

function Write-Check([int]$Index, [string]$Title, [bool]$Ok, [string]$Detail) {
    $label = "[$Index/7] $Title"
    $dots = '.' * [Math]::Max(4, 46 - $label.Length)
    if ($Ok) {
        Write-Host ("{0} {1} PASS" -f $label, $dots) -ForegroundColor Green
    } else {
        Write-Host ("{0} {1} FAIL" -f $label, $dots) -ForegroundColor Red
        $script:failures.Add($Title)
    }
    if ($Detail) { Write-Host ("       $Detail") }
}

function Get-TextFiles([string]$Root) {
    $allow = @('.md', '.txt', '.java', '.sql', '.ts', '.vue', '.js', '.mjs', '.json', '.yml',
        '.yaml', '.xml', '.html', '.ps1', '.sh', '.properties', '.css', '.scss')
    Get-ChildItem -LiteralPath $Root -Recurse -File -Force | Where-Object {
        $allow -contains $_.Extension.ToLowerInvariant() -or $_.Name -eq '.gitignore'
    }
}

function Find-PatternHits([System.IO.FileInfo[]]$Files) {
    $hits = @()
    foreach ($file in $Files) {
        try {
            $text = [System.IO.File]::ReadAllText($file.FullName, [System.Text.Encoding]::UTF8)
        } catch {
            continue
        }
        if (-not $sensitiveRegex.IsMatch($text)) { continue }
        $lineNo = 0
        foreach ($line in ($text -split "`r?`n")) {
            $lineNo++
            if ($sensitiveRegex.IsMatch($line)) {
                $hits += [pscustomobject]@{ File = $file.FullName; Line = $lineNo; Text = $line.Trim() }
            }
        }
    }
    return $hits
}

Write-Host ''
Write-Host '== OrgAuth 公开仓库自检 ==' -ForegroundColor Cyan
Write-Host "目标：$targetPath"
Write-Host ''

# ---------------------------------------------------------------- 1. 内部资料未泄漏
$leakDocs = Test-Path -LiteralPath (Join-Path $targetPath ('platform/docs/' + $internalDocName))
$leakShots = Test-Path -LiteralPath (Join-Path $targetPath $shotDirName)
Write-Check 1 '内部资料未泄漏' (-not $leakDocs -and -not $leakShots) `
    ("内部资料目录=" + $(if ($leakDocs) { '存在（FAIL）' } else { '不存在' }) +
     "；工作截图目录=" + $(if ($leakShots) { '存在（FAIL）' } else { '不存在' }))

# ---------------------------------------------------------------- 2. 全树敏感词
$allFiles = @(Get-TextFiles $targetPath)
$allHits = @(Find-PatternHits $allFiles)
$violations = @()
$exceptions = @()
foreach ($hit in $allHits) {
    $rel = $hit.File.Substring($targetPath.Length).TrimStart('\', '/') -replace '\\', '/'
    if ($allowedInternalMap.ContainsKey($rel)) {
        $exceptions += [pscustomobject]@{ Rel = $rel; Reason = $allowedInternalMap[$rel] }
    } else {
        $violations += [pscustomobject]@{ Rel = $rel; Line = $hit.Line; Text = $hit.Text }
    }
}
$check2Detail = if ($violations.Count -eq 0) {
    "0 命中 / $($exceptions.Count) 例外（白名单，已复核）"
} else {
    "违规 $($violations.Count) 处（另有 $($exceptions.Count) 例外）"
}
Write-Check 2 '全树敏感词清零（内部文档名）' ($violations.Count -eq 0) `
    ("扫描 {0} 个文本文件；{1}" -f $allFiles.Count, $check2Detail)
foreach ($exception in ($exceptions | Sort-Object Rel -Unique)) {
    Write-Host ("       例外：{0}（{1}）" -f $exception.Rel, $exception.Reason) -ForegroundColor DarkGray
}
if ($violations.Count -gt 0) {
    foreach ($sample in ($violations | Select-Object -First 12)) {
        Write-Host ("       - {0}:{1}  {2}" -f $sample.Rel, $sample.Line, $sample.Text) -ForegroundColor DarkYellow
    }
}

# ---------------------------------------------------------------- 3. 治理六件 + LICENSE
$governance = @('LICENSE', 'NOTICE', 'TRADEMARK.md', 'CONTRIBUTING.md', 'SECURITY.md', 'OPEN_CORE.md')
$missing = @($governance | Where-Object { -not (Test-Path -LiteralPath (Join-Path $targetPath $_)) })

# LICENSE 双断言：只断字节数会在文本微调时误报，只断哈希则报错不友好。
$licensePath = Join-Path $targetPath 'LICENSE'
$licenseBytes = 0
$licenseHash = ''
$licenseOk = $false
if (Test-Path -LiteralPath $licensePath -PathType Leaf) {
    $licenseBytes = (Get-Item -LiteralPath $licensePath).Length
    $licenseHash = (Get-FileHash -LiteralPath $licensePath -Algorithm SHA256).Hash.ToUpperInvariant()
    $licenseOk = ($licenseBytes -eq 11357) -and
        ($licenseHash -eq 'B40930BBCF80744C86C46A12BC9DA056641D722716C378F5659B9E555EF833E1')
}
$licenseDetail = "LICENSE：$licenseBytes 字节 / " +
    $(if ($licenseHash) { $licenseHash } else { '缺失' }) +
    $(if ($licenseOk) { '' } else { '（期望 11357 字节 + B40930BBCF80744C86C46A12BC9DA056641D722716C378F5659B9E555EF833E1）' })
Write-Check 3 '治理六件齐全 + LICENSE 校验和' ($missing.Count -eq 0 -and $licenseOk) `
    ("缺失：" + $(if ($missing.Count -eq 0) { '无' } else { $missing -join ', ' }) + "；" + $licenseDetail)

# ---------------------------------------------------------------- 4. 无构建产物
$badDirs = @(Get-ChildItem -LiteralPath $targetPath -Recurse -Directory -Force |
    Where-Object { @('target', 'node_modules', 'dist') -contains $_.Name })
$badRel = @($badDirs | ForEach-Object { $_.FullName.Substring($targetPath.Length).TrimStart('\', '/') })
Write-Check 4 '无构建产物（target/node_modules/dist）' ($badDirs.Count -eq 0) `
    ("命中目录数：" + $badDirs.Count + $(if ($badDirs.Count -gt 0) { '：' + ($badRel -join ', ') } else { '' }))

# ---------------------------------------------------------------- 5. 可构建（在副本里）
if ($SkipBuild) {
    Write-Host ("[5/7] " + '可构建（--skip-build）'.PadRight(42) + ' SKIP')
    Write-Host '       [skip] 第 5 项（--skip-build）：本次不验证构建'
} else {
$buildDetail = ''
$buildOk = $false
$tempRoot = Join-Path ([IO.Path]::GetTempPath()) ('orgauth-verify-' + [guid]::NewGuid().ToString('N'))
try {
    New-Item -ItemType Directory -Path $tempRoot -Force | Out-Null
    $workCopy = Join-Path $tempRoot 'export'
    Copy-Item -LiteralPath $targetPath -Destination $workCopy -Recurse -Force

    $mvn = Get-Command mvn -ErrorAction SilentlyContinue
    $mvnOk = $false
    $mvnLine = ''
    if (-not $mvn) {
        $buildDetail = '找不到 mvn（需要 Maven 3.9+）'
    } else {
        $backend = Join-Path $workCopy 'platform/backend'
        $mvnLog = Join-Path $tempRoot 'mvn.log'
        $mvnProc = Start-Process -FilePath $mvn.Source `
            -ArgumentList @('-DskipTests', '-pl', 'orgauth-authz', '-am', 'package') `
            -WorkingDirectory $backend -Wait -PassThru -WindowStyle Hidden `
            -RedirectStandardOutput $mvnLog -RedirectStandardError ($mvnLog + '.err')
        $mvnOk = ($mvnProc.ExitCode -eq 0)
        $mvnHit = Select-String -LiteralPath $mvnLog -Pattern 'BUILD SUCCESS' -ErrorAction SilentlyContinue |
            Select-Object -First 1
        if ($mvnHit) { $mvnLine = $mvnHit.Line.Trim() }
        if (-not $mvnOk) {
            $buildDetail = "mvn 失败（日志：$mvnLog）"
            Write-Host '  ---- mvn 末尾 ----' -ForegroundColor DarkYellow
            Get-Content -LiteralPath $mvnLog -Tail 15 -ErrorAction SilentlyContinue |
                ForEach-Object { Write-Host "  $_" -ForegroundColor DarkYellow }
        }
    }

    $pnpm = Get-Command pnpm -ErrorAction SilentlyContinue
    $installOk = $false
    $typecheckOk = $false
    if (-not $pnpm) {
        $buildDetail = ($buildDetail + ' 找不到 pnpm（需要 Node 18+ 与 pnpm）').Trim()
    } else {
        $frontend = Join-Path $workCopy 'platform/frontend'
        $installLog = Join-Path $tempRoot 'pnpm-install.log'
        $typecheckLog = Join-Path $tempRoot 'pnpm-typecheck.log'

        if (-not (Test-Path -LiteralPath (Join-Path $frontend 'pnpm-lock.yaml'))) {
            # 不给"没有锁文件所以退化"的口子：没有锁文件 = 构建不可复现 = 自检失败
            $buildDetail = '公开仓库缺少 pnpm-lock.yaml（构建不可复现；先提交锁文件再导出）'
            Write-Host '  ---- 缺少 pnpm-lock.yaml ----' -ForegroundColor DarkYellow
        } else {
            Push-Location $frontend
            try {
                & cmd /c "pnpm install --frozen-lockfile > `"$installLog`" 2>&1"
                $installOk = ($LASTEXITCODE -eq 0)
                if ($installOk) {
                    & cmd /c "pnpm run typecheck > `"$typecheckLog`" 2>&1"
                    $typecheckOk = ($LASTEXITCODE -eq 0)
                }
            } finally {
                Pop-Location
            }
            if (-not $installOk) {
                $buildDetail = "pnpm install --frozen-lockfile 失败（日志：$installLog）"
                Write-Host '  ---- pnpm install 末尾 ----' -ForegroundColor DarkYellow
                Get-Content -LiteralPath $installLog -Tail 15 -ErrorAction SilentlyContinue |
                    ForEach-Object { Write-Host "  $_" -ForegroundColor DarkYellow }
            } elseif (-not $typecheckOk) {
                $buildDetail = "pnpm run typecheck 失败（日志：$typecheckLog）"
                Write-Host '  ---- pnpm typecheck 末尾 ----' -ForegroundColor DarkYellow
                Get-Content -LiteralPath $typecheckLog -Tail 15 -ErrorAction SilentlyContinue |
                    ForEach-Object { Write-Host "  $_" -ForegroundColor DarkYellow }
            }
        }
    }

    $buildOk = ($mvnOk -and $installOk -and $typecheckOk)
    if ($buildOk) {
        $buildDetail = ("mvn: {0}；pnpm install --frozen-lockfile: exit 0；pnpm typecheck: exit 0" -f
            $(if ($mvnLine) { $mvnLine } else { 'BUILD SUCCESS' }))
    }
} finally {
    Start-Sleep -Milliseconds 300
    Remove-Item -LiteralPath $tempRoot -Recurse -Force -ErrorAction SilentlyContinue
}
Write-Check 5 '可构建（副本上跑 mvn package + pnpm typecheck）' $buildOk $buildDetail
}

# ---------------------------------------------------------------- 6. 商业版模块未泄漏
$licenseHits = @(Get-ChildItem -LiteralPath $targetPath -Recurse -Force -ErrorAction SilentlyContinue | Where-Object {
    $_.FullName.Substring($targetPath.Length).TrimStart('\', '/') -match '^platform[\\/]backend[\\/]orgauth-license([\\/]|$)'
})
Write-Check 6 '商业版模块未泄漏（orgauth-license）' ($licenseHits.Count -eq 0) ("命中数：" + $licenseHits.Count)

# ---------------------------------------------------------------- 7. 无占位内容 / 弱凭据
$weakPattern = ('12' + '3123') + '|changeme|password123'
$weakRegex = [regex]$weakPattern
$contactPattern = 'contact@orgauth' + '\.dev|<邮箱>|your-email'
$contactRegex = [regex]$contactPattern
$unfinishedRegex = [regex]'待替换|占位|TODO:|FIXME:'
$rootGovernance = @('LICENSE', 'NOTICE', 'TRADEMARK.md', 'CONTRIBUTING.md', 'SECURITY.md',
    'OPEN_CORE.md', 'COMMERCIAL.md', 'README.md')
$placeholderAllowed = @{
    'platform/scripts/release/verify-public.ps1' = '自检脚本自身的检测模式'
    'platform/scripts/release/verify-public.sh'  = '自检脚本自身的检测模式'
    'platform/scripts/preflight-public.sh'       = '安全预检脚本自身的检测模式'
}
$placeholderHits = @()
foreach ($file in $allFiles) {
    $rel = $file.FullName.Substring($targetPath.Length).TrimStart('\', '/') -replace '\\', '/'
    if ($placeholderAllowed.ContainsKey($rel)) { continue }
    try { $text = [System.IO.File]::ReadAllText($file.FullName, [System.Text.Encoding]::UTF8) } catch { continue }
    $checks = @(
        @{ Group = 'A 弱凭据'; Regex = $weakRegex },
        @{ Group = 'B 占位联系'; Regex = $contactRegex }
    )
    if ($rootGovernance -contains $rel -or $rel.StartsWith('platform/docs/01-对外/', [StringComparison]::Ordinal)) {
        $checks += @{ Group = 'C 未完成标记'; Regex = $unfinishedRegex }
    }
    $lineNo = 0
    foreach ($line in ($text -split "`r?`n")) {
        $lineNo++
        foreach ($check in $checks) {
            if ($check.Regex.IsMatch($line)) {
                $placeholderHits += [pscustomobject]@{
                    Group = $check.Group; Rel = $rel; Line = $lineNo; Text = $line.Trim()
                }
            }
        }
    }
}
$placeholderDetail = "命中数：$($placeholderHits.Count)"
if ($placeholderHits.Count -gt 0) {
    $placeholderDetail += "；" + (($placeholderHits | Group-Object Group |
        ForEach-Object { "$($_.Name)=$($_.Count)" }) -join '，')
}
Write-Check 7 '无占位内容（弱凭据/占位联系/对外未完成标记）' ($placeholderHits.Count -eq 0) $placeholderDetail
foreach ($hit in ($placeholderHits | Select-Object -First 12)) {
    Write-Host ("       - [{0}] {1}:{2}  {3}" -f $hit.Group, $hit.Rel, $hit.Line, $hit.Text) -ForegroundColor DarkYellow
}

# ---------------------------------------------------------------- 结果
Write-Host ''
if ($failures.Count -eq 0) {
    if ($SkipBuild) {
        Write-Host '结果：6/7 通过，1 项跳过（--skip-build）' -ForegroundColor Yellow
    } else {
        Write-Host '结果：7/7 PASS' -ForegroundColor Green
    }
    exit 0
}
Write-Host ("结果：{0}/7 项失败：{1}" -f $failures.Count, ($failures -join '；')) -ForegroundColor Red
exit 1
