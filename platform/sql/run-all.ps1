<#
.SYNOPSIS
    OrgAuth· DDL 一键建库脚本（11/19 基线 v2.7，含 V17–V36）

.DESCRIPTION
    按 V1 → V36 顺序执行 platform/sql 下的全部迁移脚本，任意一步失败立即停止并打印失败文件。
    每成功执行一个 V 文件，立即向 orgauth_core.schema_migration 台账插入一行
    （INSERT ... ON CONFLICT (version) DO NOTHING）——所以**旧库重跑一次本脚本**
    就会自动补齐台账，不需要手工 backfill。
    执行完先做"目录 vs 台账"一致性校验（落后则 exit 3），再跑 checks/verify.sql
    （结构验收）与 checks/orphan_check.sql（逻辑外键孤儿检查，必须为 0）。
    脚本可重复执行：迁移脚本本身幂等（IF NOT EXISTS / ON CONFLICT），Flyway history 表在 public。

.PARAMETER ConnectionString
    libpq 连接串，例如：
    "host=127.0.0.1 port=5432 dbname=orgauth user=orgauth_migrator sslmode=disable"

.PARAMETER Password
    迁移账号口令（仅写入当前进程的 PGPASSWORD 环境变量，不落盘、不打印）

.PARAMETER PsqlPath
    psql 可执行文件路径，默认从 PATH 解析

.PARAMETER SkipLegacyClean
    跳过清理 v1.0 遗留文件（V0__extensions.sql、旧 V2__rls.sql / V3__seed.sql、
    以及 core/org/assign/authz/integration 子目录）。这些文件与新 V2..V6 版本号冲突，
    首次执行务必保留本步骤。

.EXAMPLE
    pwsh ./run-all.ps1 -ConnectionString "host=127.0.0.1 port=5432 dbname=orgauth user=orgauth_migrator" -Password "******"
#>
#Requires -Version 5.1
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$ConnectionString,
    [Parameter(Mandatory = $true)][string]$Password,
    [string]$PsqlPath = 'psql',
    [switch]$SkipLegacyClean,
    [switch]$SkipVerify
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$env:PGPASSWORD = $Password
$env:PGCLIENTENCODING = 'UTF8'

$files = @(
    'V1__bootstrap.sql',
    'V2__core.sql',
    'V3__org.sql',
    'V4__assign.sql',
    'V5__authz.sql',
    'V6__integration.sql',
    'V7__rls.sql',
    'V8__seed.sql',
    'V9__guards.sql',
    'V10__change_materialized.sql',
    'V11__change_no.sql',
    'V12__change_materializing_lease.sql',
    'V13__assignment_migration_mark.sql',
    'V14__change_execution_log.sql',
    'V15__authz_snapshot.sql',
    'V16__authz_org_view_snapshot.sql',
    'V17__import_batch.sql',
    'V18__identity_link.sql',
    'V19__import_batch_types.sql',
    'V20__resource_ownership.sql',
    'V21__explicit_deny.sql',
    'V22__decision_log_caller.sql',
    'V23__scope_dimension.sql',
    'V24__assignment_snapshot_legal_entity.sql',
    'V25__isolation_unit.sql',
    'V26__org_isolation_parent_hint.sql',
    'V27__authorization_collection.sql',
    'V28__authz_watermark_collection.sql',
    'V29__authz_perf_prerequisites.sql',
    'V30__isolation_unit_stat_authz_owned.sql',
    'V31__decision_log_spi_used.sql',
    'V32__role_assignment_time_window.sql',
    'V33__field_access_rule.sql',
    'V34__schema_migration.sql',
    'V35__position_carrier.sql',
    'V36__app_privileges.sql',
    'V37__ai_action_catalog.sql',
    'V38__agent_delegation.sql',
    'V39__tool_registry.sql',
    'V40__approval_ticket.sql',
    'V41__approval_callback.sql',
    'V42__quota.sql',
    'V43__quota_window_check_utc.sql',
    'V44__tool_execution.sql',
    'V45__change_no_backfill.sql'
)

