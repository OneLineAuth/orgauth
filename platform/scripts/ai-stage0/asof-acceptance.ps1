#!/usr/bin/env pwsh
<#
.SYNOPSIS
    AI 能力 · 验收 B（as_of 生效）——可重复执行的真库/真服务验收脚本。

.DESCRIPTION
    做四件事，全部打真实的 GET /api/v1/visible-orgs：
      ① as_of = 拆分前一天  → 期望含"旧部门"
      ② as_of = 拆分后一天  → 期望"只有新部门"
      ③ 不传 as_of          → 期望与 ② 一致（= 改造前的行为）
      ④ as_of = 未来时刻    → 期望 400 + TS-COM-9001 + data.reason=AS_OF_IN_FUTURE

    夹具由同目录 fixture.sql 造出（独立租户 T-ASOF-DEMO，不碰演示库既有数据），
    每次运行先删后建，可反复执行。

    前置：psql 可用；authz 服务已启动并连到目标库。

.PARAMETER SplitAt
    "部门拆分"发生的时刻（ISO-8601 UTC）。缺省 = 当前时间 - 30 天。

.EXAMPLE
    ./asof-acceptance.ps1 -AuthzBaseUrl http://127.0.0.1:18084 `
        -PsqlPath 'D:\SoftWare\install\PostGreSQL13\bin\psql.exe' `
        -Database orgauth -PgUser postgres -PgPassword '******'
#>
[CmdletBinding()]
param(
    [string]$AuthzBaseUrl = 'http://127.0.0.1:18084',
    [string]$PsqlPath = 'psql',
    [string]$PgHost = '127.0.0.1',
    [int]$PgPort = 5432,
    [string]$Database = 'orgauth',
    [string]$PgUser = 'postgres',
    [string]$PgPassword = '',
    [string]$SplitAt = '',
    [switch]$SkipFixture
)

$ErrorActionPreference = 'Stop'
$tenant = 'T-ASOF-DEMO'
$party = 'P-ASOF'
$action = 'asof_demo:read'
$viewCode = 'ASOF'

if ([string]::IsNullOrWhiteSpace($SplitAt)) {
    $SplitAt = [DateTime]::UtcNow.AddDays(-30).ToString('yyyy-MM-ddTHH:mm:ssZ')
}
$split = [DateTime]::Parse($SplitAt, $null, [Globalization.DateTimeStyles]::AdjustToUniversal -bor [Globalization.DateTimeStyles]::AssumeUniversal)
$before = $split.AddDays(-1).ToString('yyyy-MM-ddTHH:mm:ssZ')
$after = $split.AddDays(1).ToString('yyyy-MM-ddTHH:mm:ssZ')
$future = ([DateTime]::UtcNow.AddDays(1)).ToString('yyyy-MM-ddTHH:mm:ssZ')

Write-Host ''
Write-Host '=== AI 能力 · 验收 B（as_of 生效） ===' -ForegroundColor Cyan
Write-Host ("split_at = {0}   as_of(前) = {1}   as_of(后) = {2}" -f $SplitAt, $before, $after)

# ------------------------------------------------------------------ 1. 夹具
if (-not $SkipFixture) {
    $fixture = Join-Path $PSScriptRoot 'fixture.sql'
    if (-not (Test-Path $fixture)) { throw "找不到夹具：$fixture" }
    Write-Host '--- 重建夹具（T-ASOF-DEMO）...' -ForegroundColor DarkGray
    $env:PGPASSWORD = $PgPassword
    & $PsqlPath -w -h $PgHost -p $PgPort -U $PgUser -d $Database `
        -v ON_ERROR_STOP=1 -v "split_at=$SplitAt" -q -f $fixture
    if ($LASTEXITCODE -ne 0) { throw "夹具加载失败（psql 退出码 $LASTEXITCODE）" }
}

