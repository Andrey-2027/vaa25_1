[CmdletBinding()]
param(
    [string]$MavenCommand = 'C:\Program Files\JetBrains\IntelliJ IDEA Community Edition 2025.2.3\plugins\maven\lib\maven3\bin\mvn.cmd',
    [string]$JavaHome = 'C:\Program Files\Axiom\AxiomJDK-21',
    [ValidatePattern('^[A-Za-z0-9_,]+$')]
    [string]$Tests = 'PermissionScopeP3IT,PermissionPatchP4IT,PermissionStateP2IT,PermissionWorkspaceP5IT,PermissionSummaryZ5IT,PermissionCommitZ6IT,PermissionReadOnlyAuditZ6IT',
    [ValidatePattern('^[a-zA-Z0-9-]+\.log$')][string]$LogName = 'z6-postgresql.log',
    [switch]$Browser
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$taskRoot = Split-Path -Parent $PSScriptRoot
$settings = @{}
Get-Content -LiteralPath "$taskRoot/config/application-local.properties" | ForEach-Object {
    if ($_ -match '^([^#=]+)=(.*)$') { $settings[$matches[1].Trim()] = $matches[2].Trim() }
}
if ($settings['spring.datasource.url'] -notmatch '^jdbc:postgresql://(localhost|127\.0\.0\.1):(\d+)/[A-Za-z0-9_]+$') {
    throw 'Only local PostgreSQL is allowed'
}
$taskHost = $matches[1]; $taskPort = $matches[2]
$taskDatabase = 'permissions_accept_' + (Get-Date -Format 'yyyyMMdd') + '_' + [Guid]::NewGuid().ToString('N').Substring(0, 8)
if ($taskDatabase -notmatch '^permissions_accept_[a-z0-9_]+$') { throw 'Unsafe temporary database name' }
$psql = 'C:/Program Files/PostgreSQL/17/bin/psql.exe'
$environmentNames = @('PGPASSWORD','JAVA_HOME','PERMISSIONS_ACCEPTANCE_URL','PERMISSIONS_ACCEPTANCE_USER','PERMISSIONS_ACCEPTANCE_PASSWORD')
$previous = @{}
foreach ($name in $environmentNames) { $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }
$created = $false
Push-Location -LiteralPath $taskRoot
try {
    $env:PGPASSWORD = $settings['spring.datasource.password']
    & $psql -h $taskHost -p $taskPort -U $settings['spring.datasource.username'] -d postgres -w -X -v ON_ERROR_STOP=1 -c "CREATE DATABASE $taskDatabase"
    if ($LASTEXITCODE -ne 0) { throw 'Temporary database creation failed' }
    $created = $true
    $env:JAVA_HOME = $JavaHome
    $env:PERMISSIONS_ACCEPTANCE_URL = "jdbc:postgresql://${taskHost}:${taskPort}/$taskDatabase"
    $env:PERMISSIONS_ACCEPTANCE_USER = $settings['spring.datasource.username']
    $env:PERMISSIONS_ACCEPTANCE_PASSWORD = $settings['spring.datasource.password']
    if ($Browser) {
        & "$PSScriptRoot/run-permissions-z6-browser.ps1" -JavaHome $JavaHome
        return
    }
    $taskOutput = Join-Path $taskRoot 'outputs/permissions-z'
    New-Item -ItemType Directory -Force -Path $taskOutput | Out-Null
    $agent = @(Get-ChildItem -LiteralPath "$taskOutput/deps" -Filter 'mockito-core-*.jar' -Recurse)[0].FullName.Replace('\','/')
    $ErrorActionPreference = 'Continue'
    & $MavenCommand -o test "-DargLine=-javaagent:$agent" ("-Dtest=" + $Tests) *> "$taskOutput/$LogName"
    $taskExit = $LASTEXITCODE
    $ErrorActionPreference = 'Stop'
    if ($taskExit -ne 0) { throw "PostgreSQL acceptance failed; inspect outputs/permissions-z/$LogName" }
} finally {
    try {
        if ($created) {
            & $psql -h $taskHost -p $taskPort -U $settings['spring.datasource.username'] -d postgres -w -X -v ON_ERROR_STOP=1 -c "DROP DATABASE $taskDatabase WITH (FORCE)"
            if ($LASTEXITCODE -ne 0) { throw "Could not remove temporary database $taskDatabase" }
        }
    } finally {
        foreach ($name in $environmentNames) { [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process') }
        Pop-Location
    }
}
