[CmdletBinding()]
param([Parameter(Mandatory)][ValidatePattern('^permissions_accept_[a-z0-9_]+$')][string]$Database)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$taskRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$settings = @{}
Get-Content -LiteralPath "$taskRoot/config/application-local.properties" | ForEach-Object {
    if ($_ -match '^([^#=]+)=(.*)$') { $settings[$matches[1].Trim()] = $matches[2].Trim() }
}
if ($settings['spring.datasource.url'] -notmatch '^jdbc:postgresql://(localhost|127\.0\.0\.1):(\d+)/[A-Za-z0-9_]+$') { throw 'Only local PostgreSQL is allowed' }
$taskHost = $matches[1]; $taskPort = $matches[2]
$previousPassword = $env:PGPASSWORD
$results = @()
try {
    $env:PGPASSWORD = $settings['spring.datasource.password']
    foreach ($size in @(4200,50000)) {
        foreach ($kind in @('count','fetch')) {
            # A rollback restores the 50,000-row fixture after the smaller measurement.
            $sql = 'BEGIN; '
            if ($size -eq 4200) { $sql += "DELETE FROM branch WHERE code LIKE 'PERF-%' AND code > 'PERF-04200'; " }
            $query = if ($kind -eq 'count') { "SELECT count(id) FROM branch WHERE lower(code) LIKE 'perf-%' ESCAPE '\'" } else {
                "SELECT id,code,name FROM branch WHERE lower(code) LIKE 'perf-%' ESCAPE '\' ORDER BY lower(code),id OFFSET 0 ROWS FETCH FIRST 50 ROWS ONLY"
            }
            $sql += "EXPLAIN (ANALYZE,BUFFERS,FORMAT JSON) $query; ROLLBACK;"
            $raw = & 'C:/Program Files/PostgreSQL/17/bin/psql.exe' -h $taskHost -p $taskPort -U $settings['spring.datasource.username'] -d $Database -w -X -q -t -A -v ON_ERROR_STOP=1 -c $sql
            if ($LASTEXITCODE -ne 0) { throw 'Measurement failed' }
            $text = $raw -join "`n"
            [IO.File]::WriteAllText("$taskRoot/outputs/permissions-z/z6-explain-$size-$kind.json",$text,[Text.UTF8Encoding]::new($false))
            $plan = @($text | ConvertFrom-Json)[0]
            $results += [pscustomobject]@{size=$size;operation=$kind;planningMs=$plan.'Planning Time';executionMs=$plan.'Execution Time';rows=$plan.Plan.'Actual Rows'}
        }
    }
    $results | ConvertTo-Json | Set-Content -LiteralPath "$taskRoot/outputs/permissions-z/z6-explain-summary.json" -Encoding utf8
    $results | Format-Table
} finally { $env:PGPASSWORD = $previousPassword }
