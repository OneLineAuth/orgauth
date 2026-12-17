#Requires -Version 5.1
<#
.SYNOPSIS
    OrgAuth · 把当前演示库做成模板库（夜间重置的“基线快照”）。

.DESCRIPTION
    为什么需要它：D9 门禁已回收业务表的 DELETE/TRUNCATE 权限，
    因此“清空再灌 seed”不可行。演示环境改为“模板库快照”：
      演示库 orgauth  --snapshot-->  模板库 orgauth_demo_template
    夜里把演示库 drop 掉，再用模板库重建，即可回到同一初始态。

    为什么拍快照前必须清日志：
      CREATE DATABASE ... TEMPLATE 是**文件级整库复制**，源库多大模板就多大。
      压测曾把 authz_decision_log 灌到 833 万行 / 8.5GB，模板跟着 8.5GB，
      每晚重置都要复制 8.5GB。演示只用得上最近几百条判定，所以快照前先跑
      platform/sql/demo/demo-clean-logs.sql 把日志压到几百行，再 VACUUM FULL
      回收空间，最后才复制模板。

    步骤：
      1. 安全闸：必须 -Confirm；库名必须 orgauth*，且拒绝 prod/prd/生产
      2. 终止源库 / 模板库上的现有连接
      3. 【可选】清理测试租户残留（-PurgeTestTenants；超级用户执行
         demo-purge-tenants.sql，只保留 T-DEMO / T-SYSTEM）
      4. 清理决策日志（超级用户执行 demo-clean-logs.sql；演示租户各保留最近 200 条）
      5. VACUUM (FULL, ANALYZE) 关键表，回收死元组、把空间还给操作系统
      6. 禁止新连接并确认已无连接（ALLOW_CONNECTIONS=false 后超级用户也连不进去，
         所以必须放在清日志之后）
      7. DROP DATABASE IF EXISTS <template> WITH (FORCE)
      8. CREATE DATABASE <template> TEMPLATE <source>；打印模板大小
         （> 500MB 告警并列出最大的 10 张表）、表数、verify.sql 结果

    发布前建议加 -PurgeTestTenants：
      演示库长期积累 T-PERF / T-ACME / T<hex> 等测试租户（实测 76 个 / 29 万行），
      会污染“租户数”指标并拖慢扫描。该开关先干跑盘点、再带 confirm=I_UNDERSTAND
      执行清理，最后断言只剩 T-DEMO / T-SYSTEM；已干净时幂等（0 行删除）。
      不加该开关则完全跳过，快照行为与旧版一致。

    口令：
      - 迁移/验收连接用 ORGAUTH_PG_PASSWORD（默认用户 orgauth_migrator）
      - 清日志 / 清理租户必须**超级用户**（应用角色无 DELETE/TRUNCATE，D9 门禁不允许改权限），
        用 -SuperUser / -SuperPassword，或环境变量
        ORGAUTH_PG_SUPERUSER_PASSWORD（其次 ORGAUTH_PG_ADMIN_PASSWORD）。
        没给超级用户口令时脚本直接失败（否则会默默生成一个 8.5GB 的模板）。

.EXAMPLE
    $env:ORGAUTH_PG_PASSWORD='******'
    $env:ORGAUTH_PG_SUPERUSER_PASSWORD='******'
    pwsh -File platform/scripts/demo-snapshot.ps1 -Confirm

.EXAMPLE
    # 发布前：先清理演示库里的测试租户残留，再拍模板
    pwsh -File platform/scripts/demo-snapshot.ps1 -Confirm -PurgeTestTenants

.EXAMPLE
    # 只想重建模板、不清理日志（不推荐；模板会保留全部日志体积）
    pwsh -File platform/scripts/demo-snapshot.ps1 -Confirm -SkipLogCleanup
#>
[CmdletBinding()]
param(
    [string]$SourceDb = 'orgauth',
    [string]$TemplateDb = 'orgauth_demo_template',
    [string]$DbHost = '127.0.0.1',
    [int]$DbPort = 5432,
    [string]$PgUser = 'orgauth_migrator',
    [string]$Password = '',
    [string]$SuperUser = 'postgres',
    [string]$SuperPassword = '',
    [string]$MaintenanceDb = 'postgres',
    [string]$PsqlPath = '',
    [int]$MaxTemplateMb = 500,
    [int]$KeepLogRows = 200,
    [string[]]$VacuumTables = @(
        'orgauth_authz.authz_decision_log',
        'orgauth_org.position',
        'orgauth_assign.assignment',
        'orgauth_core.party',
        'orgauth_org.org_unit',
        'orgauth_org.org_hierarchy',
        'orgauth_org.org_isolation_membership',
        'orgauth_authz.role_assignment',
        'orgauth_authz.authz_assignment_snapshot',
        'orgauth_authz.authz_org_isolation_snapshot',
        'orgauth_authz.authz_org_path_snapshot',
        'orgauth_authz.authz_collection_member_snapshot'
    ),
    [switch]$PurgeTestTenants,
    [switch]$SkipLogCleanup,
    [switch]$SkipVacuum,
    [switch]$Confirm
)

