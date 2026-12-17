# =============================================================================
# OrgAuth - restore a pg_dump(-Fc) into a NEW database and verify structure
#
# Safety boundaries (deliberately no switch to overwrite production):
#   1) target database name must start with orgauth_restore_;
#   2) an existing target is rejected unless -RecreateRestoreDb is given, and
#      even then it only drops a orgauth_restore_* database;
#   3) target name must differ from the source db name recorded in the dump;
#   4) -Confirm is mandatory.
#
# After restore it runs platform/sql/checks/verify.sql and asserts 24/24 PASS.
#
# Usage:
#   $env:PGPASSWORD='***'
#   powershell -File .\platform\ops\restore.ps1 `
#     -BackupFile .\platform\backups\orgauth-20261113-020000.dump `
#     -TargetDatabase orgauth_restore_20261113 -Confirm
#
# The drill database is kept by default for spot checks. Add -DropAfterVerify to
# clean it up automatically, or run:
#   dropdb -h 127.0.0.1 -U postgres --force orgauth_restore_20261113
# =============================================================================
param(
    [Parameter(Mandatory = $true)][string]$BackupFile,
    [string]$PgBin = 'D:\SoftWare\install\PostGreSQL13\bin',
    [string]$DbHost = '127.0.0.1',
    [int]$Port = 5432,
    [string]$User = 'postgres',
    [string]$TargetDatabase = 'orgauth_restore_drill',
    [string]$VerifySql = '',
    [switch]$RecreateRestoreDb,
    [switch]$DropAfterVerify,
    [switch]$Confirm
)

$ErrorActionPreference = 'Stop'
$env:PGCLIENTENCODING = 'UTF8'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

function Invoke-Native {
    param(
        [Parameter(Mandatory = $true)][string]$Exe,
        [Parameter(Mandatory = $true)][string[]]$Arguments
    )
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & $Exe @Arguments 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
    [pscustomobject]@{ ExitCode = $code; Output = @($out) }
}

function Drop-DrillDatabase {
    param([string]$Name)
    if ([string]::IsNullOrWhiteSpace($Name)) { return }
    $r = Invoke-Native -Exe $dropdb -Arguments @('-h', $DbHost, '-p', "$Port", '-U', $User, '--if-exists', '--force', $Name)
    if ($r.ExitCode -ne 0) {
        Write-Host ("[restore] WARN: failed to drop drill db (exit={0}): {1}" -f $r.ExitCode, ($r.Output -join ' | ')) -ForegroundColor Yellow
    }
}

# ---------------------------------------------------------------------------
# 0. Parameter and prerequisite checks
# ---------------------------------------------------------------------------
if (-not $Confirm) {
    throw 'Refusing to run: restore creates a database; pass -Confirm explicitly'
}
if ([string]::IsNullOrWhiteSpace($env:PGPASSWORD)) {
    throw 'PGPASSWORD is not set (no plaintext password parameter)'
}
if ($TargetDatabase -notmatch '^orgauth_restore_[a-z0-9][a-z0-9_]{0,40}$') {
    throw "Invalid target database name: '$TargetDatabase'. It must start with orgauth_restore_ and use lowercase letters, digits, underscores only"
}
if ($TargetDatabase -in @('postgres', 'template0', 'template1')) {
    throw "Reserved target database name: $TargetDatabase"
}

if ([string]::IsNullOrWhiteSpace($PgBin)) {
    $cmd = Get-Command pg_restore -ErrorAction SilentlyContinue
    if (-not $cmd) { throw 'pg_restore not found: pass -PgBin or add the PostgreSQL bin directory to PATH' }
    $PgBin = Split-Path -Parent $cmd.Source
}
$pgRestore = Join-Path $PgBin 'pg_restore.exe'
$createdb  = Join-Path $PgBin 'createdb.exe'
$dropdb    = Join-Path $PgBin 'dropdb.exe'
$psql      = Join-Path $PgBin 'psql.exe'
foreach ($tool in @($pgRestore, $createdb, $dropdb, $psql)) {
    if (-not (Test-Path -LiteralPath $tool)) { throw "Missing executable: $tool" }
}

$dumpPath = (Resolve-Path -LiteralPath $BackupFile -ErrorAction Stop).Path
if ([string]::IsNullOrWhiteSpace($VerifySql)) {
    $VerifySql = Join-Path (Split-Path -Parent $PSScriptRoot) 'sql\checks\verify.sql'
}
if (-not (Test-Path -LiteralPath $VerifySql)) { throw "Verify script not found: $VerifySql" }

# ---------------------------------------------------------------------------
# 1. Prove the dump is readable before creating anything; read its source dbname.
# ---------------------------------------------------------------------------
Write-Host "[restore] preflight dump: $dumpPath" -ForegroundColor Cyan
$list = Invoke-Native -Exe $pgRestore -Arguments @('--list', $dumpPath)
if ($list.ExitCode -ne 0) {
    throw ("Dump is unreadable (pg_restore --list exit={0}): {1}" -f $list.ExitCode, ($list.Output -join ' | '))
}
$tocEntries = @($list.Output | Where-Object { "$_" -match '^\s*\d+;' }).Count
if ($tocEntries -le 0) { throw "Dump TOC is empty, refusing to restore: $dumpPath" }

$sourceDb = $null
$dbLine = @($list.Output | Where-Object { "$_" -match '^\s*;\s*dbname:\s*(\S+)' } | Select-Object -First 1)
if ($dbLine.Count -gt 0 -and "$dbLine" -match 'dbname:\s*(\S+)') { $sourceDb = $Matches[1] }
if ($sourceDb -and $sourceDb -eq $TargetDatabase) {
    throw "Target name equals the dump source database ($sourceDb); choose another orgauth_restore_* name"
}

