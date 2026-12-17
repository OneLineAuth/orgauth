<#
.SYNOPSIS
    OrgAuth· 数据库迁移清单（哪些库落后于 platform/sql 的迁移清单）

.DESCRIPTION
    对每个目标库只读地输出一行：
      最新版本 / 已应用迁移数 / 期望迁移数 / 业务表数 / RLS 数 / 是否有 V34 台账 /
      是否落后（落后则列出缺失版本）。

    "期望迁移数"来自 platform/sql 目录里的 V*.sql；
    "已应用"来自该库自己的 orgauth_core.schema_migration（V34 台账）。
    台账由 run-all.ps1 每成功执行一个 V 文件写入一行，所以：
      · 老库没有台账 → 所有版本都算缺失（落后）；
      · 对老库跑一次 run-all.ps1，迁移幂等 + 台账 ON CONFLICT 补登，即可齐平。

    退出码：
      0 = 所有库齐平
      3 = 至少一个库落后（与 run-all.ps1 的孤儿迁移检查 / 台账一致性检查同语义）
      2 = 执行异常（psql 不可用、库不存在、SQL 失败等），不属于"落后"

    输出是可贴进工单的 Markdown 表格；末尾再列出落后库和缺失版本。

.PARAMETER PgBin
    psql 所在目录（如 D:\SoftWare\install\PostGreSQL13\bin）或 psql 完整路径。
    默认：PATH 里的 psql → 本机 PostgreSQL13 安装目录。

.PARAMETER DbHost
    数据库主机，默认 127.0.0.1

.PARAMETER Port
    端口，默认 5432

.PARAMETER User
    连接账号，默认 postgres

.PARAMETER Password
    口令；省略时沿用环境变量 PGPASSWORD（本脚本只写入当前进程，不落盘、不打印）

.PARAMETER Databases
    要检查的库，逗号分隔或数组；省略时自动发现所有以 orgauth 开头的库（排除 template）。

.EXAMPLE
    pwsh ./db-inventory.ps1 -PgBin 'D:\SoftWare\install\PostGreSQL13\bin' -Password '******'

.EXAMPLE
    pwsh ./db-inventory.ps1 -Databases 'orgauth,orgauth_it' -Password '******'
#>
#Requires -Version 5.1
[CmdletBinding()]
param(
    [string]$PgBin = '',
    [string]$DbHost = '127.0.0.1',
    [int]$Port = 5432,
    [string]$User = 'postgres',
    [string]$Password = '',
    [string[]]$Databases = @()
)

$ErrorActionPreference = 'Stop'
$sqlRoot = Join-Path (Split-Path $PSScriptRoot -Parent) 'sql'

try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
$env:PGCLIENTENCODING = 'UTF8'
if (-not [string]::IsNullOrEmpty($Password)) { $env:PGPASSWORD = $Password }

# ---------------------------------------------------------------------------
# psql 解析
# ---------------------------------------------------------------------------
function Resolve-PsqlPath {
    param([string]$Bin)
    if (-not [string]::IsNullOrWhiteSpace($Bin)) {
        if (Test-Path -LiteralPath $Bin -PathType Leaf) { return (Resolve-Path -LiteralPath $Bin).Path }
        foreach ($name in @('psql.exe', 'psql')) {
            $candidate = Join-Path $Bin $name
            if (Test-Path -LiteralPath $candidate -PathType Leaf) {
                return (Resolve-Path -LiteralPath $candidate).Path
            }
        }
        throw "找不到 psql：$Bin（-PgBin 需要目录或 psql 完整路径）"
    }
    $cmd = Get-Command 'psql' -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $fallback = 'D:\SoftWare\install\PostGreSQL13\bin\psql.exe'
    if (Test-Path -LiteralPath $fallback) { return $fallback }
    throw '找不到 psql：请用 -PgBin 指定 PostgreSQL 的 bin 目录'
}

$psql = Resolve-PsqlPath -Bin $PgBin