$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
$env:PGCLIENTENCODING = 'UTF8'

$ScriptDir = $PSScriptRoot
$PlatformDir = Split-Path -Parent $ScriptDir
$VerifySql = Join-Path $PlatformDir 'sql\checks\verify.sql'
$CleanSql = Join-Path $PlatformDir 'sql\demo\demo-clean-logs.sql'
$PurgeSql = Join-Path $PlatformDir 'sql\demo\demo-purge-tenants.sql'

function Say([string]$m) { Write-Host "`n==> $m" -ForegroundColor Cyan }
function Ok([string]$m) { Write-Host "  [OK]   $m" -ForegroundColor Green }
function Info([string]$m) { Write-Host "  [INFO] $m" -ForegroundColor DarkGray }
function Warn([string]$m) { Write-Host "  [WARN] $m" -ForegroundColor Yellow }
function Die([string]$m) { throw $m }

$script:SourceDb = $SourceDb
$script:SourceLocked = $false
trap {
    $msg = $_.Exception.Message
    Write-Host "  [FAIL] $msg" -ForegroundColor Red
    if ($script:SourceLocked -and $script:Psql) {
        try {
            & $script:Psql -h $DbHost -p "$DbPort" -U $PgUser -d $MaintenanceDb -X -v ON_ERROR_STOP=1 `
                -c ("ALTER DATABASE ""{0}"" WITH ALLOW_CONNECTIONS true" -f $script:SourceDb) 2>&1 | Out-Null
            Write-Host "  [INFO] 已恢复源库 ALLOW_CONNECTIONS=true" -ForegroundColor DarkGray
        } catch { }
    }
    exit 1
}

# ---------------------------------------------------------------------------
# 安全闸：只允许 orgauth*；明确拒绝 prod / prd / 生产
# ---------------------------------------------------------------------------
function Assert-SafeDbName([string]$Name, [string]$Role) {
    if ([string]::IsNullOrWhiteSpace($Name)) { Die "$Role 库名不能为空" }
    if ($Name -match '(?i)prod|prd|生产') {
        Die ("拒绝：{0} 库名『{1}』含生产字样（prod/prd/生产）——本工具绝不用于生产" -f $Role, $Name)
    }
    if ($Name -notmatch '^orgauth') {
        Die ("拒绝：{0} 库名『{1}』不在白名单（只允许 orgauth*）" -f $Role, $Name)
    }
    if ($Name -notmatch '^[A-Za-z0-9_]+$') {
        Die ("拒绝：{0} 库名『{1}』含非法字符（只允许字母/数字/下划线）" -f $Role, $Name)
    }
}

Assert-SafeDbName $SourceDb '源'
Assert-SafeDbName $TemplateDb '模板'
if ($SourceDb -eq $TemplateDb) { Die '源库与模板库不能同名' }

if (-not $Confirm) {
    Write-Host ''
    Write-Host '  [安全闸] 该操作会覆盖模板库，必须显式加 -Confirm。' -ForegroundColor Yellow
    Write-Host ("  源库：{0}    →    模板库：{1}" -f $SourceDb, $TemplateDb) -ForegroundColor Yellow
    Write-Host '  重新执行：pwsh -File platform/scripts/demo-snapshot.ps1 -Confirm' -ForegroundColor Yellow
    exit 1
}

# ---------------------------------------------------------------------------
# psql 解析 / 口令
# ---------------------------------------------------------------------------
function Resolve-Psql([string]$Candidate) {
    if (-not [string]::IsNullOrWhiteSpace($Candidate) -and (Test-Path -LiteralPath $Candidate)) {
        return (Resolve-Path -LiteralPath $Candidate).Path
    }
    $cmd = Get-Command 'psql' -ErrorAction SilentlyContinue
    if ($cmd -and $cmd.CommandType -eq 'Application') { return $cmd.Source }
    foreach ($p in @('D:\SoftWare\install\PostGreSQL13\bin\psql.exe',
                     'C:\Program Files\PostgreSQL\16\bin\psql.exe',
                     'C:\Program Files\PostgreSQL\15\bin\psql.exe')) {
        if (Test-Path -LiteralPath $p) { return $p }
    }
    Die '找不到 psql：请用 -PsqlPath 指向 psql.exe'
}

$script:Psql = Resolve-Psql $PsqlPath
if ([string]::IsNullOrWhiteSpace($Password)) {
    $Password = if ($env:ORGAUTH_PG_PASSWORD) { $env:ORGAUTH_PG_PASSWORD } elseif ($env:PGPASSWORD) { $env:PGPASSWORD } else { '' }
}
if ([string]::IsNullOrWhiteSpace($Password)) {
    Die '未提供数据库口令：设置 ORGAUTH_PG_PASSWORD / PGPASSWORD，或传 -Password'
}
$env:PGPASSWORD = $Password

# 清日志需要超级用户：应用角色无 DELETE/TRUNCATE（D9 门禁），不得为此改权限
if ([string]::IsNullOrWhiteSpace($SuperPassword)) {
    if ($env:ORGAUTH_PG_SUPERUSER_PASSWORD) { $SuperPassword = $env:ORGAUTH_PG_SUPERUSER_PASSWORD }
    elseif ($env:ORGAUTH_PG_ADMIN_PASSWORD) { $SuperPassword = $env:ORGAUTH_PG_ADMIN_PASSWORD }
    elseif ($SuperUser -eq $PgUser) { $SuperPassword = $Password }
}
if ((-not $SkipLogCleanup -or $PurgeTestTenants) -and [string]::IsNullOrWhiteSpace($SuperPassword)) {
    Die @'
未提供超级用户口令，无法清日志 / 清理测试租户。
   做法：设置环境变量 ORGAUTH_PG_SUPERUSER_PASSWORD（或传 -SuperPassword），
         默认超级用户 -SuperUser postgres。
   只跳过日志清理：显式加 -SkipLogCleanup（不推荐，模板会保留全部日志体积）。
   不清理测试租户：不要加 -PurgeTestTenants。
'@
}

function Invoke-Psql {
    param(
        [string]$Database,
        [string[]]$Arguments,
        [switch]$AllowFail
    )
    $all = @('-h', $DbHost, '-p', "$DbPort", '-U', $PgUser, '-d', $Database, '-X', '-v', 'ON_ERROR_STOP=1') + $Arguments
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $output = & $script:Psql @all 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
    }
    if ($code -ne 0 -and -not $AllowFail) {
        $text = ($output | ForEach-Object { "$_" }) -join "`n"
        Die ("psql 失败（库 {0}，exit={1}）：`n{2}" -f $Database, $code, $text)
    }
    return [pscustomobject]@{ ExitCode = $code; Output = @($output) }
}

# 超级用户连接（临时切换 PGPASSWORD，调用后立即还原）
function Invoke-PsqlAsSuper {
    param(
        [string]$Database,
        [string[]]$Arguments,
        [switch]$AllowFail
    )
    $all = @('-h', $DbHost, '-p', "$DbPort", '-U', $SuperUser, '-d', $Database, '-X', '-v', 'ON_ERROR_STOP=1') + $Arguments
    $prevPassword = $env:PGPASSWORD
    $prevEap = $ErrorActionPreference
    $env:PGPASSWORD = $SuperPassword
    $ErrorActionPreference = 'Continue'
    try {
        $output = & $script:Psql @all 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
        $env:PGPASSWORD = $prevPassword
    }
    if ($code -ne 0 -and -not $AllowFail) {
        $text = ($output | ForEach-Object { "$_" }) -join "`n"
        Die ("超级用户 psql 失败（库 {0}，exit={1}）：`n{2}" -f $Database, $code, $text)
    }
    return [pscustomobject]@{ ExitCode = $code; Output = @($output) }
}

function Get-ScalarAsSuper([string]$Database, [string]$Sql) {
    $r = Invoke-PsqlAsSuper $Database @('-tA', '-c', $Sql)
    return (($r.Output | ForEach-Object { "$_" }) -join "`n").Trim()
}

# 改库的 ALLOW_CONNECTIONS：按属主走；属主不是迁移用户时（例如演示库曾被超级用户
# 手工重建）退回超级用户执行，避免“必须是数据库属主”把快照卡死。
function Set-AllowConnections([string]$Database, [bool]$Allow) {
    $sql = 'ALTER DATABASE "' + $Database + '" WITH ALLOW_CONNECTIONS ' + $(if ($Allow) { 'true' } else { 'false' })
    $r = Invoke-Psql $MaintenanceDb @('-c', $sql) -AllowFail
    if ($r.ExitCode -ne 0) {
        $null = Invoke-PsqlAsSuper $MaintenanceDb @('-c', $sql)
        Info ("库 {0} 的属主不是 {1}，已用超级用户 {2} 修改 ALLOW_CONNECTIONS" -f $Database, $PgUser, $SuperUser)
    }
}

function Get-Scalar([string]$Database, [string]$Sql) {
    $r = Invoke-Psql $Database @('-tA', '-c', $Sql)
    return (($r.Output | ForEach-Object { "$_" }) -join "`n").Trim()
}

Say '0/8 连接与前置检查'
Info "psql：$script:Psql"
Info ("目标：{0}:{1}  用户：{2}" -f $DbHost, $DbPort, $PgUser)
$null = Get-Scalar $MaintenanceDb 'SELECT 1'
Ok '数据库连接正常'

$srcExists = Get-Scalar $MaintenanceDb ("SELECT 1 FROM pg_database WHERE datname = '{0}'" -f $SourceDb)
if ($srcExists -ne '1') { Die "源库不存在：$SourceDb" }

# ---------------------------------------------------------------------------
# ADR-019 v1.6：模板必须包含岗位数据。
#
# 快照是「整库 TEMPLATE 复制」，岗位数据天然会被带过去；但如果源库从没跑过
# demo-seed.sql（或只跑了旧版），模板里 orgauth_org.position 会是 0 行、
# assignment.position_id 全空——岗位授权页/换人演示全部静默失效。
# 因此在拍模板前用阻断式断言把「空模板」挡在发布之前，而不是等演示当天才发现。
# 用迁移账号 + 事务内 SET LOCAL：既让 RLS 生效（不会因缺 tenant 误判 0 行），
# 又不强制要求超级用户口令（-SkipLogCleanup 时仍可拍模板）。
# ---------------------------------------------------------------------------
function Get-TDemoScalar([string]$Sql) {
    # psql -c 一次多语句只回显最后一条结果，因此 SET 放前面、SELECT 放最后；
    # 同时仍按纯数字过滤，避免不同 psql 版本把命令标签也打出来。
    $raw = Get-Scalar $SourceDb ("SET app.current_tenant = 'T-DEMO'; " + $Sql + ";")
    $line = ($raw -split "`n" | Where-Object { $_ -match '^\d+$' } | Select-Object -Last 1)
    return $line
}
$posCount = Get-TDemoScalar "SELECT count(*) FROM orgauth_org.position WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'::timestamptz"
$posAssign = Get-TDemoScalar "SELECT count(*) FROM orgauth_assign.assignment WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'::timestamptz AND position_id IS NOT NULL"
$posEmpty = Get-TDemoScalar "SELECT count(*) FROM orgauth_assign.assignment WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'::timestamptz AND position_id IS NULL"
$posGrants = Get-TDemoScalar "SELECT count(*) FROM orgauth_authz.role_assignment WHERE tenant_id = 'T-DEMO' AND carrier_type = 'POSITION' AND transaction_to = 'infinity'::timestamptz"
# 定稿态：张伟主职=电厂A厂长、PLANT_MANAGER 挂在该岗位、邓可=副厂长（无厂长角色）
$zwMgr = Get-TDemoScalar "SELECT count(*) FROM orgauth_assign.assignment a JOIN orgauth_org.position p ON p.tenant_id = a.tenant_id AND p.position_id = a.position_id AND p.transaction_to = 'infinity'::timestamptz WHERE a.tenant_id = 'T-DEMO' AND a.party_id = 'P-ZHANGWEI' AND a.is_primary AND a.transaction_to = 'infinity'::timestamptz AND p.position_code = 'POS-PLANTA-MANAGER' AND p.is_active"
$mgrGrant = Get-TDemoScalar "SELECT count(*) FROM orgauth_authz.role_assignment ra JOIN orgauth_authz.role r ON r.tenant_id = ra.tenant_id AND r.role_id = ra.role_id JOIN orgauth_org.position p ON p.tenant_id = ra.tenant_id AND p.position_id = ra.carrier_id AND p.transaction_to = 'infinity'::timestamptz WHERE ra.tenant_id = 'T-DEMO' AND ra.carrier_type = 'POSITION' AND ra.transaction_to = 'infinity'::timestamptz AND r.role_code = 'PLANT_MANAGER' AND p.position_code = 'POS-PLANTA-MANAGER'"
$dkDeputy = Get-TDemoScalar "SELECT count(*) FROM orgauth_assign.assignment a JOIN orgauth_org.position p ON p.tenant_id = a.tenant_id AND p.position_id = a.position_id AND p.transaction_to = 'infinity'::timestamptz WHERE a.tenant_id = 'T-DEMO' AND a.party_id = 'P-DENGKE' AND a.is_primary AND a.transaction_to = 'infinity'::timestamptz AND p.position_code = 'POS-PLANTA-DEPUTY'"
Info ("岗位数据：岗位 {0} / 已落岗位任职 {1} / 空岗位任职 {2} / POSITION 授权 {3}" -f $posCount, $posAssign, $posEmpty, $posGrants)
Info ("定稿态：张伟主职厂长 {0} / 厂长岗位授权 {1} / 邓可副厂长 {2}" -f $zwMgr, $mgrGrant, $dkDeputy)
if ([int]$posCount -ne 8) {
    Die ("源库岗位数 {0} ≠ 8，模板会偏离演示定稿；先执行 platform/sql/demo/demo-seed.sql 再拍模板" -f $posCount)
}
if ([int]$posAssign -ne 8 -or [int]$posEmpty -ne 9) {
    Die ("源库岗位任职分布 {0} 有岗位 / {1} 空岗位，期望 8 / 9；先跑 demo-seed.sql" -f $posAssign, $posEmpty)
}
if ([int]$posGrants -ne 3) {
    Die ("源库 POSITION 角色授权 {0} 条，期望 3；先跑 demo-seed.sql（厂长/部门经理/审计员）" -f $posGrants)
}
if ([int]$zwMgr -ne 1 -or [int]$mgrGrant -ne 1 -or [int]$dkDeputy -ne 1) {
    Die "源库不是演示定稿态（张伟主职=电厂A厂长、厂长岗位已授 PLANT_MANAGER、邓可=副厂长）；先跑 demo-seed.sql"
}
Ok '岗位与授权前置检查通过（模板会包含定稿后的岗位授权）'

Write-Host ''
Write-Host '============================================================' -ForegroundColor Yellow
Write-Host (" 即将把  {0}  做成模板  {1}" -f $SourceDb, $TemplateDb) -ForegroundColor Yellow
Write-Host ' 模板库会被覆盖（DROP + CREATE ... TEMPLATE）' -ForegroundColor Yellow
Write-Host '============================================================' -ForegroundColor Yellow

# ---------------------------------------------------------------------------
# 1. 先踢掉现有连接（不锁库：清日志/VACUUM 要以超级用户连进来）
# ---------------------------------------------------------------------------
Say '1/8 终止源库与模板库现有连接'
$connSql = "SELECT count(*) FROM pg_stat_activity WHERE datname IN ('{0}','{1}')" -f $SourceDb, $TemplateDb
$conns = Get-Scalar $MaintenanceDb $connSql
if ([int]$conns -gt 0) {
    Warn ("发现 {0} 个连接，正在终止（建议先停服务：platform/backend/start-all.ps1 -Stop）" -f $conns)
    $null = Invoke-Psql $MaintenanceDb @('-c', ("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname IN ('{0}','{1}') AND pid <> pg_backend_pid()" -f $SourceDb, $TemplateDb))
    Start-Sleep -Milliseconds 800
}
Ok ('连接已清理（当前 {0} 个）' -f (Get-Scalar $MaintenanceDb $connSql))

# ---------------------------------------------------------------------------
# 2. 可选：清理测试租户残留（超级用户）
#    必须在清日志之前：先删掉 T-PERF / T-ACME / T<hex> 等测试租户的所有行，
#    再让 demo-clean-logs.sql 只围绕 T-DEMO / T-SYSTEM 保留日志。
#    脚本自身幂等：已干净时 0 行删除；未加 -PurgeTestTenants 则完全跳过。
# ---------------------------------------------------------------------------
Say '2/8 清理测试租户残留（可选，-PurgeTestTenants）'
if ($PurgeTestTenants) {
    if (-not (Test-Path -LiteralPath $PurgeSql)) { Die "找不到清理脚本：$PurgeSql" }
    $isSuper = Get-ScalarAsSuper $MaintenanceDb ("SELECT rolsuper FROM pg_roles WHERE rolname = '{0}'" -f $SuperUser)
    if ($isSuper -ne 't') { Die ("用户 {0} 不是超级用户，无法清理测试租户（FORCE RLS + session_replication_role）" -f $SuperUser) }

    $beforeTenants = Get-ScalarAsSuper $SourceDb @"
SELECT count(DISTINCT tenant_id) FROM (
    SELECT tenant_id FROM orgauth_core.tenant
    UNION ALL SELECT tenant_id FROM orgauth_core.party
    UNION ALL SELECT tenant_id FROM orgauth_core.audit_log
    UNION ALL SELECT tenant_id FROM orgauth_org.org_unit
    UNION ALL SELECT tenant_id FROM orgauth_assign.assignment
    UNION ALL SELECT tenant_id FROM orgauth_authz.role
    UNION ALL SELECT tenant_id FROM orgauth_authz.authz_decision_log
) t
"@
    Info ("清理前：租户 {0} 个；执行 demo-purge-tenants.sql（confirm=I_UNDERSTAND）" -f $beforeTenants)

    $purge = Invoke-PsqlAsSuper $SourceDb @('-f', $PurgeSql, '-v', 'confirm=I_UNDERSTAND') -AllowFail
    $purgeLines = @($purge.Output | ForEach-Object { "$_" })
    if ($purge.ExitCode -ne 0) {
        $purgeLines | Select-Object -Last 40 | ForEach-Object { Write-Host "  $_" -ForegroundColor DarkGray }
        Die ("清理测试租户失败（exit={0}）。先单独执行排查：psql -U {1} -d {2} -f {3}" -f $purge.ExitCode, $SuperUser, $SourceDb, $PurgeSql)
    }
    # 只回显关键几行，避免把 56 张表的清单刷进快照日志
    $purgeLines | Select-String -Pattern '待删除租户数|待删除行数合计|已删除表数|已删除行数|跳过表数' -Context 0, 2 |
        ForEach-Object { Write-Host ("  " + $_.Line) -ForegroundColor DarkGray }

    $badTenants = Get-ScalarAsSuper $SourceDb "SELECT count(DISTINCT tenant_id) FROM orgauth_core.tenant WHERE tenant_id NOT IN ('T-DEMO','T-SYSTEM')"
    if ($badTenants -ne '0') {
        Die ("清理后仍存在 {0} 个非白名单租户，模板不可发布；请检查 demo-purge-tenants.sql 输出" -f $badTenants)
    }
    $leftTenants = Get-ScalarAsSuper $SourceDb "SELECT string_agg(tenant_id, ', ' ORDER BY tenant_id) FROM (SELECT DISTINCT tenant_id FROM orgauth_core.tenant) t"
    Ok ("测试租户残留已清理：剩余租户 {0}（非白名单 0）" -f $leftTenants)
} else {
    Info '未指定 -PurgeTestTenants：跳过测试租户清理（模板会保留现有全部租户）。发布前建议加该开关。'
}

# ---------------------------------------------------------------------------
# 3. 清日志（超级用户）—— 模板体积的根因就在这一步
# ---------------------------------------------------------------------------
Say '3/8 清理鉴权决策日志（超级用户，保留最近若干条）'
if ($SkipLogCleanup) {
    Warn '已指定 -SkipLogCleanup：跳过日志清理。模板会继承源库全部日志体积（可能远超 500MB）。'
} else {
    if (-not (Test-Path -LiteralPath $CleanSql)) { Die "找不到清理脚本：$CleanSql" }
    $isSuper = Get-ScalarAsSuper $MaintenanceDb ("SELECT rolsuper FROM pg_roles WHERE rolname = '{0}'" -f $SuperUser)
    if ($isSuper -ne 't') { Die ("用户 {0} 不是超级用户，无法清日志（D9 门禁不允许给应用角色补 DELETE/TRUNCATE 权限）" -f $SuperUser) }
    Info ("超级用户：{0}（应用角色 {1} 无 DELETE 权限，不改权限）" -f $SuperUser, $PgUser)

    $beforeBytes = [long](Get-ScalarAsSuper $SourceDb 'SELECT pg_database_size(current_database())')
    $beforeRows = Get-ScalarAsSuper $SourceDb 'SELECT count(*) FROM orgauth_authz.authz_decision_log'
    Info ("清理前：日志 {0} 行，库 {1}" -f $beforeRows, ('{0:n1} MB' -f ($beforeBytes / 1MB)))

    $clean = Invoke-PsqlAsSuper $SourceDb @('-f', $CleanSql, '-v', ("keep_rows={0}" -f $KeepLogRows)) -AllowFail
    $cleanLines = @($clean.Output | ForEach-Object { "$_" })
    if ($clean.ExitCode -ne 0) {
        $cleanLines | Select-Object -Last 30 | ForEach-Object { Write-Host "  $_" -ForegroundColor DarkGray }
        Die ("清理决策日志失败（exit={0}）。先单独执行排查：psql -U {1} -d {2} -f {3}" -f $clean.ExitCode, $SuperUser, $SourceDb, $CleanSql)
    }
    # 完整报表（分区明细 + 测试租户清单）单独跑一次脚本即可查看；
    # 这里只报关键数字，避免把租户盘点表刷进快照日志。

    $afterBytes = [long](Get-ScalarAsSuper $SourceDb 'SELECT pg_database_size(current_database())')
    $afterRows = Get-ScalarAsSuper $SourceDb 'SELECT count(*) FROM orgauth_authz.authz_decision_log'
    $freed = $beforeBytes - $afterBytes
    Ok ("日志已清理：{0} 行 → {1} 行；库 {2} → {3}（释放 {4:n1} MB）" -f `
        $beforeRows, $afterRows, ('{0:n1} MB' -f ($beforeBytes / 1MB)), ('{0:n1} MB' -f ($afterBytes / 1MB)), ($freed / 1MB))
    if ([long]$afterRows -gt ($KeepLogRows * 4)) {
        Warn ("清理后日志仍有 {0} 行（预期 ≤ {1}），请检查保留租户白名单 / keep_rows 参数" -f $afterRows, ($KeepLogRows * 4))
    }
}

# ---------------------------------------------------------------------------
# 4. VACUUM FULL：把死元组占的空间还给操作系统，模板才真的小
# ---------------------------------------------------------------------------
Say '4/8 VACUUM (FULL, ANALYZE) 关键表'
if ($SkipVacuum) {
    Warn '已指定 -SkipVacuum：跳过 VACUUM FULL，模板可能残留膨胀空间。'
} else {
    $vacuumed = 0
    foreach ($t in $VacuumTables) {
        $before = Get-ScalarAsSuper $SourceDb ("SELECT pg_size_pretty(pg_total_relation_size('{0}'::regclass))" -f $t)
        $vr = Invoke-PsqlAsSuper $SourceDb @('-c', ("VACUUM (FULL, ANALYZE) {0}" -f $t)) -AllowFail
        if ($vr.ExitCode -ne 0) {
            # 分区父表 / 视图 / 不存在的表：警告但不阻断（关键是不让快照失败）
            $msg = (@($vr.Output | ForEach-Object { "$_" }) -join ' ').Trim()
            Warn ("VACUUM 跳过 {0}：{1}" -f $t, ($msg -replace '\s+', ' '))
            continue
        }
        $after = Get-ScalarAsSuper $SourceDb ("SELECT pg_size_pretty(pg_total_relation_size('{0}'::regclass))" -f $t)
        Write-Host ("  {0,-52} {1,10} → {2}" -f $t, $before, $after) -ForegroundColor DarkGray
        $vacuumed++
    }
    Ok ("VACUUM FULL 完成：{0}/{1} 张关键表" -f $vacuumed, $VacuumTables.Count)
}

# ---------------------------------------------------------------------------
# 5. 锁库：禁止新连接后再确认无连接（ALLOW_CONNECTIONS=false 后连自己也连不进去，
#    所以必须放在清日志/VACUUM 之后）
# ---------------------------------------------------------------------------
Say '5/8 禁止新连接并确认无连接'
Set-AllowConnections $SourceDb $false
$script:SourceLocked = $true
$conns = Get-Scalar $MaintenanceDb $connSql
if ([int]$conns -gt 0) {
    Warn ("仍有 {0} 个连接，正在终止" -f $conns)
    $null = Invoke-Psql $MaintenanceDb @('-c', ("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname IN ('{0}','{1}') AND pid <> pg_backend_pid()" -f $SourceDb, $TemplateDb))
    Start-Sleep -Milliseconds 800
}
$conns = Get-Scalar $MaintenanceDb $connSql
if ([int]$conns -gt 0) { Die "仍有 $conns 个连接，无法安全复制。请先停止三个后端服务后重试" }
Ok '已无连接，源库已锁定（禁止新连接）'

# ---------------------------------------------------------------------------
# 6. DROP + CREATE TEMPLATE
# ---------------------------------------------------------------------------
Say '6/8 重建模板库'
$r = Invoke-Psql $MaintenanceDb @('-c', ("DROP DATABASE IF EXISTS ""{0}"" WITH (FORCE)" -f $TemplateDb))
Ok "已删除旧模板（如有）：$TemplateDb"

$r = Invoke-Psql $MaintenanceDb @('-c', ("CREATE DATABASE ""{0}"" TEMPLATE ""{1}""" -f $TemplateDb, $SourceDb))
Ok ("模板库已创建：{0}  ←  TEMPLATE {1}" -f $TemplateDb, $SourceDb)

# 恢复源库可连接（模板库可能继承 ALLOW_CONNECTIONS=false，一并打开）
Set-AllowConnections $SourceDb $true
$script:SourceLocked = $false
Set-AllowConnections $TemplateDb $true

# ---------------------------------------------------------------------------
# 7. 模板统计 + 体积告警
# ---------------------------------------------------------------------------
Say '7/8 模板统计'
$size = Get-Scalar $MaintenanceDb ("SELECT pg_size_pretty(pg_database_size('{0}'))" -f $TemplateDb)
$sizeBytes = [long](Get-Scalar $MaintenanceDb ("SELECT pg_database_size('{0}')" -f $TemplateDb))
$tableFilter = "FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int') AND c.relkind IN ('r','p') AND NOT c.relispartition"
$totalTables = Get-Scalar $TemplateDb ("SELECT count(*)::text " + $tableFilter)
$bizTables = Get-Scalar $TemplateDb ("SELECT count(*)::text " + $tableFilter + " AND NOT (n.nspname = 'orgauth_core' AND c.relname = 'schema_migration')")
$tables = ('{0}（业务 {1}）' -f $totalTables, $bizTables)
Write-Host ("  模板大小：{0}（上限 {1} MB）" -f $size, $MaxTemplateMb) -ForegroundColor Green
Write-Host ("  表数    ：{0}" -f $tables) -ForegroundColor Green

if ($sizeBytes -gt ([long]$MaxTemplateMb * 1MB)) {
    Warn ("模板仍超过 {0} MB：{1}。日志已清过则说明**还有别的大表**，按下面清单定位：" -f $MaxTemplateMb, $size)
    $bigSql = @"
SELECT n.nspname || '.' || c.relname AS obj,
       pg_size_pretty(pg_total_relation_size(c.oid)) AS sz,
       pg_total_relation_size(c.oid) AS bytes
  FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
 WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
   AND c.relkind IN ('r','p','m') AND NOT c.relispartition
 ORDER BY pg_total_relation_size(c.oid) DESC
 LIMIT 10
"@
    $big = Invoke-Psql $TemplateDb @('-c', $bigSql) -AllowFail
    @($big.Output | ForEach-Object { "$_" }) | ForEach-Object { Write-Host "  $_" -ForegroundColor Yellow }
    Warn '排查方向：压测遗留租户（T-PERF 等）的 assignment/party/快照表；必要时先清测试租户再重拍。'
} else {
    Ok ("模板体积正常（< {0} MB）" -f $MaxTemplateMb)
}

# ---------------------------------------------------------------------------
# 8. verify.sql
# ---------------------------------------------------------------------------
Say '8/8 结构验收（verify.sql）'
if (-not (Test-Path -LiteralPath $VerifySql)) { Die "找不到 verify.sql：$VerifySql" }
$v = Invoke-Psql $TemplateDb @('-f', $VerifySql) -AllowFail
$lines = @($v.Output | ForEach-Object { "$_" })
$pass = @($lines | Where-Object { $_ -match '\|\s*PASS\s*$' }).Count
$failLines = @($lines | Where-Object { $_ -match '\|\s*FAIL\s*$' })
if ($v.ExitCode -ne 0) {
    $lines | Select-Object -Last 40 | ForEach-Object { Write-Host "  $_" -ForegroundColor DarkGray }
    Die ("verify.sql 执行失败（exit={0}）" -f $v.ExitCode)
}
Write-Host ("  结果：PASS {0} 项，FAIL {1} 项" -f $pass, $failLines.Count) -ForegroundColor $(if ($failLines.Count -eq 0) { 'Green' } else { 'Red' })
if ($failLines.Count -gt 0) {
    $failLines | ForEach-Object { Write-Host "  $_" -ForegroundColor Red }
    Die 'verify.sql 存在 FAIL，模板库不可用；先修复源库结构再 snapshot'
}

Say '完成'
Write-Host ''
Write-Host '[OK] 模板库就绪，可执行重置：' -ForegroundColor Green
Write-Host ("     pwsh -File platform/scripts/demo-reset.ps1 -Confirm") -ForegroundColor Green
Write-Host ("     （源库 {0} → 模板 {1}，{2}，{3} 张表）" -f $SourceDb, $TemplateDb, $size, $tables) -ForegroundColor DarkGray
Write-Host ("     快照前已清日志并 VACUUM FULL；模板体积 {0}（预期 < 200MB，硬上限 {1}MB）" -f $size, $MaxTemplateMb) -ForegroundColor DarkGray
exit 0
