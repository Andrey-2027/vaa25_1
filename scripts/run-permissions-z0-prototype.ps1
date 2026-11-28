[CmdletBinding()]
param(
    [string]$JavaHome = 'C:/Program Files/Axiom/AxiomJDK-21',
    [string]$NodeFolder = 'C:/Program Files/nodejs',
    [switch]$PrepareOnly
)

# Isolated synthetic Z0/Z1 browser fixtures. Run run-permissions.ps1 -Stage Z first.
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$prototypeRoot = Split-Path -Parent $PSScriptRoot
$prototypeOutput = Join-Path $prototypeRoot 'outputs/permissions-z'
$prototypeArgs = Join-Path $prototypeOutput 'compile-tests.args'
if (!(Test-Path -LiteralPath $prototypeArgs)) { throw 'Run scripts/run-permissions.ps1 -Stage Z first.' }
$prototypeLines = Get-Content -LiteralPath $prototypeArgs
$prototypeCp = $prototypeLines[[Array]::IndexOf($prototypeLines, '-cp') + 1].Trim('"')
$prototypeClasses = $prototypeLines[[Array]::IndexOf($prototypeLines, '-d') + 1].Trim('"')
if (!(Test-Path -LiteralPath (Join-Path $prototypeClasses 'org/ip/probe/permissionsz0/PermissionsZ0Application.class'))) {
    throw 'Prototype is not compiled; finish the Z gate first.'
}
$prototypeRuntime = $prototypeClasses + ';' + $prototypeCp + ';src/main/resources'
$prototypeMockito = $prototypeCp -split ';' | Where-Object { (Split-Path -Leaf $_) -match '^mockito-core-[\d.]+\.jar$' } | Select-Object -First 1
if (!$prototypeMockito) { throw 'Mockito startup agent is missing from the fixture classpath.' }
$prototypeArguments = @('-Dfile.encoding=UTF-8', ('"-javaagent:' + $prototypeMockito + '"'), '-cp', ('"' + $prototypeRuntime + '"'),
    'org.ip.probe.permissionsz0.PermissionsZ0Application',
    ('"--vaadin.nodeFolder=' + $NodeFolder + '"'), '--vaadin.frontend.hotdeploy=true')
$prototypeRunArgs = Join-Path $prototypeOutput 'prototype.args'
[IO.File]::WriteAllLines($prototypeRunArgs, [string[]]$prototypeArguments, [Text.UTF8Encoding]::new($false))
if ($PrepareOnly) { return }
$prototypePreviousPath = $env:PATH
Push-Location -LiteralPath $prototypeRoot
try {
    $env:PATH = (Join-Path $prototypeRoot 'node_modules/.bin') + ';' + $NodeFolder + ';' + $prototypePreviousPath
    Write-Host 'Z0 prototype: http://127.0.0.1:8087/permissions-z0 (Ctrl+C to stop). No DB.'
    Write-Host 'Z1 shell preview: http://127.0.0.1:8087/permissions-z1'
    & (Join-Path $JavaHome 'bin/java.exe') ('@' + $prototypeRunArgs)
    if ($LASTEXITCODE -ne 0) { throw "Prototype exited with code $LASTEXITCODE" }
} finally {
    $env:PATH = $prototypePreviousPath
    Pop-Location
}
