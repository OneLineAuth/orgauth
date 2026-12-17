#Requires -Version 5.1
<#
.SYNOPSIS
    OrgAuth · 安装 / 卸载“演示环境夜间自动重置”计划任务（Windows schtasks）。

.DESCRIPTION
    注册每天 03:00 执行：
      powershell -NoProfile -ExecutionPolicy Bypass -File demo-reset.ps1 -Confirm
    任务名：OrgAuth-DemoReset（默认）
    时间可用 -Time 修改（24 小时制 HH:mm）。

    重要：计划任务不会继承你当前终端里的临时环境变量。
    安装前请把数据库口令写到“用户环境变量”，任务运行时才能读到：
      setx ORGAUTH_PG_PASSWORD "******"
    （写用户级即可；任务以当前用户身份运行。演示机需保持该用户已登录。）

.EXAMPLE
    pwsh -File platform/scripts/install-demo-reset-task.ps1
    pwsh -File platform/scripts/install-demo-reset-task.ps1 -Time 02:30
    pwsh -File platform/scripts/install-demo-reset-task.ps1 -Uninstall
#>
[CmdletBinding()]
param(
    [string]$Time = '03:00',
    [string]$TaskName = 'OrgAuth-DemoReset',
    [string]$ResetScript = '',
    [switch]$Uninstall,
    [switch]$RunNow,
    [switch]$DryRun
)

$ErrorActionPreference = 'Continue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$ScriptDir = $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($ResetScript)) {
    $ResetScript = Join-Path $ScriptDir 'demo-reset.ps1'
}

function Say([string]$m) { Write-Host "`n==> $m" -ForegroundColor Cyan }
function Ok([string]$m) { Write-Host "  [OK]   $m" -ForegroundColor Green }
function Info([string]$m) { Write-Host "  [INFO] $m" -ForegroundColor DarkGray }
function Die([string]$m) { Write-Host "  [FAIL] $m" -ForegroundColor Red; exit 1 }

if ($TaskName -notmatch '^[A-Za-z0-9_\-]+$') { Die "任务名含非法字符：$TaskName" }

Say '计划任务'
if ($Uninstall) {
    $existing = & schtasks.exe /Query /TN $TaskName 2>$null
    if ($LASTEXITCODE -ne 0) {
        Ok "任务不存在，无需卸载：$TaskName"
        exit 0
    }
    if ($DryRun) {
        Info ("将执行：schtasks /Delete /TN `"{0}`" /F" -f $TaskName)
        exit 0
    }
    & schtasks.exe /Delete /TN $TaskName /F | Out-Null
    if ($LASTEXITCODE -ne 0) { Die "卸载失败：$TaskName" }
    Ok "已卸载：$TaskName"
    exit 0
}

if ($Time -notmatch '^([01]\d|2[0-3]):[0-5]\d$') { Die "时间格式必须是 HH:mm（00:00–23:59），当前：$Time" }
if (-not (Test-Path -LiteralPath $ResetScript)) { Die "找不到 demo-reset.ps1：$ResetScript" }
$ResetScript = (Resolve-Path -LiteralPath $ResetScript).Path

$shellExe = Join-Path $PSHOME $(if ($PSVersionTable.PSEdition -eq 'Core') { 'pwsh.exe' } else { 'powershell.exe' })
if (-not (Test-Path -LiteralPath $shellExe)) { $shellExe = 'powershell.exe' }

$action = ('"{0}" -NoProfile -ExecutionPolicy Bypass -File "{1}" -Confirm' -f $shellExe, $ResetScript)
$createArgs = @('/Create', '/TN', $TaskName, '/SC', 'DAILY', '/ST', $Time, '/TR', $action, '/F')

Write-Host ''
Write-Host '============================================================' -ForegroundColor Cyan
Write-Host ' OrgAuth · 演示环境夜间重置计划任务' -ForegroundColor Cyan
Write-Host (" 任务名：{0}" -f $TaskName) -ForegroundColor Cyan
Write-Host (" 时间  ：每天 {0}" -f $Time) -ForegroundColor Cyan
Write-Host (" 动作  ：{0}" -f $action) -ForegroundColor DarkGray
Write-Host ' 注意  ：本环境为演示环境；任务只在演示库白名单（orgauth*）生效' -ForegroundColor Yellow
Write-Host '============================================================' -ForegroundColor Cyan

if ($DryRun) {
    Info 'DryRun：不实际注册。命令如下：'
    Write-Host ('  schtasks.exe ' + ($createArgs -join ' ')) -ForegroundColor DarkGray
    exit 0
}

if ([string]::IsNullOrWhiteSpace($env:ORGAUTH_PG_PASSWORD) -and [string]::IsNullOrWhiteSpace($env:PGPASSWORD)) {
    Write-Host ''
    Write-Host '  [WARN] 当前会话没有 ORGAUTH_PG_PASSWORD / PGPASSWORD。' -ForegroundColor Yellow
    Write-Host '         计划任务运行时需要有口令，请先执行（用户级，一次即可）：' -ForegroundColor Yellow
    Write-Host '           setx ORGAUTH_PG_PASSWORD "******"' -ForegroundColor Yellow
    Write-Host '         否则 03:00 的重置会因“未提供数据库口令”失败。' -ForegroundColor Yellow
}

& schtasks.exe @createArgs | Out-Null
if ($LASTEXITCODE -ne 0) { Die "注册失败（exit=$LASTEXITCODE）。请以管理员身份运行，或检查任务名是否已存在" }
Ok "已注册：$TaskName（每天 $Time）"

$query = & schtasks.exe /Query /TN $TaskName /V /FO LIST 2>$null
if ($LASTEXITCODE -eq 0) {
    Write-Host ''
    ($query | Select-String -Pattern '任务名|TaskName|下次运行时间|Next Run Time|状态|Status|要运行的任务|Task To Run' |
        ForEach-Object { "  " + $_.Line.Trim() })
}

if ($RunNow) {
    Say '立即触发一次'
    & schtasks.exe /Run /TN $TaskName | Out-Null
    if ($LASTEXITCODE -ne 0) { Die "触发失败：$TaskName" }
    Ok "已触发：$TaskName（结果看 platform/.demo/reset.log）"
}

Write-Host ''
Write-Host ' 完成。常用命令：' -ForegroundColor Green
Write-Host ("   查看：schtasks /Query /TN {0} /V /FO LIST" -f $TaskName)
Write-Host ("   卸载：pwsh -File platform/scripts/install-demo-reset-task.ps1 -TaskName {0} -Uninstall" -f $TaskName)
Write-Host ("   改时间：pwsh -File platform/scripts/install-demo-reset-task.ps1 -Time 02:30")
exit 0