# ---------------------------------------------------------------------------
# 孤儿迁移检查（TS-DDL-2026-000）
#
# 为什么必须查：V17–V21 曾长期不在本清单里，导致"按标准流程新建的环境"缺少
# 导入批次 / 身份映射 / 资源归属 / 显式 DENY 四块表，而 CI 仍然全绿——
# 因为 verify.sql 的期望值还停在 V16 基线（37 表）。绿的，是假绿。
# 规则：目录里每个 V*.sql 都必须出现在上面的清单里，否则直接失败。
# ---------------------------------------------------------------------------
$onDisk = Get-ChildItem -LiteralPath $root -Filter 'V*.sql' -File |
    Select-Object -ExpandProperty Name
$missing = @($onDisk | Where-Object { $files -notcontains $_ } | Sort-Object)
if ($missing.Count -gt 0) {
    Write-Host "`n============================================================" -ForegroundColor Red
    Write-Host " [FAIL] 孤儿迁移：以下脚本存在于目录但不在清单里" -ForegroundColor Red
    $missing | ForEach-Object { Write-Host "   - $_" -ForegroundColor Red }
    Write-Host " 请把它们加入 run-all.ps1 的 `$files，并同步更新 checks/verify.sql 的期望值。" -ForegroundColor Red
    Write-Host '============================================================' -ForegroundColor Red
    exit 3
}
Write-Host ("[check] 迁移清单与目录一致（{0} 个脚本，无孤儿）" -f $onDisk.Count) -ForegroundColor DarkGray

Write-Host '============================================================' -ForegroundColor Cyan
Write-Host ' OrgAuth DDL 基线 v2.7 · 建库开始' -ForegroundColor Cyan
Write-Host " 目标：$ConnectionString" -ForegroundColor DarkGray
Write-Host '============================================================' -ForegroundColor Cyan

# ---------------------------------------------------------------------------
# 0. 清理 v1.0 遗留文件（旧命名与新版本号冲突，必须移除）
# ---------------------------------------------------------------------------
if (-not $SkipLegacyClean) {
    $legacyFiles = @('V0__extensions.sql', 'V2__rls.sql', 'V3__seed.sql')
    $legacyDirs  = @('core', 'org', 'assign', 'authz', 'integration')
    foreach ($f in $legacyFiles) {
        $p = Join-Path $root $f
        if (Test-Path -LiteralPath $p) {
            Remove-Item -LiteralPath $p -Force
            Write-Host "[clean] 已移除遗留文件 $f" -ForegroundColor Yellow
        }
    }
    foreach ($d in $legacyDirs) {
        $p = Join-Path $root $d
        if (Test-Path -LiteralPath $p) {
            Remove-Item -LiteralPath $p -Recurse -Force
            Write-Host "[clean] 已移除遗留目录 $d/" -ForegroundColor Yellow
        }
    }
}

# ---------------------------------------------------------------------------
# 0.5 迁移台账 bootstrap（Flyway 式：history 表必须先于迁移存在）
#
# 为什么不能只靠 V34：V1..V33 执行完就要写台账，而 V34 是最后一个文件。
# 所以这里先建表（与 V34 的定义一致；V34 用 IF NOT EXISTS + DO 块幂等确认/补约束）。
# 表只依赖 orgauth_core schema，不依赖任何业务表，提前创建不影响迁移顺序。
# ---------------------------------------------------------------------------
$ledgerBootstrap = @'
CREATE SCHEMA IF NOT EXISTS orgauth_core;
CREATE TABLE IF NOT EXISTS orgauth_core.schema_migration (
    version    VARCHAR(16)  NOT NULL,
    filename   VARCHAR(128) NOT NULL,
    checksum   CHAR(64)     NULL,
    applied_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    applied_by VARCHAR(64)  NOT NULL DEFAULT current_user,
    CONSTRAINT pk_schema_migration PRIMARY KEY (version)
);
'@
$prevEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
& $PsqlPath -v ON_ERROR_STOP=1 -X -q -d $ConnectionString -c $ledgerBootstrap 2>&1 |
    ForEach-Object { if ("$_".Trim()) { Write-Host "  [ledger] $_" } }
