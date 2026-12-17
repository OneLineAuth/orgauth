<#
.SYNOPSIS
    commit-guard（.githooks/pre-commit）的自测：两个反例必须出现，一个正例必须通过。

.DESCRIPTION
    为什么需要它：规则 4（暂存 .ps1 必须有 BOM）第一版把"删除 .ps1"也拦了下来
    ——删除后文件不在工作区，od 读不到前 3 字节，被误判为"缺 BOM"。
    这类"规则太宽把正常操作挡住"的问题不会让构建变红，只会让人绕开钩子，
    所以必须有一条自测把两个方向都钉住：

      反例 1：暂存一个 .ps1 的删除      → 钩子必须 exit=0（不能拦）
      反例 2：暂存一个无 BOM 的新 .ps1  → 钩子必须 exit=1（必须拦）
      正例  ：暂存带 BOM 的新 .ps1      → 钩子必须 exit=0

    实现方式（关键）：用 GIT_INDEX_FILE 指向一个临时索引，从 HEAD 灌入同样的树，
    在临时索引上做 add/rm，再跑钩子。**整个过程不碰真实暂存区**，
    因此可以随时跑，不会把你的工作现场弄乱。

    前置条件：工作区相对 HEAD 必须是干净的（否则钩子规则 1 会先报"未暂存改动"，
    测出来的就不是规则 4 了）。不干净时本脚本直接跳过并返回 0，并打印原因。

.EXAMPLE
    pwsh platform/scripts/test-commit-guard.ps1
#>
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot          # platform/scripts → platform
$repoRoot = Split-Path -Parent $repoRoot              # platform → 仓根
$hook = Join-Path $repoRoot '.githooks/pre-commit'

if (-not (Test-Path $hook)) {
    Write-Host "[guard-selftest] 找不到钩子：$hook" -ForegroundColor Red
    exit 2
}

function Invoke-Git {
    param([string[]]$GitArgs)
    # git 会把 "LF will be replaced by CRLF" 这类提示写到 stderr；
    # 在 $ErrorActionPreference='Stop' 下捕获 2>&1 会被当成终止性错误。
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & git -C $repoRoot @GitArgs 2>&1 | Out-String
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
    return @{ Code = $code; Output = $out }
}

# ---- 定位 sh（钩子是 sh 脚本，git 在 Windows 上用 Git for Windows 的 sh 执行）----
# 不能假设 sh 在 PATH 上（本机就没有），否则会"命令找不到"却看起来像自测通过——
# 一个跑不起来的自测比没有自测更危险，所以找不到就显式失败（exit 2）。
function Resolve-Sh {
    $candidates = @()
    $cmd = Get-Command sh -ErrorAction SilentlyContinue
    if ($cmd) { $candidates += $cmd.Source }
    $gitCmd = Get-Command git -ErrorAction SilentlyContinue
    if ($gitCmd) {
        $gitExe = $gitCmd.Source
        $gitRoot = Split-Path -Parent (Split-Path -Parent $gitExe)   # .../Git/cmd/git.exe → .../Git
        $candidates += (Join-Path $gitRoot 'bin\sh.exe')
        $candidates += (Join-Path $gitRoot 'usr\bin\sh.exe')
    }
    if ($env:ProgramFiles) { $candidates += (Join-Path $env:ProgramFiles 'Git\bin\sh.exe') }
    foreach ($c in $candidates) {
        if ($c -and (Test-Path $c)) { return $c }
    }
    return $null
}

$sh = Resolve-Sh
if (-not $sh) {
    Write-Host '[guard-selftest] 找不到 sh（Git for Windows 自带）；无法驱动钩子，判定失败。' -ForegroundColor Red
    Write-Host '  修复：确认 git 可用，或把 Git 的 bin 目录加入 PATH。' -ForegroundColor DarkGray
    exit 2
}

function Get-HeadFiles {
    $r = Invoke-Git @('ls-tree', '-r', '--name-only', 'HEAD')
    if ($r.Code -ne 0) { return @() }
    return ($r.Output -split "`r?`n" | Where-Object { $_ -ne '' })
}