function Invoke-Psql {
    param(
        [Parameter(Mandatory = $true)][string]$Database,
        [Parameter(Mandatory = $true)][string]$Sql
    )
    $psqlArgs = @('-h', $DbHost, '-p', "$Port", '-U', $User, '-d', $Database,
        '-X', '-q', '-t', '-A', '-v', 'ON_ERROR_STOP=1', '-c', $Sql)
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $out = & $psql @psqlArgs 2>&1
    $code = $LASTEXITCODE
    $ErrorActionPreference = $prevEap
    if ($code -ne 0) {
        throw ("psql 执行失败（库 $Database，exit=$code）：{0}" -f (($out | ForEach-Object { "$_" }) -join ' | '))
    }
    return @($out | ForEach-Object { "$_" })
}

# ---------------------------------------------------------------------------
# 期望迁移清单（目录事实）
# ---------------------------------------------------------------------------
$expected = @(Get-ChildItem -LiteralPath $sqlRoot -Filter 'V*.sql' -File |
    ForEach-Object {
        if ($_.Name -match '^(V\d+)__(.+)\.sql$') {
            [pscustomobject]@{
                Version = $Matches[1]
                Number  = [int]($Matches[1].Substring(1))
                File    = $_.Name
            }
        }
    } | Sort-Object Number)
if ($expected.Count -eq 0) { throw "迁移目录里没有任何 V*.sql：$sqlRoot" }
$expectedVersions = @($expected | ForEach-Object { $_.Version })

# ---------------------------------------------------------------------------
# 目标库清单
# ---------------------------------------------------------------------------
$dbList = @($Databases |
    ForEach-Object { "$_".Split(',') } |
    ForEach-Object { $_.Trim() } |
    Where-Object { $_ -ne '' } |
    Select-Object -Unique)

if ($dbList.Count -eq 0) {
    $discovered = Invoke-Psql -Database 'postgres' -Sql @'
SELECT datname
  FROM pg_database
 WHERE datname LIKE 'orgauth%'
   AND datname NOT LIKE 'template%'
   AND datallowconn
 ORDER BY 1;
'@
    $dbList = @($discovered | ForEach-Object { "$_".Trim() } | Where-Object { $_ -ne '' })
    if ($dbList.Count -eq 0) {
        Write-Host '没有发现任何以 orgauth 开头的数据库（排除 template）。' -ForegroundColor Yellow
        exit 0
    }
}

# ---------------------------------------------------------------------------
# 逐库检查（只读）
# ---------------------------------------------------------------------------
$bizSql = @'
SELECT
  (SELECT count(*)
     FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
      AND c.relkind IN ('r','p') AND NOT c.relispartition
      AND NOT (n.nspname = 'orgauth_core' AND c.relname = 'schema_migration')
  ) || '|' ||
  (SELECT count(*)
     FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
      AND c.relkind IN ('r','p') AND NOT c.relispartition
      AND NOT (n.nspname = 'orgauth_core' AND c.relname = 'schema_migration')
      AND c.relrowsecurity AND c.relforcerowsecurity
  );
'@

$rows = @()
$lagging = @()
$hadError = $false

Write-Host ''
Write-Host 'OrgAuth · 数据库迁移清单（db-inventory）' -ForegroundColor Cyan
Write-Host (" 目标：{0}:{1}（账号 {2}）" -f $DbHost, $Port, $User) -ForegroundColor DarkGray
Write-Host (" 期望版本：{0}（{1} … {2}），共 {3} 个" -f
    $expectedVersions.Count, $expectedVersions[0],
    $expectedVersions[$expectedVersions.Count - 1], $expectedVersions.Count) -ForegroundColor DarkGray
Write-Host ''

