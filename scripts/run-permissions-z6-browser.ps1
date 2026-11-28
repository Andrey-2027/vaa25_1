[CmdletBinding()]
param([string]$JavaHome = 'C:/Program Files/Axiom/AxiomJDK-21')
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
if (!$env:PERMISSIONS_ACCEPTANCE_URL -or $env:PERMISSIONS_ACCEPTANCE_URL -notmatch '^jdbc:postgresql://(localhost|127\.0\.0\.1):\d+/permissions_accept_[a-z0-9_]+$') {
    throw 'Run through run-permissions-z6-postgresql.ps1 -Browser'
}
$taskRoot = Split-Path -Parent $PSScriptRoot
$taskOutput = Join-Path $taskRoot 'outputs/permissions-z/browser-acceptance'
New-Item -ItemType Directory -Force -Path $taskOutput | Out-Null
$taskDependencies = (Get-Content -LiteralPath "$taskRoot/outputs/permissions-z/classpath.txt" -Raw).Trim()
$taskClasspath = "$taskRoot/target/classes;$taskRoot/src/main/resources;$taskDependencies"
$taskCompile = @('--release','21','-parameters','-encoding','UTF-8','-cp',('"'+$taskClasspath.Replace('\','/')+'"'),
    '-d',('"'+$taskOutput.Replace('\','/')+'"'),'scripts/permissions-z6/PermissionsAcceptanceApplication.java')
[IO.File]::WriteAllLines("$taskOutput/compile.args",[string[]]$taskCompile,[Text.UTF8Encoding]::new($false))
& "$JavaHome/bin/javac.exe" ("@$taskOutput/compile.args") *> "$taskOutput/compile.log"
if ($LASTEXITCODE -ne 0) { throw 'Acceptance application compilation failed' }
$taskRuntime = @('-Dfile.encoding=UTF-8','-cp',('"'+($taskOutput+';'+$taskClasspath).Replace('\','/')+'"'),
    'org.ip.probe.permissionsaccept.PermissionsAcceptanceApplication','--vaadin.launch-browser=false')
[IO.File]::WriteAllLines("$taskOutput/run.args",[string[]]$taskRuntime,[Text.UTF8Encoding]::new($false))
$taskPath = $env:PATH
try {
    $env:PATH = "$taskRoot/node_modules/.bin;C:/Program Files/nodejs;$taskPath"
    & "$JavaHome/bin/java.exe" ("@$taskOutput/run.args") *> "$taskOutput/server.log"
    if ($LASTEXITCODE -ne 0) { throw 'Acceptance application failed; inspect browser-acceptance/server.log' }
} finally { $env:PATH = $taskPath }
