# =============================================================================
# OrgAuth· 一键建库（Windows / PowerShell 5.1 兼容）
#
# 为什么有这个脚本：
#   1) 直接跑 8 个 .sql 需要先设 PGCLIENTENCODING=UTF8，否则 psql 会用 GBK 解析
#      UTF-8 文件里的中文注释，报 "编码GBK的字符0x80在编码UTF8没有相对应值"。
#   2) PowerShell 5.1 的控制台输出编码不是 UTF-8，中文会乱码。
#   3) psql 默认分页器会截断结果（出现 -- More --），验收时看不全。
#   本脚本把这三件事一次做掉。
#
# 用法（在 platform 目录下）：
#   .\sql\build-db.ps1 -Password $env:ORGAUTH_PG_PASSWORD
#   .\sql\build-db.ps1 -Password $env:ORGAUTH_PG_PASSWORD -PsqlPath 'D:\SoftWare\install\PostGreSQL13\bin\psql.exe'
#
# 前置：
#   库与迁移账号已创建（用 postgres 执行一次）：
#     CREATE ROLE orgauth_migrator LOGIN PASSWORD '<口令>' CREATEROLE CREATEDB;
#     CREATE DATABASE orgauth OWNER orgauth_migrator;
# =============================================================================
[CmdletBinding()]
param(
    [string]$DbHost = 'localhost',
    [int]$DbPort = 5432,
    [string]$DbName = 'orgauth',
    [string]$DbUser = 'orgauth_migrator',
    [Parameter(Mandatory = $true)][string]$Password,
    [string]$PsqlPath = 'psql'
)

$ErrorActionPreference = 'Stop'

# --- 编码：让 psql 按 UTF-8 解析输入文件，并让控制台正确显示中文 ---
$env:PGCLIENTENCODING = 'UTF8'
$env:PGPASSWORD = $Password
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

# --- 脚本位置：无论从哪个目录调用，都以本文件所在目录为基准 ---
$sqlRoot = $PSScriptRoot
$files = @(
    'V1__bootstrap.sql',
    'V2__core.sql',
    'V3__org.sql',
    'V4__assign.sql',
    'V5__authz.sql',
    'V6__integration.sql',
    'V7__rls.sql',
    'V8__seed.sql',
    'V9__guards.sql'
)

$common = @('-h', $DbHost, '-p', $DbPort, '-U', $DbUser, '-d', $DbName, '-v', 'ON_ERROR_STOP=1', '-P', 'pager=off')

Write-Host ''
Write-Host '============================================================' -ForegroundColor Cyan
Write-Host ' OrgAuth · 建库与验收' -ForegroundColor Cyan
Write-Host " 目标：$DbUser@$DbHost`:$DbPort/$DbName" -ForegroundColor DarkGray
Write-Host " psql：$PsqlPath" -ForegroundColor DarkGray
Write-Host '============================================================' -ForegroundColor Cyan

# --- 0. 连通性自检：先确认 psql 与账号可用，再逐个建表，避免跑到一半才发现连不上 ---
& $PsqlPath @common -c 'select 1' | Out-Null
if ($LASTEXITCODE -ne 0) {
    Write-Host ''
    Write-Host ' [FAIL] 无法连接数据库或用例账号无效。请检查：' -ForegroundColor Red
    Write-Host '   1) psql 路径是否正确（-PsqlPath）' -ForegroundColor Red
    Write-Host '   2) 库 orgauth 与角色 orgauth_migrator 是否已创建' -ForegroundColor Red
    Write-Host '   3) 口令是否正确' -ForegroundColor Red
    exit 1
}

# --- 1. 顺序执行 V1..V8 ---
$i = 0
foreach ($f in $files) {
    $i++
    $path = Join-Path $sqlRoot $f
    if (-not (Test-Path -LiteralPath $path)) {
        Write-Host "`n [FAIL] 缺少脚本：$path" -ForegroundColor Red
        exit 2
    }
    Write-Host ''
    Write-Host ("[{0}/{1}] {2}" -f $i, $files.Count, $f) -ForegroundColor Green
    & $PsqlPath @common -f $path
    if ($LASTEXITCODE -ne 0) {
        Write-Host ''
        Write-Host '============================================================' -ForegroundColor Red
        Write-Host " [FAIL] 执行失败，已停止（exit=$LASTEXITCODE）" -ForegroundColor Red
        Write-Host " 失败文件：$path" -ForegroundColor Red
        Write-Host ' 脚本幂等，修复后可整段重跑。' -ForegroundColor Red
        Write-Host '============================================================' -ForegroundColor Red
        exit $LASTEXITCODE
    }
}

# --- 2. 验收：18 项结构检查 ---
Write-Host ''
Write-Host '------------------------------------------------------------' -ForegroundColor Cyan
Write-Host ' 验收：checks/verify.sql' -ForegroundColor Cyan
Write-Host '------------------------------------------------------------' -ForegroundColor Cyan
& $PsqlPath @common -f (Join-Path $sqlRoot 'checks/verify.sql')
$verifyExit = $LASTEXITCODE

# --- 3. 逻辑外键孤儿检查（必须 0 行）---
Write-Host ''
Write-Host '------------------------------------------------------------' -ForegroundColor Cyan
Write-Host ' 检查：checks/orphan_check.sql（期望 0 行）' -ForegroundColor Cyan
Write-Host '------------------------------------------------------------' -ForegroundColor Cyan
& $PsqlPath @common -f (Join-Path $sqlRoot 'checks/orphan_check.sql')
$orphanExit = $LASTEXITCODE

Write-Host ''
if ($verifyExit -eq 0 -and $orphanExit -eq 0) {
    Write-Host ' 建库完成。请人工确认上面 18 项是否全部 PASS（FAIL 会标红）。' -ForegroundColor Green
    exit 0
}
Write-Host ' 验收脚本执行异常，请检查上面的输出。' -ForegroundColor Red
exit 1