foreach ($db in $dbList) {
    try {
        $exists = (Invoke-Psql -Database 'postgres' -Sql "SELECT 1 FROM pg_database WHERE datname = '$($db -replace "'", "''")';") |
            ForEach-Object { "$_".Trim() } | Where-Object { $_ -ne '' }
        if (-not $exists) {
            throw "数据库不存在：$db（run-all.ps1 不自动建库，请先 createdb）"
        }

        $hasV34 = ((Invoke-Psql -Database $db -Sql "SELECT to_regclass('orgauth_core.schema_migration') IS NOT NULL;") -join '').Trim() -eq 't'
        $ledgerVersions = @()
        if ($hasV34) {
            $ledgerVersions = @(Invoke-Psql -Database $db -Sql 'SELECT version FROM orgauth_core.schema_migration ORDER BY 1;' |
                ForEach-Object { "$_".Trim() } | Where-Object { $_ -match '^V\d+$' })
        }

        $applied = @($expectedVersions | Where-Object { $ledgerVersions -contains $_ })
        $missing = @($expected | Where-Object { $ledgerVersions -notcontains $_.Version } |
            Sort-Object Number | ForEach-Object { $_.Version })

        $bizPair = ((Invoke-Psql -Database $db -Sql $bizSql) -join '').Trim()
        $parts = $bizPair.Split('|')
        $bizTables = if ($parts.Count -ge 1 -and $parts[0] -match '^\d+$') { [int]$parts[0] } else { 0 }
        $rlsCount = if ($parts.Count -ge 2 -and $parts[1] -match '^\d+$') { [int]$parts[1] } else { 0 }

        $latest = if ($applied.Count -gt 0) {
            $applied | Sort-Object { [int]($_ -replace '^V', '') } | Select-Object -Last 1
        } else { '-' }

        $isLagging = ($missing.Count -gt 0) -or (-not $hasV34)
        $hasV34Text = if ($hasV34) { '是' } else { '否' }
        $statusText = if ($isLagging) { '落后' } else { '齐平' }
        $missingText = if ($missing.Count -gt 0) { $missing -join ', ' } else { '-' }

        $row = [pscustomobject]@{
            Database = $db
            Latest   = $latest
            Applied  = $applied.Count
            Expected = $expected.Count
            BizTables = $bizTables
            RLS      = $rlsCount
            HasV34   = $hasV34Text
            Status   = $statusText
            Missing  = $missingText
        }
        $rows += $row
        if ($isLagging) { $lagging += $row }
    } catch {
        $hadError = $true
        Write-Host ("  [ERROR] {0}：{1}" -f $db, $_.Exception.Message) -ForegroundColor Red
    }
}

# ---------------------------------------------------------------------------
# 输出：Markdown 表格（可直接贴工单）
# ---------------------------------------------------------------------------
if ($rows.Count -gt 0) {
    Write-Host '| 库 | 最新版本 | 已应用 | 期望 | 业务表 | RLS | V34台账 | 状态 | 缺失版本 |'
    Write-Host '| --- | --- | --- | --- | --- | --- | --- | --- | --- |'
    foreach ($r in $rows) {
        Write-Host ("| {0} | {1} | {2} | {3} | {4} | {5} | {6} | {7} | {8} |" -f
            $r.Database, $r.Latest, $r.Applied, $r.Expected,
            $r.BizTables, $r.RLS, $r.HasV34, $r.Status, $r.Missing)
    }
    Write-Host ''
}

if ($lagging.Count -gt 0) {
    Write-Host '落后库（迁移台账缺版本，说明该库没跟上 platform/sql）：' -ForegroundColor Red
    foreach ($r in $lagging) {
        Write-Host ("  - {0}：缺 {1} 个 → {2}" -f $r.Database, ($r.Missing -split ', ').Count, $r.Missing) -ForegroundColor Red
        Write-Host ("    请对该库跑 run-all.ps1（库必须先 createdb；run-all 不自动建库）") -ForegroundColor Yellow
    }
}

if ($hadError) {
    Write-Host ("`ndb-inventory: {0}/{1} 个库检查失败（exit 2）" -f ($dbList.Count - $rows.Count), $dbList.Count) -ForegroundColor Red
    exit 2
}
if ($lagging.Count -gt 0) {
    Write-Host ("`ndb-inventory: {0}/{1} 个库落后（exit 3）" -f $lagging.Count, $rows.Count) -ForegroundColor Red
    exit 3
}
Write-Host ("db-inventory: {0}/{0} 个库全部齐平（exit 0）" -f $rows.Count) -ForegroundColor Green
exit 0
