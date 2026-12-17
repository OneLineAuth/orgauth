<#
.SYNOPSIS
    全仓检查所有 .ps1 是否为 UTF-8 with BOM（EF BB BF）。

.DESCRIPTION
    为什么需要它：PowerShell 5.1 解析无 BOM 的中文脚本时按 ANSI 解码，
    报的错是"字符串缺少终止符"之类的**语法错**，看起来像脚本写坏了，其实是编码问题。
    这个坑在本仓已经踩过四次（run-all.ps1、asof-acceptance.ps1、commit-guard.ps1、
    以及本脚本自身在写出来时），每次都表现为"改完看起来对、一跑就崩"。
    这类问题应该由工具拦，不该靠人记。

    与 pre-commit 第 4 条的关系：
      - pre-commit 只查**本次暂存**的 .ps1（快，防止带病提交）；
      - 本脚本扫**全仓**（CI / 手工巡检用），两者规则一致。

    排除目录：node_modules、.git、target、build、dist（第三方或构建产物，不归本仓管）。

.PARAMETER Root
    扫描根目录，默认 `platform/`（"全仓"指本仓的 platform 目录；
    `_tmp/`、`release/`、`.acl-*` 属于临时/归档产物，不在本脚本职责内）。

.EXAMPLE
    pwsh platform/scripts/check-ps1-bom.ps1
    # 退出码 0 = 全部合规；非 0 = 有缺失（并打印清单）
#>
[CmdletBinding()]
param(
    [string]$Root
)

$ErrorActionPreference = 'Stop'

if (-not $Root) {
    # 本脚本位于 platform/scripts/ → 上一级即 platform/
    $Root = Split-Path -Parent $PSScriptRoot
}
if (-not (Test-Path $Root)) {
    Write-Host "[ps1-bom] 根目录不存在：$Root" -ForegroundColor Red
    exit 2
}

$excluded = @('node_modules', '.git', 'target', 'build', 'dist', '.m2repo')

$all = Get-ChildItem -Path $Root -Recurse -Filter *.ps1 -File -ErrorAction SilentlyContinue |
    Where-Object {
        $segments = $_.FullName.Substring($Root.Length).Split([IO.Path]::DirectorySeparatorChar)
        -not ($segments | Where-Object { $excluded -contains $_ })
    }

$missing = New-Object System.Collections.Generic.List[string]
foreach ($file in $all) {
    # 只读前 3 字节，避免把大文件整个读进内存
    $bytes = [byte[]]::new(3)
    $fs = [IO.File]::OpenRead($file.FullName)
    try {
        $read = $fs.Read($bytes, 0, 3)
    } finally {
        $fs.Dispose()
    }
    $hasBom = ($read -eq 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF)
    if (-not $hasBom) {
        $missing.Add($file.FullName)
    }
}

Write-Host ("[ps1-bom] 扫描 {0} 个 .ps1（已排除：{1}）" -f $all.Count, ($excluded -join ', '))

if ($missing.Count -eq 0) {
    Write-Host '[ps1-bom] 通过：全部为 UTF-8 with BOM' -ForegroundColor Green
    exit 0
}

Write-Host ("[ps1-bom] 失败：{0} 个文件缺 UTF-8 BOM（前 3 字节须为 EF BB BF）" -f $missing.Count) -ForegroundColor Red
foreach ($path in $missing) {
    Write-Host ("  - {0}" -f $path.Substring($Root.Length).TrimStart('\', '/')) -ForegroundColor DarkGray
}
Write-Host '  修复：用 UTF8Encoding($true) 重写该文件（例如 [IO.File]::WriteAllText($p, $text, (New-Object Text.UTF8Encoding($true)))）' -ForegroundColor DarkGray
exit 1