# ------------------------------------------------------------------ 2. 调用
function Invoke-Api([string]$url) {
    $headers = @{ 'X-Tenant-Id' = $tenant; 'Accept' = 'application/json' }
    try {
        $r = Invoke-WebRequest -Uri $url -Headers $headers -UseBasicParsing -ErrorAction Stop
        return @{ Status = [int]$r.StatusCode; Body = $r.Content }
    } catch {
        $resp = $_.Exception.Response
        if ($null -ne $resp) {
            $reader = New-Object IO.StreamReader($resp.GetResponseStream())
            $body = $reader.ReadToEnd()
            return @{ Status = [int]$resp.StatusCode; Body = $body }
        }
        throw
    }
}

function Get-OrgIds([string]$body) {
    $obj = $body | ConvertFrom-Json
    return ($obj.data.org_unit_ids -join ',')
}

$base = "$AuthzBaseUrl/api/v1/visible-orgs?party_id=$party&action=$action&view_code=$viewCode"
$results = @()

# ① 拆分前一天
$r1 = Invoke-Api "$base&as_of=$before"
$ids1 = Get-OrgIds $r1.Body
$results += [pscustomobject]@{
    No = '①'; Case = "as_of=$before（拆分前）"; Status = $r1.Status
    Ids = $ids1; Expect = 'OU_ASOF_ROOT,OU_ASOF_DEPT_OLD,OU_ASOF_SUB1'
    Pass = ($r1.Status -eq 200 -and $ids1 -eq 'OU_ASOF_ROOT,OU_ASOF_DEPT_OLD,OU_ASOF_SUB1')
    Raw = $r1.Body
}

# ② 拆分后一天
$r2 = Invoke-Api "$base&as_of=$after"
$ids2 = Get-OrgIds $r2.Body
$results += [pscustomobject]@{
    No = '②'; Case = "as_of=$after（拆分后）"; Status = $r2.Status
    Ids = $ids2; Expect = 'OU_ASOF_ROOT,OU_ASOF_DEPT1,OU_ASOF_DEPT2'
    Pass = ($r2.Status -eq 200 -and $ids2 -eq 'OU_ASOF_ROOT,OU_ASOF_DEPT1,OU_ASOF_DEPT2')
    Raw = $r2.Body
}

# ③ 不传 as_of（改造前行为）
$r3 = Invoke-Api $base
$ids3 = Get-OrgIds $r3.Body
$results += [pscustomobject]@{
    No = '③'; Case = '不传 as_of（两轴取 now）'; Status = $r3.Status
    Ids = $ids3; Expect = '与 ② 一致'
    Pass = ($r3.Status -eq 200 -and $ids3 -eq $ids2)
    Raw = $r3.Body
}

# ④ 未来时间
$r4 = Invoke-Api "$base&as_of=$future"
$reason = ''
$code = ''
try {
    $o4 = $r4.Body | ConvertFrom-Json
    $code = $o4.code
    $reason = $o4.data.reason
} catch { }
$results += [pscustomobject]@{
    No = '④'; Case = "as_of=$future（未来）"; Status = $r4.Status
    Ids = "code=$code reason=$reason"; Expect = '400 + TS-COM-9001 + AS_OF_IN_FUTURE'
    Pass = ($r4.Status -eq 400 -and $code -eq 'TS-COM-9001' -and $reason -eq 'AS_OF_IN_FUTURE')
    Raw = $r4.Body
}

# ------------------------------------------------------------------ 3. 报告
Write-Host ''
foreach ($x in $results) {
    $tag = if ($x.Pass) { 'PASS' } else { 'FAIL' }
    $color = if ($x.Pass) { 'Green' } else { 'Red' }
    Write-Host ("[{0}] {1} {2}" -f $tag, $x.No, $x.Case) -ForegroundColor $color
    Write-Host ("      HTTP {0}   实际: {1}" -f $x.Status, $x.Ids) -ForegroundColor DarkGray
    Write-Host ("      期望: {0}" -f $x.Expect) -ForegroundColor DarkGray
    Write-Host ("      原始: {0}" -f $x.Raw) -ForegroundColor DarkGray
}

$failed = @($results | Where-Object { -not $_.Pass }).Count
Write-Host ''
if ($failed -eq 0) {
    Write-Host '验收 B：4/4 PASS' -ForegroundColor Green
    exit 0
}
Write-Host ("验收 B：{0}/4 失败" -f $failed) -ForegroundColor Red
exit 1
