param(
    [string]$DbHost = '127.0.0.1',
    [int]$Port = 55432,
    [Parameter(Mandatory = $true)][string]$Database,
    [string]$User = 'postgres',
    [string]$Password = '',
    [string]$PsqlPath = 'psql'
)
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$env:PGPASSWORD = $Password
$psqlArgs = @('-h', $DbHost, '-p', $Port, '-U', $User, '-d', $Database, '-w', '-v', 'ON_ERROR_STOP=1')

$steps = @(
    'platform/scripts/demo/demo-reset.sql',
    'platform/sql/demo/demo-seed.sql',
    'platform/scripts/demo/ai-demo-seed.sql',
    'platform/scripts/ai-stage5/retrieval-fixture.sql',
    'platform/scripts/demo/golden-http-fixture.sql',
    'platform/scripts/demo/golden-retrieval-fixture.sql'
)
foreach ($rel in $steps) {
    Write-Host "== $rel"
    & $PsqlPath @psqlArgs -f (Join-Path $repo $rel)
    if ($LASTEXITCODE -ne 0) { throw "失败：$rel" }
}

$checkSql = @"
SELECT
  (SELECT count(*) FROM orgauth_authz.tool_registry WHERE tenant_id='T-DEMO' AND tool_name='file.delete' AND risk_level='HIGH') || '|' ||
  (SELECT count(*) FROM orgauth_authz.field_access_rule WHERE tenant_id='T-DEMO' AND field_rule_id='FAR-GOLDEN-H4') || '|' ||
  (SELECT count(*) FROM orgauth_authz.agent_delegation WHERE tenant_id='T-DEMO' AND delegation_id='DLG-GOLDEN' AND status='ACTIVE');
"@
$check = (& $PsqlPath @psqlArgs -t -A -c $checkSql | Where-Object { $_ -match '\|' } | Select-Object -Last 1).Trim()
Write-Host "CHECK=$check（期望 1|1|1）"
if ($check -ne '1|1|1') { throw "前置自检失败：$check" }
Write-Host 'prepare-golden OK' -ForegroundColor Green
exit 0
