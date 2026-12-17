param(
    [string]$BaseUrl = '',
    [string]$CasesPath = (Join-Path $PSScriptRoot '..\..\test\golden-http-cases.json')
)

# 运行前请确认已执行 platform/scripts/demo/prepare-golden.ps1；先红时不要重跑 prepare，否则会覆盖手工改动。
$ErrorActionPreference = 'Stop'
$json = Get-Content -LiteralPath $CasesPath -Raw -Encoding UTF8 | ConvertFrom-Json
if (-not $BaseUrl) { $BaseUrl = $json.base_url }
$report = Join-Path $PSScriptRoot '..\..\test\golden-http-report.md'
$token = $null

function Login {
    $body = @{ username = $json.login.username; password = $json.login.password } | ConvertTo-Json
    $r = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/v1/auth/login" -ContentType 'application/json' -Body $body
    return $r.data.access_token
}

function Send([string]$method, [string]$path, $body, [string]$actAs) {
    $headers = @{ Authorization = "Bearer $token"; 'X-Act-As' = $actAs }
    $bytes = [Text.Encoding]::UTF8.GetBytes(($body | ConvertTo-Json -Depth 12))
    try {
        return Invoke-RestMethod -Method $method -Uri "$BaseUrl$path" -Headers $headers `
            -ContentType 'application/json; charset=utf-8' -Body $bytes
    } catch {
        $resp = $_.Exception.Response
        $reader = New-Object IO.StreamReader($resp.GetResponseStream())
        return ($reader.ReadToEnd() | ConvertFrom-Json)
    }
}

function FilterSet($filters) {
    return @($filters | ForEach-Object { "$($_.field)|$($_.op)|$($_.value)" } | Sort-Object)
}

function Assert-Case($case, $actual) {
    $errors = @()
    $data = $actual.data
    $expect = $case.expect
    if ($expect.decision -and $data.decision -ne $expect.decision) {
        $errors += "decision: 期望 $($expect.decision)，实际 $($data.decision)"
    }
    if ($expect.reason_prefix -and $data.reason) {
        $prefix = ($data.reason -split ':')[0]
        if ($prefix -ne $expect.reason_prefix) { $errors += "reason: 期望 $($expect.reason_prefix)，实际 $prefix" }
    }
    if ($null -ne $expect.row_filters) {
        $exp = FilterSet $expect.row_filters
        $act = FilterSet $data.row_filters
        if (($exp -join ';') -ne ($act -join ';')) {
            $errors += "row_filters: 期望 [$($exp -join ',')]，实际 [$($act -join ',')]"
        }
    }
    if ($expect.scope_policy_hash_present -and [string]::IsNullOrEmpty($data.scope_policy_hash)) {
        $errors += 'scope_policy_hash 为空'
    }
    if ($expect.approval_ticket_present -and [string]::IsNullOrEmpty($data.approval_ticket_id)) {
        $errors += 'approval_ticket_id 为空'
    }
    if ($expect.collection_scope_present -and $null -eq $data.collection_scope) {
        $errors += 'collection_scope 为空'
    }
    if ($expect.quota_present -and $null -eq $data.quota) {
        $errors += 'quota 为空'
    }
    if ($expect.field_policy_contains) {
        $wanted = $expect.field_policy_contains
        $found = $false
        foreach ($f in @($data.field_policy.fields)) {
            if ($f.field -eq $wanted.field -and $f.access -eq $wanted.access) { $found = $true }
        }
        if (-not $found) { $errors += "field_policy 缺少 $($wanted.field)=$($wanted.access)" }
    }
    return $errors
}

$token = Login
$rows = @()
$failed = 0
foreach ($case in $json.cases) {
    $actAs = if ($case.act_as) { $case.act_as } else { $json.act_as }
    $first = Send $case.method $case.path $case.body $actAs
    $errors = @()

    if ($case.id -eq 'H3') {
        $second = Send $case.method $case.path $case.body $actAs
        if ($first.data.approval_ticket_id -ne $second.data.approval_ticket_id) {
            $errors += '重复请求未复用同一 approval_ticket_id'
        }
    }
    if ($case.id -eq 'H8') {
        $second = Send $case.method $case.path $case.body $actAs
        $a = ($first.data | ConvertTo-Json -Compress)
        $b = ($second.data | ConvertTo-Json -Compress)
        if ($a -ne $b) { $errors += "重复 consume 回包不同：$a vs $b" }
    }

    $errors += Assert-Case $case $first
    $status = if ($errors.Count -eq 0) { 'PASS' } else { 'FAIL' }
    if ($errors.Count -gt 0) { $failed++ }

    $key = ''
    if ($first.data) {
        $key = "decision=$($first.data.decision) reason=$($first.data.reason)"
        if ($first.data.approval_ticket_id) { $key += " ticket=$($first.data.approval_ticket_id)" }
    } else {
        $key = "code=$($first.code) message=$($first.message)"
    }
    $rows += [pscustomobject]@{
        Id = $case.id; Name = $case.name; Status = $status
        Key = $key; Errors = ($errors -join '；')
    }
    Write-Host ("{0} {1} {2}" -f $status, $case.id, $case.name)
    if ($errors.Count -gt 0) { $errors | ForEach-Object { Write-Host "  - $_" -ForegroundColor Red } }
}

$md = @(
    '# Golden HTTP 回放报告', '',
    "> 时间：$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') ｜ 服务：$BaseUrl", '',
    '| id | 名称 | 结果 | 关键回包 | 失败原因 |',
    '|:--:|:--|:--:|:--|:--|'
)
foreach ($r in $rows) {
    $md += "| $($r.Id) | $($r.Name) | $($r.Status) | $($r.Key -replace '\|','/') | $($r.Errors -replace '\|','/') |"
}
$md += '', "**PASS $($rows.Count - $failed) / $($rows.Count)；FAIL $failed**"
[IO.File]::WriteAllLines($report, $md, (New-Object Text.UTF8Encoding($false)))
Write-Host "报告：$report"
if ($failed -gt 0) { exit 1 }
exit 0
