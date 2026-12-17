param(
    [string]$DbHost = '127.0.0.1',
    [int]$Port = 5432,
    [Parameter(Mandatory = $true)][string]$Database,
    [string]$User = 'postgres',
    [string]$Password = '',
    [string]$PsqlPath = 'psql'
)

$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$sql = @"
SELECT
  (SELECT count(*) FROM orgauth_org.org_unit WHERE tenant_id='T-DEMO') || '|' ||
  (SELECT count(*) FROM orgauth_core.party WHERE tenant_id='T-DEMO') || '|' ||
  (SELECT count(*) FROM orgauth_assign.assignment WHERE tenant_id='T-DEMO') || '|' ||
  (SELECT count(*) FROM orgauth_authz.role WHERE tenant_id='T-DEMO') || '|' ||
  (SELECT count(*) FROM orgauth_authz.permission WHERE tenant_id='T-DEMO') || '|' ||
  (SELECT count(*) FROM orgauth_authz.scope_policy WHERE tenant_id='T-DEMO') || '|' ||
  (SELECT count(*) FROM orgauth_authz.tool_registry WHERE tenant_id='T-DEMO');
"@

function Get-Counts {
    $env:PGPASSWORD = $Password
    $out = & $PsqlPath -h $DbHost -p $Port -U $User -d $Database -w -t -A -c $sql 2>&1
    if ($LASTEXITCODE -ne 0) { throw "统计失败：$out" }
    return ($out | Where-Object { $_ -match '\|' } | Select-Object -Last 1).Trim()
}

$before = Get-Counts
Write-Host "BEFORE=$before"
& (Join-Path $repo 'platform/sql/run-all.ps1') `
    -ConnectionString "host=$DbHost port=$Port dbname=$Database user=$User sslmode=disable" `
    -Password $Password -PsqlPath $PsqlPath -SkipLegacyClean
if ($LASTEXITCODE -ne 0) { throw "run-all 失败，exit=$LASTEXITCODE" }
$after = Get-Counts
Write-Host "AFTER =$after"

if ($before -ne $after) {
    Write-Host '重跑后行数发生变化（脚本非幂等）：' -ForegroundColor Red
    Write-Host "  before=$before"
    Write-Host "  after =$after"
    exit 1
}
Write-Host 'OK：重跑前后 7 张关键表行数一致' -ForegroundColor Green
exit 0