$code = $LASTEXITCODE
$ErrorActionPreference = $prevEap
if ($code -ne 0) {
    Write-Host "[FAIL] 无法创建迁移台账 orgauth_core.schema_migration（exit=$code）" -ForegroundColor Red
    exit $code
}
Write-Host '[check] 迁移台账已就绪（orgauth_core.schema_migration）' -ForegroundColor DarkGray

# ---------------------------------------------------------------------------
# 1. 顺序执行 V1..V36，每成功一个立即登记台账
# ---------------------------------------------------------------------------
$i = 0
foreach ($f in $files) {
    $i++
    $path = Join-Path $root $f
    if (-not (Test-Path -LiteralPath $path)) {
        Write-Host "`n[FAIL] 缺少脚本：$path" -ForegroundColor Red
        exit 2
    }

    Write-Host ("`n[{0}/{1}] {2}" -f $i, $files.Count, $f) -ForegroundColor Green

    # psql 的 NOTICE（例如"模式已存在, 跳过"）走 stderr，而 PowerShell 5.1 在
    # $ErrorActionPreference='Stop' 下会把原生命令的任何 stderr 当成致命错误 ——
    # 结果是在**已有库**上重跑时，被一条无害的"注意:"打断（2026-11-06 实测）。
    # 这里改为：临时放行 stderr、合并输出、只以退出码判定成败。
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & $PsqlPath -v ON_ERROR_STOP=1 -X -q -d $ConnectionString -f $path 2>&1 |
        ForEach-Object { if ("$_".Trim()) { Write-Host "  $_" } }
    $code = $LASTEXITCODE
    $ErrorActionPreference = $prevEap
    if ($code -ne 0) {
        Write-Host "`n============================================================" -ForegroundColor Red
        Write-Host " [FAIL] 执行失败，已停止（exit=$code）" -ForegroundColor Red
        Write-Host " 失败文件：$path" -ForegroundColor Red
        Write-Host " 修复后可从本文件起重跑（脚本幂等）；若表已部分创建，请先核对 checks/verify.sql" -ForegroundColor Red
        Write-Host '============================================================' -ForegroundColor Red
        exit $code
    }

    # --- 登记台账：只有 V 文件执行成功才走到这里 ---
    # 版本号以文件名称为准（V31__xxx.sql → V31）；checksum 为文件内容 sha256。
    # ON CONFLICT DO NOTHING 保证重跑/旧库补登都不会改已有行（首次登记时间为准）。
    if ($f -notmatch '^(V\d+)__.+\.sql$') {
        Write-Host "[FAIL] 无法从文件名解析版本号：$f" -ForegroundColor Red
        exit 2
    }
    $ver = $Matches[1]
    $hash = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant()
    $safeFile = $f -replace "'", "''"
    $ledgerSql = "INSERT INTO orgauth_core.schema_migration (version, filename, checksum, applied_at, applied_by) " +
        "VALUES ('$ver', '$safeFile', '$hash', now(), current_user) " +
        "ON CONFLICT (version) DO NOTHING;"
    $ErrorActionPreference = 'Continue'
    & $PsqlPath -v ON_ERROR_STOP=1 -X -q -d $ConnectionString -c $ledgerSql 2>&1 |
        ForEach-Object { if ("$_".Trim()) { Write-Host "  [ledger] $_" } }
    $code = $LASTEXITCODE
    $ErrorActionPreference = $prevEap
    if ($code -ne 0) {
        Write-Host "`n[FAIL] 迁移已执行但台账写入失败（exit=$code）：$ver" -ForegroundColor Red
        Write-Host " 台账表：orgauth_core.schema_migration；请检查迁移账号是否有 INSERT 权限。" -ForegroundColor Red
        exit $code
    }
    Write-Host "  [ledger] $ver 已登记" -ForegroundColor DarkGray
}

