<#
.SYNOPSIS
    前端默认组织视图硬编码门禁

.DESCRIPTION
    背景（2026-11 演示必翻车）：
      组织架构页曾把默认视图写死成 FUNCTIONAL，而演示租户只有 ADMIN 视图，
      于是页面一加载就请求 /api/v1/org-tree?view_code=FUNCTIONAL → 400，
      最后被 UI 呈现成“网络异常，加载失败”。

    修复后的规则：默认视图只能来自契约 §1 `GET /api/v1/auth/me` 的 views；
    前端源码不得再把 FUNCTIONAL / VIRTUAL 写成默认值。

    本脚本扫描 frontend/src 下的 *.ts / *.vue（排除 api/mock 夹具），命中以下
    “默认值”形态即失败，并打印 文件:行号：
      1) 赋值默认值          = 'FUNCTIONAL' / = "VIRTUAL"
      2) 视图字段默认值      view_code / viewCode / default_view_code / defaultValue: 'FUNCTIONAL'
      3) 模板属性            <OrgTree view-code="FUNCTIONAL">

    允许（不误报）：
      · 类型定义（ViewCode = 'ADMIN' | 'FUNCTIONAL' | 'VIRTUAL'）
      · 常量映射表的键（VIEW_CODE_LABEL.FUNCTIONAL = '管理架构'）
      · 普通比较、展示、mock 数据

    退出码：0 通过；1 命中硬编码；2 路径缺失等脚本自身错误。

.EXAMPLE
    ./check-hardcoded-view-default.ps1
    ./check-hardcoded-view-default.ps1 -FrontendRoot ..\frontend
#>
#Requires -Version 5.1
[CmdletBinding()]
param(
    [string]$FrontendRoot = ''
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($FrontendRoot)) {
    $FrontendRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\frontend'))
} else {
    $FrontendRoot = [System.IO.Path]::GetFullPath($FrontendRoot)
}
$srcDir = Join-Path $FrontendRoot 'src'
if (-not (Test-Path -LiteralPath $srcDir)) {
    Write-Host "  [FAIL] 找不到前端源码目录：$srcDir" -ForegroundColor Red
    exit 2
}

# 只匹配“把 FUNCTIONAL/VIRTUAL 当默认值”的形态；类型定义与常量映射表天然不命中。
$rules = @(
    @{
        Name    = '赋值默认值'
        Pattern = '(?<![A-Za-z0-9_=!<>+\-*/%&|^~])\s*=\s*[''"](?:FUNCTIONAL|VIRTUAL)[''"]'
    },
    @{
        Name    = '视图字段默认值'
        Pattern = '(?i)(?:view_?code|default_?view_?code|defaultValue)\s*[:=]\s*[''"](?:FUNCTIONAL|VIRTUAL)[''"]'
    },
    @{
        Name    = '模板 view-code 属性'
        Pattern = '(?i)view-code\s*=\s*[''"](?:FUNCTIONAL|VIRTUAL)[''"]'
    }
)

$files = Get-ChildItem -LiteralPath $srcDir -Recurse -File -Include '*.ts', '*.vue' |
    Where-Object { $_.FullName -notmatch '[\\/]api[\\/]mock[\\/]' }

if ($files.Count -eq 0) {
    Write-Host "  [FAIL] $srcDir 下没有找到 .ts/.vue 文件" -ForegroundColor Red
    exit 2
}

$hits = New-Object System.Collections.Generic.List[object]

foreach ($file in $files) {
    $lines = [System.IO.File]::ReadAllLines($file.FullName, [System.Text.Encoding]::UTF8)
    $inBlockComment = $false

    for ($i = 0; $i -lt $lines.Length; $i++) {
        $line = $lines[$i]
        $lineNo = $i + 1

        # 去掉注释，避免“示范错误写法”的注释被当成真实代码
        if ($inBlockComment) {
            $end = $line.IndexOf('*/')
            if ($end -ge 0) {
                $line = $line.Substring($end + 2)
                $inBlockComment = $false
            } else {
                continue
            }
        }
        $blockStart = $line.IndexOf('/*')
        if ($blockStart -ge 0) {
            $line = $line.Substring(0, $blockStart)
            if ($line.IndexOf('*/') -lt 0) { $inBlockComment = $true }
        }
        $line = [regex]::Replace($line, '//.*$', '')

        foreach ($rule in $rules) {
            if ($line -match $rule.Pattern) {
                $relative = $file.FullName.Substring($FrontendRoot.Length).TrimStart('\', '/')
                $hits.Add([pscustomobject]@{
                    File    = ($relative -replace '\\', '/')
                    Line    = $lineNo
                    Rule    = $rule.Name
                    Content = $lines[$i].Trim()
                })
                break
            }
        }
    }
}

if ($hits.Count -gt 0) {
    Write-Host ''
    Write-Host ("  [FAIL] 前端默认组织视图硬编码 {0} 处：" -f $hits.Count) -ForegroundColor Red
    foreach ($hit in $hits) {
        Write-Host ("    {0}:{1}  [{2}]  {3}" -f $hit.File, $hit.Line, $hit.Rule, $hit.Content) -ForegroundColor Red
    }
    Write-Host ''
    Write-Host '  默认视图必须来自 GET /api/v1/auth/me 的 views（见 stores/orgTree.ts ensureView），' -ForegroundColor Yellow
    Write-Host '  不允许再写死 FUNCTIONAL / VIRTUAL。类型定义与 VIEW_CODE_LABEL 常量表不在扫描范围。' -ForegroundColor Yellow
    exit 1
}

Write-Host ("  [PASS] 前端默认视图硬编码 0 命中（扫描 {0} 个文件）" -f $files.Count) -ForegroundColor Green
exit 0