# ---------------------------------------------------------------------------
# 2. Target must not exist (or explicitly recreate a drill database)
# ---------------------------------------------------------------------------
$exists = Invoke-Native -Exe $psql -Arguments @(
    '-h', $DbHost, '-p', "$Port", '-U', $User, '-d', 'postgres',
    '-X', '-tA', '-v', 'ON_ERROR_STOP=1',
    '-c', ("SELECT 1 FROM pg_database WHERE datname = '{0}'" -f $TargetDatabase)
)
if ($exists.ExitCode -ne 0) {
    throw ("Cannot check whether the target database exists (exit={0}): {1}" -f $exists.ExitCode, ($exists.Output -join ' | '))
}
$targetExists = @($exists.Output | Where-Object { "$_".Trim() -eq '1' }).Count -gt 0
if ($targetExists) {
    if (-not $RecreateRestoreDb) {
        throw "Target database already exists: $TargetDatabase. Existing databases are never overwritten; choose a new name or pass -RecreateRestoreDb for a drill database"
    }
    Write-Host "[restore] recreating drill database (DROP old): $TargetDatabase" -ForegroundColor Yellow
    Drop-DrillDatabase -Name $TargetDatabase
}

# ---------------------------------------------------------------------------
# 3. Create the new database and restore
# ---------------------------------------------------------------------------
Write-Host "[restore] creating new database: $TargetDatabase" -ForegroundColor Cyan
$swTotal = [System.Diagnostics.Stopwatch]::StartNew()

$mk = Invoke-Native -Exe $createdb -Arguments @('-h', $DbHost, '-p', "$Port", '-U', $User, '-E', 'UTF8', '-T', 'template0', $TargetDatabase)
if ($mk.ExitCode -ne 0) {
    throw ("createdb failed (exit={0}): {1}" -f $mk.ExitCode, ($mk.Output -join ' | '))
}

Write-Host "[restore] restoring (--no-owner --exit-on-error) ..." -ForegroundColor Cyan
$swRestore = [System.Diagnostics.Stopwatch]::StartNew()
$restore = Invoke-Native -Exe $pgRestore -Arguments @(
    '-h', $DbHost, '-p', "$Port", '-U', $User,
    '-d', $TargetDatabase,
    '--no-owner',
    '--exit-on-error',
    $dumpPath
)
$swRestore.Stop()

if ($restore.ExitCode -ne 0) {
    Write-Host "[restore] restore failed, dropping partial database: $TargetDatabase" -ForegroundColor Red
    Drop-DrillDatabase -Name $TargetDatabase
    throw ("pg_restore failed (exit={0}): {1}" -f $restore.ExitCode, ($restore.Output -join ' | '))
}
$restoreSec = [math]::Round($swRestore.Elapsed.TotalSeconds, 1)

# ---------------------------------------------------------------------------
# 4. Run checks/verify.sql and assert 24 PASS / 0 FAIL
# ---------------------------------------------------------------------------
Write-Host "[restore] structural verification: $VerifySql" -ForegroundColor Cyan
$verify = Invoke-Native -Exe $psql -Arguments @(
    '-h', $DbHost, '-p', "$Port", '-U', $User, '-d', $TargetDatabase,
    '-X', '-v', 'ON_ERROR_STOP=1', '-P', 'pager=off', '-P', 'footer=off',
    '-f', $VerifySql
)
$verify.Output | ForEach-Object { Write-Host "$_" }

if ($verify.ExitCode -ne 0) {
    throw ("verify.sql failed (exit={0}). Drill database kept for investigation: {1}" -f $verify.ExitCode, $TargetDatabase)
}

$verdicts = @($verify.Output | Where-Object { "$_".Trim() -match '\|\s*(PASS|FAIL)\s*$' })
$passCnt = @($verdicts | Where-Object { "$_".Trim() -match '\|\s*PASS\s*$' }).Count
$failCnt = @($verdicts | Where-Object { "$_".Trim() -match '\|\s*FAIL\s*$' }).Count
$parsed = $verdicts.Count

if ($parsed -ne 24 -or $passCnt -ne 24 -or $failCnt -ne 0) {
    $failRows = @($verdicts | Where-Object { "$_".Trim() -match '\|\s*FAIL\s*$' })
    if ($failRows.Count -gt 0) { $failRows | ForEach-Object { Write-Host "[restore] FAIL row: $_" -ForegroundColor Red } }
    throw ("Verification assertion failed: parsed {0} rows, PASS={1}, FAIL={2} (expected 24/24 PASS). Drill database kept: {3}" -f $parsed, $passCnt, $failCnt, $TargetDatabase)
}

$swTotal.Stop()
$totalSec = [math]::Round($swTotal.Elapsed.TotalSeconds, 1)

Write-Host ("[restore] OK verify=24/24 PASS restore={0}s rto={1}s db={2}" -f $restoreSec, $totalSec, $TargetDatabase) -ForegroundColor Green
Write-Host ("[restore] RTO definition: createdb + restore + verify = {0}s ({1} min)" -f $totalSec, [math]::Round($totalSec / 60, 1)) -ForegroundColor Green

# ---------------------------------------------------------------------------
# 5. Cleanup (kept by default so the operator can spot-check data)
# ---------------------------------------------------------------------------
if ($DropAfterVerify) {
    Drop-DrillDatabase -Name $TargetDatabase
    Write-Host "[restore] dropped drill database: $TargetDatabase" -ForegroundColor DarkGray
} else {
    Write-Host "[restore] drill database kept: $TargetDatabase" -ForegroundColor Yellow
    Write-Host ("[restore] clean up after spot checks: dropdb -h {0} -p {1} -U {2} --force {3}" -f $DbHost, $Port, $User, $TargetDatabase) -ForegroundColor DarkGray
}
