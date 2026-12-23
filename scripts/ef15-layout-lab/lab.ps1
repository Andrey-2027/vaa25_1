[CmdletBinding()]
param(
    [switch]$Run,
    [switch]$Check,
    [switch]$Split,
    [string]$ClasspathFile,
    [string]$Jdk = 'C:\Program Files\Axiom\AxiomJDK-21'
)

# Default action is offline compilation only. Never boot Spring during preparation.
$ErrorActionPreference = 'Stop'
if ($Run -and $Check) { throw 'Use -Check or -Run separately' }
if ($Split -and $Check) { throw 'Use -Split -Run and check/lg05/check.py for the browser checks' }
$root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$build = Join-Path $root 'target/ef15-layout-lab'
if (!$ClasspathFile) {
    $ClasspathFile = Join-Path $build 'dependencies.txt'
    if (!(Test-Path -LiteralPath $ClasspathFile)) { $ClasspathFile = Join-Path $root 'work/ef1-07-20261217/classpath.txt' }
}
if (!(Test-Path -LiteralPath $ClasspathFile)) { throw "Missing dependency classpath: $ClasspathFile" }
$cp = (Get-Content -LiteralPath $ClasspathFile -Encoding utf8 -Raw).Trim().Split(';')
# Never reuse the previous harness, application snapshot, test classes or test resources.
$cp = @($cp | Where-Object { $_ -and $_ -notmatch '[\\/](work[\\/]|test-classes$|test[\\/]resources$)' })
$app = Join-Path $root 'target/classes'
$platform = Join-Path $root 'platform-vaadin/target/classes'
$java = Join-Path $Jdk 'bin/java.exe'
$javac = Join-Path $Jdk 'bin/javac.exe'
foreach ($path in @($javac,$java,"$app/org/ip/Application.class","$app/org/ip/views/preferences/DensityJs.class",
    "$app/org/ip/views/forms/PrdSpecItemForm.class","$platform/org/ipro/form/DialogForm.class",
    "$app/META-INF/VAADIN/config/stats.json") + $cp) {
    if (!(Test-Path -LiteralPath $path)) { throw "Missing build input: $path" }
}
$classes = Join-Path $build $(if ($Split) { 'split-classes' } else { 'classes' })
New-Item -ItemType Directory -Force -Path $classes | Out-Null
$classpath = (@($app, $platform) + $cp | Select-Object -Unique) -join ';'
function Write-LayoutLabArguments([string]$fileName, [string[]]$values) {
    $quoted = @($values | ForEach-Object { '"' + $_.Replace('\','/').Replace('"','\"') + '"' })
    [IO.File]::WriteAllLines((Join-Path $build $fileName), $quoted, [Text.UTF8Encoding]::new($false))
}
$sources = @(Get-ChildItem -LiteralPath $PSScriptRoot -Filter '*.java' -File | ForEach-Object { $_.FullName })
if ($Split) {
    $sources = @('LayoutLab.java','LabData.java','LabDensity.java','check/lg05/SplitSample.java',
        'check/lg05/SplitCheckView.java' | ForEach-Object { Join-Path $PSScriptRoot $_ })
    $sources += Join-Path $root 'platform-vaadin/src/main/java/org/ipro/form/builtin/ResizableSplit.java'
    $classpath = (Join-Path $root 'platform-vaadin/src/main/resources') + ';' + $classpath
}
Write-LayoutLabArguments 'compile.args' (@('--release','21','-encoding','UTF-8','-proc:none','-Xlint:unchecked',
    '-Werror','-cp',$classpath,'-d',$classes) + $sources)
Push-Location $root
try {
    & $javac '-J-Duser.language=en' ('@' + (Join-Path $build 'compile.args'))
    if ($LASTEXITCODE -ne 0) { throw "Layout lab compile failed (exit $LASTEXITCODE)" }
    foreach ($asset in 'layout-lab.properties','layout-lab.css','measure.js') {
        Copy-Item -LiteralPath (Join-Path $PSScriptRoot $asset) -Destination $classes -Force
    }
    Write-LayoutLabArguments 'run.args' @('-Dfile.encoding=UTF-8','-Xmx1500m','-cp',"$classes;$classpath",'org.ip.lg00.LayoutLab')
    Write-Output "Layout lab: compiled $($sources.Count) Java files into $classes"
    if ($Split) { Write-Output 'LG-05: http://127.0.0.1:18185/test/lg05' }
    Write-Output "Dependencies: $ClasspathFile"
    Write-Output "Frontend stats.json SHA256: $((Get-FileHash -LiteralPath "$app/META-INF/VAADIN/config/stats.json").Hash)"
    if ($Check) {
        $tests = Join-Path $build 'check'
        New-Item -ItemType Directory -Force -Path $tests | Out-Null
        $mockito = $cp | Where-Object { $_ -match 'mockito-core-[\d.]+\.jar$' } | Select-Object -First 1
        if (!$mockito) { throw 'Component checks require mockito-core on the test classpath' }
        Write-LayoutLabArguments 'check-compile.args' @('--release','21','-encoding','UTF-8','-proc:none',
            '-Xlint:unchecked','-Werror','-cp',"$classes;$classpath",'-d',$tests,(Join-Path $PSScriptRoot 'check/LayoutLabCheck.java'))
        & $javac '-J-Duser.language=en' ('@' + (Join-Path $build 'check-compile.args'))
        if ($LASTEXITCODE -ne 0) { throw 'Component check compilation failed' }
        Write-LayoutLabArguments 'check.args' @('-ea',"-javaagent:$mockito",'-cp',"$tests;$classes;$classpath",'org.ip.lg00.LayoutLabCheck')
        & $java ('@' + (Join-Path $build 'check.args'))
        if ($LASTEXITCODE -ne 0) { throw 'Component checks failed' }
    } elseif ($Run) {
        & $java ('@' + (Join-Path $build 'run.args'))
        if ($LASTEXITCODE -ne 0) { throw "Layout lab stopped (exit $LASTEXITCODE)" }
    } else {
        Write-Output 'Compile only. Spring and browser were not started.'
    }
} finally {
    Pop-Location
}