# ---- 前置：工作区必须干净（否则测的是规则 1）-------------------------------
# 退出码约定：0=通过 1=断言失败 2=无法执行（环境/前置缺） 3=跳过（未验证）
# 跳过**不能**算通过：CI 里一旦有人把工作区弄脏，静默 exit 0 会让自测形同不存在。
$dirty = Invoke-Git @('status', '--porcelain')
if ($dirty.Code -ne 0) {
    Write-Host '[guard-selftest] ERROR：git status 执行失败，无法判断前置条件' -ForegroundColor Red
    Write-Host $dirty.Output.Trim() -ForegroundColor DarkGray
    exit 2
}
if ($dirty.Output.Trim()) {
    Write-Host '[guard-selftest] SKIPPED：工作区不干净，未执行任何断言（**不算通过**）' -ForegroundColor Yellow
    Write-Host '  原因：本脚本用临时索引隔离，但钩子规则 1 读的是真实工作区；' -ForegroundColor DarkGray
    Write-Host '        脏树上跑出来的结果测的是"规则 1"，不是"规则 4"，没有代表性。' -ForegroundColor DarkGray
    Write-Host '  当前未提交/未跟踪的改动：' -ForegroundColor DarkGray
    ($dirty.Output.Trim() -split "`r?`n") | Select-Object -First 15 | ForEach-Object {
        Write-Host "    $_" -ForegroundColor DarkGray
    }
    Write-Host '  处理：先提交，或 git stash -u 后再跑，然后 git stash pop。' -ForegroundColor DarkGray
    exit 3
}

$headFiles = Get-HeadFiles
# 挑一个已入库的 .ps1 作为"删除"用例（优先 run-all.ps1：它的 BOM 是硬要求）
$victim = $headFiles | Where-Object { $_ -match '\.ps1$' } | Select-Object -First 1
if (-not $victim) {
    Write-Host '[guard-selftest] SKIPPED：HEAD 里没有 .ps1，无法构造删除用例（**不算通过**）' -ForegroundColor Yellow
    exit 3
}

$tmpIndex = [IO.Path]::GetTempFileName()
Remove-Item $tmpIndex -Force
$env:GIT_INDEX_FILE = $tmpIndex

$failures = New-Object System.Collections.Generic.List[string]
$results = New-Object System.Collections.Generic.List[string]

function Invoke-Hook {
    $env:GIT_INDEX_FILE = $tmpIndex
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & $sh $hook 2>&1 | Out-String
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
    return @{ Code = $code; Output = $out }
}

function Reset-Index {
    $env:GIT_INDEX_FILE = $tmpIndex
    & git -C $repoRoot read-tree HEAD | Out-Null
}