Write-Host "`n[OK] V1..V36 全部执行成功" -ForegroundColor Green

# ---------------------------------------------------------------------------
# 1.5 一致性校验：目录里的 V*.sql 必须全部出现在台账里
#
# 这是"某库落后于迁移清单"的最后一道自检：即使迁移本身幂等、执行没报错，
# 只要目录里有文件而台账里没有对应版本，就说明这个库的台账不完整（落后），
# 必须报错并列出缺失版本。退出码 3 与孤儿迁移检查保持同一语义。
# ---------------------------------------------------------------------------
$expectedVersions = @($files | ForEach-Object {
    if ($_ -match '^(V\d+)__') { $Matches[1] }
})
$ledgerOut = & $PsqlPath -v ON_ERROR_STOP=1 -X -q -t -A -d $ConnectionString `
    -c "SELECT version FROM orgauth_core.schema_migration ORDER BY version;" 2>&1
$ledgerExit = $LASTEXITCODE
if ($ledgerExit -ne 0) {
    Write-Host "[FAIL] 读取迁移台账失败（exit=$ledgerExit）" -ForegroundColor Red
    exit $ledgerExit
}
$appliedVersions = @($ledgerOut | ForEach-Object { "$_".Trim() } | Where-Object { $_ -match '^V\d+$' })
$missingVersions = @($expectedVersions | Where-Object { $appliedVersions -notcontains $_ } |
    Sort-Object { [int]($_ -replace '^V', '') })
$extraVersions = @($appliedVersions | Where-Object { $expectedVersions -notcontains $_ })

if ($missingVersions.Count -gt 0) {
    Write-Host "`n============================================================" -ForegroundColor Red
    Write-Host " [FAIL] 台账落后：目录里有、台账里没有的迁移" -ForegroundColor Red
    $missingVersions | ForEach-Object { Write-Host "   - $_" -ForegroundColor Red }
    Write-Host " 该库的迁移台账不完整。请确认上述文件已成功执行，然后重跑 run-all.ps1。" -ForegroundColor Red
    Write-Host '============================================================' -ForegroundColor Red
    exit 3
}
if ($extraVersions.Count -gt 0) {
    Write-Host ("  [WARN] 台账含目录中已不存在的版本：{0}（不阻断，建议核对是否误删迁移文件）" -f ($extraVersions -join ', ')) -ForegroundColor Yellow
}
Write-Host ("[check] 台账与目录一致（{0} 个版本）" -f $expectedVersions.Count) -ForegroundColor DarkGray

# ---------------------------------------------------------------------------
# 2. 验收（只读）
# ---------------------------------------------------------------------------
if (-not $SkipVerify) {
    Write-Host "`n---- checks/verify.sql（结构验收，期望全部 PASS）----" -ForegroundColor Cyan
    & $PsqlPath -v ON_ERROR_STOP=1 -X -d $ConnectionString -f (Join-Path $root 'checks/verify.sql')
    if ($LASTEXITCODE -ne 0) {
        Write-Host "[FAIL] 验收查询执行失败" -ForegroundColor Red
        exit $LASTEXITCODE
    }

    Write-Host "`n---- checks/orphan_check.sql（逻辑外键孤儿，末行必须为 0）----" -ForegroundColor Cyan
    & $PsqlPath -v ON_ERROR_STOP=1 -X -d $ConnectionString -f (Join-Path $root 'checks/orphan_check.sql')
    if ($LASTEXITCODE -ne 0) {
        Write-Host "[FAIL] 孤儿检查执行失败" -ForegroundColor Red
        exit $LASTEXITCODE
    }
}

Write-Host "`n[完成] OrgAuth DDL 基线 v2.7 建库结束" -ForegroundColor Cyan
