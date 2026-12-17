# =============================================================================
# OrgAuth - PostgreSQL full logical backup (pg_dump -Fc)
#
# What it does:
#   1) pg_dump -Fc into the target directory, file name carries a timestamp;
#   2) verifies the dump is readable with `pg_restore --list` (TOC entries > 0);
#   3) prints size and elapsed time, writes a sidecar .json manifest;
#   4) removes backups older than RetentionDays (.dump + .json as a pair).
#
# Usage:
#   $env:PGPASSWORD='***'
#   powershell -File .\platform\ops\backup.ps1
#   powershell -File .\platform\ops\backup.ps1 -Database orgauth -BackupDir D:\backup\orgauth
#
# Note: logical backup only, no WAL archiving; RPO is bounded by the backup interval.
# =============================================================================
param(
    [string]$PgBin = 'D:\SoftWare\install\PostGreSQL13\bin',
    [string]$DbHost = '127.0.0.1',
    [int]$Port = 5432,
    [string]$User = 'postgres',
    [string]$Database = 'orgauth',
    [string]$BackupDir = 'D:\myProject\00-OrgAuth\platform\backups',
    [int]$RetentionDays = 14
)

$ErrorActionPreference = 'Stop'
$env:PGCLIENTENCODING = 'UTF8'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

# Run a native command while temporarily relaxing $ErrorActionPreference.
# Windows PowerShell 5.1 may turn harmless stderr notices into terminating errors
# when $ErrorActionPreference = 'Stop'. Judge success by exit code only.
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

if ([string]::IsNullOrWhiteSpace($env:PGPASSWORD)) {
    throw 'PGPASSWORD is not set (no plaintext password parameter, to avoid leaking it to disk)'
}
if ([string]::IsNullOrWhiteSpace($PgBin)) {
    $cmd = Get-Command pg_dump -ErrorAction SilentlyContinue
    if (-not $cmd) { throw 'pg_dump not found: pass -PgBin or add the PostgreSQL bin directory to PATH' }
    $PgBin = Split-Path -Parent $cmd.Source
}

$pgDump    = Join-Path $PgBin 'pg_dump.exe'
$pgRestore = Join-Path $PgBin 'pg_restore.exe'
foreach ($tool in @($pgDump, $pgRestore)) {
    if (-not (Test-Path -LiteralPath $tool)) { throw "Missing executable: $tool" }
}

New-Item -ItemType Directory -Force -Path $BackupDir | Out-Null

$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$file = Join-Path $BackupDir ("{0}-{1}.dump" -f $Database, $stamp)
if (Test-Path -LiteralPath $file) { throw "Backup file already exists, retry: $file" }

Write-Host "[backup] start: $User@$DbHost`:$Port/$Database" -ForegroundColor Cyan
Write-Host "[backup] target: $file" -ForegroundColor DarkGray

# ---------------------------------------------------------------------------
# 1. pg_dump -Fc
#    --lock-wait-timeout=30s: fail instead of hanging forever on locks.
# ---------------------------------------------------------------------------
$swDump = [System.Diagnostics.Stopwatch]::StartNew()
$dump = Invoke-Native -Exe $pgDump -Arguments @(
    '-h', $DbHost,
    '-p', "$Port",
    '-U', $User,
    '-d', $Database,
    '-Fc',
    '--lock-wait-timeout=30s',
    '-f', $file
)
$swDump.Stop()

if ($dump.ExitCode -ne 0) {
    if (Test-Path -LiteralPath $file) { Remove-Item -LiteralPath $file -Force -ErrorAction SilentlyContinue }
    throw ("pg_dump failed (exit={0}): {1}" -f $dump.ExitCode, ($dump.Output -join ' | '))
}
if (-not (Test-Path -LiteralPath $file)) { throw "pg_dump returned 0 but produced no file: $file" }

$size = (Get-Item -LiteralPath $file).Length
if ($size -le 0) {
    Remove-Item -LiteralPath $file -Force -ErrorAction SilentlyContinue
    throw "Backup file is 0 bytes: $file"
}

# ---------------------------------------------------------------------------
# 2. Readability check with pg_restore --list
#    A produced dump is not automatically a restorable dump; at least confirm
#    the TOC parses and contains entries.
# ---------------------------------------------------------------------------
$swVerify = [System.Diagnostics.Stopwatch]::StartNew()
$list = Invoke-Native -Exe $pgRestore -Arguments @('--list', $file)
$swVerify.Stop()

if ($list.ExitCode -ne 0) {
    throw ("pg_restore --list failed (dump is unreadable, exit={0}): {1}" -f $list.ExitCode, ($list.Output -join ' | '))
}
$tocEntries = @($list.Output | Where-Object { "$_" -match '^\s*\d+;' }).Count
if ($tocEntries -le 0) {
    throw "pg_restore --list parsed no TOC entries, dump may be corrupt: $file"
}

# ---------------------------------------------------------------------------
# 3. Manifest and output
# ---------------------------------------------------------------------------
$sizeMb = [math]::Round($size / 1MB, 2)
$dumpSec = [math]::Round($swDump.Elapsed.TotalSeconds, 1)
$verifySec = [math]::Round($swVerify.Elapsed.TotalSeconds, 1)

$manifest = [ordered]@{
    file           = $file
    database       = $Database
    host           = $DbHost
    port           = $Port
    size_bytes     = $size
    size_mb        = $sizeMb
    toc_entries    = $tocEntries
    dump_seconds   = $dumpSec
    verify_seconds = $verifySec
    created_at     = (Get-Date).ToString('o')
    retention_days = $RetentionDays
    format         = 'pg_dump -Fc'
}
$manifestPath = "$file.json"
$manifest | ConvertTo-Json -Depth 3 | Set-Content -LiteralPath $manifestPath -Encoding UTF8

Write-Host ("[backup] OK size={0} MB dump={1}s verify={2}s toc={3}" -f $sizeMb, $dumpSec, $verifySec, $tocEntries) -ForegroundColor Green
Write-Host "[backup] manifest: $manifestPath" -ForegroundColor DarkGray

# ---------------------------------------------------------------------------
# 4. Retention: only after a successful backup; remove .dump and .json together.
# ---------------------------------------------------------------------------
$cutoff = (Get-Date).AddDays(-$RetentionDays)
$removed = 0
Get-ChildItem -LiteralPath $BackupDir -Filter ("{0}-*.dump" -f $Database) -File |
    Where-Object { $_.FullName -ne $file -and $_.LastWriteTime -lt $cutoff } |
    ForEach-Object {
        Write-Host "[backup] removing expired backup: $($_.FullName)" -ForegroundColor DarkGray
        Remove-Item -LiteralPath $_.FullName -Force
        Remove-Item -LiteralPath ("{0}.json" -f $_.FullName) -Force -ErrorAction SilentlyContinue
        $removed++
    }
if ($removed -gt 0) {
    Write-Host ("[backup] removed {0} backup(s) older than {1} days" -f $removed, $RetentionDays) -ForegroundColor DarkGray
}