try {
    # 索引从 HEAD 灌入（等价"干净工作区"的暂存状态）
    Reset-Index

    # ---- 反例 1：删除一个 .ps1，钩子必须放行 -------------------------------
    $env:GIT_INDEX_FILE = $tmpIndex
    & git -C $repoRoot rm --cached -q -- $victim | Out-Null
    $r = Invoke-Hook
    if ($r.Code -eq 0) {
        $results.Add("PASS  删除 .ps1 被放行（$victim）")
    } else {
        $failures.Add("删除 .ps1 被误拦（exit=$($r.Code)）：$victim")
        $results.Add("FAIL  删除 .ps1 被误拦 —— 规则 4 又变宽了")
        $results.Add($r.Output.Trim())
    }

    # ---- 反例 2：新增无 BOM 的 .ps1，钩子必须拦下 --------------------------
    Reset-Index
    $noBomName = 'platform/scripts/_guard-selftest-no-bom.ps1'
    $noBomPath = Join-Path $repoRoot $noBomName
    [IO.File]::WriteAllText($noBomPath, "# no bom`n", (New-Object Text.UTF8Encoding($false)))
    try {
        $env:GIT_INDEX_FILE = $tmpIndex
        & git -C $repoRoot add -f -- $noBomName | Out-Null
        $r = Invoke-Hook
        if ($r.Code -ne 0 -and $r.Output -match 'BOM') {
            $results.Add('PASS  无 BOM 的新 .ps1 被拦下')
        } else {
            $failures.Add("无 BOM 的新 .ps1 未被拦下（exit=$($r.Code)）")
            $results.Add('FAIL  无 BOM 的新 .ps1 未被拦下 —— 规则 4 失效了')
            $results.Add($r.Output.Trim())
        }
    } finally {
        if (Test-Path $noBomPath) { Remove-Item $noBomPath -Force }
    }

    # ---- 正例：带 BOM 的新 .ps1，钩子必须放行 ------------------------------
    Reset-Index
    $bomName = 'platform/scripts/_guard-selftest-bom.ps1'
    $bomPath = Join-Path $repoRoot $bomName
    [IO.File]::WriteAllText($bomPath, "# bom`n", (New-Object Text.UTF8Encoding($true)))
    try {
        $env:GIT_INDEX_FILE = $tmpIndex
        & git -C $repoRoot add -f -- $bomName | Out-Null
        $r = Invoke-Hook
        if ($r.Code -eq 0) {
            $results.Add('PASS  带 BOM 的新 .ps1 被放行')
        } else {
            $failures.Add("带 BOM 的新 .ps1 被误拦（exit=$($r.Code)）")
            $results.Add('FAIL  带 BOM 的新 .ps1 被误拦')
            $results.Add($r.Output.Trim())
        }
    } finally {
        if (Test-Path $bomPath) { Remove-Item $bomPath -Force }
    }

    # ---- 反例 3 / 正例 2：契约+代码混提（ALLOW_MIXED 显式豁免）----------------
    Reset-Index
    $mixedContract = 'platform/docs/契约/_guard-selftest-mixed.md'
    $mixedCode = 'platform/backend/_guard-selftest-mixed.java'
    $mixedContractPath = Join-Path $repoRoot $mixedContract
    $mixedCodePath = Join-Path $repoRoot $mixedCode
    [IO.File]::WriteAllText($mixedContractPath, "# mixed`n", (New-Object Text.UTF8Encoding($false)))
    [IO.File]::WriteAllText($mixedCodePath, "class Mixed {`n}`n", (New-Object Text.UTF8Encoding($false)))
    try {
        $env:GIT_INDEX_FILE = $tmpIndex
        & git -C $repoRoot add -f -- $mixedContract $mixedCode | Out-Null

        # 不豁免：必须拦下
        $r = Invoke-Hook
        if ($r.Code -ne 0 -and $r.Output -match '契约类改动与代码') {
            $results.Add('PASS  契约+代码混提被拦下')
        } else {
            $failures.Add("契约+代码混提未被拦下（exit=$($r.Code)）")
            $results.Add('FAIL  契约+代码混提未被拦下 —— 规则 2 失效了')
            $results.Add($r.Output.Trim())
        }

        # 显式豁免 + 原因：必须放行
        $env:ALLOW_MIXED = '1'
        $env:ALLOW_MIXED_REASON = 'guard-selftest: 同一不变量'
        $r = Invoke-Hook
        if ($r.Code -eq 0 -and $r.Output -match 'ALLOW_MIXED') {
            $results.Add('PASS  ALLOW_MIXED=1 且带原因时放行')
        } else {
            $failures.Add("ALLOW_MIXED 豁免未生效（exit=$($r.Code)）")
            $results.Add('FAIL  ALLOW_MIXED 豁免未生效')
            $results.Add($r.Output.Trim())
        }
    } finally {
        Remove-Item Env:\ALLOW_MIXED -ErrorAction SilentlyContinue
        Remove-Item Env:\ALLOW_MIXED_REASON -ErrorAction SilentlyContinue
        if (Test-Path $mixedContractPath) { Remove-Item $mixedContractPath -Force }
        if (Test-Path $mixedCodePath) { Remove-Item $mixedCodePath -Force }
    }
} finally {
    Remove-Item Env:\GIT_INDEX_FILE -ErrorAction SilentlyContinue
    $env:GIT_INDEX_FILE = $null
    if (Test-Path $tmpIndex) { Remove-Item $tmpIndex -Force -ErrorAction SilentlyContinue }
}

Write-Host '[guard-selftest] 结果：'
$results | ForEach-Object { Write-Host "  $_" }

if ($failures.Count -gt 0) {
    Write-Host ("[guard-selftest] 失败 {0} 项" -f $failures.Count) -ForegroundColor Red
    exit 1
}
Write-Host '[guard-selftest] 全部通过' -ForegroundColor Green
exit 0
