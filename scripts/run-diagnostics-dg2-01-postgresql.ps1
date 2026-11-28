[CmdletBinding()]
param(
    [string]$MavenCommand = 'C:\Program Files\JetBrains\IntelliJ IDEA Community Edition 2025.2.3\plugins\maven\lib\maven3\bin\mvn.cmd',
    [string]$JavaHome = 'C:\Program Files\Axiom\AxiomJDK-21',
    [ValidatePattern('^work/diagnostics-dg2-[a-z0-9-]+$')]
    [string]$OutputDirectory = 'work/diagnostics-dg2-01'
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$taskRoot = Split-Path -Parent $PSScriptRoot
$taskSettings = @{}
Get-Content -LiteralPath (Join-Path $taskRoot 'config/application-local.properties') | ForEach-Object {
    if ($_ -match '^([^#=]+)=(.*)$') { $taskSettings[$matches[1].Trim()] = $matches[2].Trim() }
}
if ($taskSettings['spring.datasource.url'] -notmatch '^jdbc:postgresql://(localhost|127\.0\.0\.1):(\d+)/[A-Za-z0-9_]+$') {
    throw 'Only a local PostgreSQL test server is allowed.'
}
$taskHost = $matches[1]
$taskPort = $matches[2]
$taskDatabase = 'diagnostics_dg201_' + (Get-Date -Format 'yyyyMMdd') + '_' + [Guid]::NewGuid().ToString('N').Substring(0, 8)
if ($taskDatabase -notmatch '^diagnostics_dg201_[0-9]{8}_[a-f0-9]{8}$') { throw 'Unsafe test database name.' }
$taskPsql = 'C:/Program Files/PostgreSQL/17/bin/psql.exe'
$taskEnvironment = @('PGPASSWORD', 'JAVA_HOME', 'DIAGNOSTICS_TEST_DATABASE_URL', 'DIAGNOSTICS_TEST_DATABASE_USER', 'DIAGNOSTICS_TEST_DATABASE_PASSWORD')
$taskPrevious = @{}
foreach ($taskName in $taskEnvironment) { $taskPrevious[$taskName] = [Environment]::GetEnvironmentVariable($taskName, 'Process') }
$taskCreated = $false
Push-Location -LiteralPath $taskRoot
try {
    $env:PGPASSWORD = $taskSettings['spring.datasource.password']
    & $taskPsql -h $taskHost -p $taskPort -U $taskSettings['spring.datasource.username'] -d postgres -w -X -v ON_ERROR_STOP=1 -c "CREATE DATABASE $taskDatabase"
    if ($LASTEXITCODE -ne 0) { throw 'Temporary test database creation failed.' }
    $taskCreated = $true
    $env:JAVA_HOME = $JavaHome
    $env:DIAGNOSTICS_TEST_DATABASE_URL = "jdbc:postgresql://${taskHost}:${taskPort}/$taskDatabase"
    $env:DIAGNOSTICS_TEST_DATABASE_USER = $taskSettings['spring.datasource.username']
    $env:DIAGNOSTICS_TEST_DATABASE_PASSWORD = $taskSettings['spring.datasource.password']
    $taskOutput = Join-Path $taskRoot $OutputDirectory
    New-Item -ItemType Directory -Force -Path $taskOutput | Out-Null
    $taskLog = Join-Path $taskOutput 'persistence-postgresql.log'
    & $MavenCommand -o test '-Dtest=OperationDetailsPersistenceIT,JdbcIntervalsPersistenceIT' '-DargLine=-javaagent:C:/Users/strim/.m2/repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar' *> $taskLog
    if ($LASTEXITCODE -ne 0) { throw "Persistence tests failed; inspect $taskLog" }
    Get-Content -LiteralPath $taskLog -Tail 22
} finally {
    try {
        if ($taskCreated) {
            & $taskPsql -h $taskHost -p $taskPort -U $taskSettings['spring.datasource.username'] -d postgres -w -X -v ON_ERROR_STOP=1 -c "DROP DATABASE $taskDatabase WITH (FORCE)"
            if ($LASTEXITCODE -ne 0) { throw "Could not remove temporary test database $taskDatabase" }
        }
    } finally {
        foreach ($taskName in $taskEnvironment) { [Environment]::SetEnvironmentVariable($taskName, $taskPrevious[$taskName], 'Process') }
        Pop-Location
    }
}
