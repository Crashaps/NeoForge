[CmdletBinding()]
param(
    [string]$Jdk = 'C:\Tools\GameMashup\jdk-21.0.12.1+1',
    [string]$Installation = 'C:\Users\Crash\Downloads\neo-forge-win64\NeoForge',
    [string]$OutputDirectory,
    [switch]$SkipBuild,
    [switch]$Eldrazi,
    [switch]$Classic,
    [switch]$Network,
    [switch]$LocalMatch
)
$ErrorActionPreference = 'Stop'
if ($Network -and $LocalMatch) { throw 'Choose either -Network or -LocalMatch' }
if ($Eldrazi -and $Classic) { throw 'Choose either -Eldrazi or -Classic' }

$repo = Split-Path $PSScriptRoot -Parent
$output = if ($OutputDirectory) { [IO.Path]::GetFullPath($OutputDirectory) } else { Join-Path $repo 'target/horde' }
$classes = Join-Path $output 'classes'
$testClasses = Join-Path $output 'test-classes'
$assets = Join-Path $output 'assets'
$profile = Join-Path $output 'profile'
if (!$SkipBuild) { & (Join-Path $PSScriptRoot 'build-horde.ps1') -Jdk $Jdk -Installation $Installation -OutputDirectory $output }
New-Item -ItemType Directory -Force $testClasses, $assets, $profile | Out-Null
# Copies only: never make or recursively remove links into the installed game.
& robocopy (Join-Path $Installation 'res') (Join-Path $assets 'res') /E /XO /R:1 /W:1 /NFL /NDL /NJH /NJS /NP /XD adventure music sound | Out-Null
if ($LASTEXITCODE -ge 8) { throw "Resource copy failed (robocopy exit $LASTEXITCODE)" }
$profilePath = $profile.Replace('\', '/')
@"
userDir=$profilePath/data
cacheDir=$profilePath/cache
cardPicsDir=$profilePath/cache/pics/cards
decksDir=$profilePath/data/decks
"@ | Set-Content -LiteralPath (Join-Path $assets 'forge.profile.properties') -Encoding ascii
$tests = @(Get-ChildItem -LiteralPath (Join-Path $repo 'forge-gui-neo/src/test/java') -Filter '*.java' -Recurse | Sort-Object FullName)
if ($tests.Count -eq 0) { throw 'No horde test sources found' }
$sourceList = Join-Path $output 'test-sources.txt'
$tests | ForEach-Object { '"' + $_.FullName.Replace('\', '/') + '"' } | Set-Content -LiteralPath $sourceList -Encoding utf8
$classPath = "$classes;$testClasses;$(Join-Path $Installation 'app/*')"
& (Join-Path $Jdk 'bin/javac.exe') --release 17 -encoding UTF-8 -cp $classPath -d $testClasses "@$sourceList"
if ($LASTEXITCODE -ne 0) { throw "Test compilation failed (exit $LASTEXITCODE)" }


function Invoke-HordeCheck([string]$MainClass, [string]$LogPrefix, [int]$TimeoutMs) {
    $start = [System.Diagnostics.ProcessStartInfo]::new()
    $start.FileName = Join-Path $Jdk 'bin/java.exe'
    $start.WorkingDirectory = $output
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    foreach ($arg in @('-Xmx3g', '--add-opens', 'java.base/java.util=ALL-UNNAMED', '-Djava.awt.headless=true', '-Dfile.encoding=UTF-8', "-Duser.home=$profile", "-Dforge.assetsDir=$assets/", '-cp', $classPath, $MainClass)) {
        $start.ArgumentList.Add($arg)
    }
    $start.Environment['APPDATA'] = Join-Path $profile 'appdata'
    $start.Environment['LOCALAPPDATA'] = Join-Path $profile 'localappdata'
    $start.Environment['USERPROFILE'] = $profile
    $process = [System.Diagnostics.Process]::Start($start)
    try {
        $stdoutTask = $process.StandardOutput.ReadToEndAsync()
        $stderrTask = $process.StandardError.ReadToEndAsync()
        $timedOut = !$process.WaitForExit($TimeoutMs)
        if ($timedOut -and !$process.HasExited) { $process.Kill($true) }
        $stdout = $stdoutTask.GetAwaiter().GetResult()
        $stderr = $stderrTask.GetAwaiter().GetResult()
        $process.WaitForExit()
        $exitCode = $process.ExitCode
    } finally {
        $process.Dispose()
    }
    $stdoutPath = Join-Path $output "$LogPrefix.stdout.log"
    $stderrPath = Join-Path $output "$LogPrefix.stderr.log"
    $stdout | Set-Content -LiteralPath $stdoutPath -Encoding utf8
    $stderr | Set-Content -LiteralPath $stderrPath -Encoding utf8
    if ($timedOut -or $exitCode -ne 0) {
        ($stdout -split '\r?\n' | Select-Object -Last 40) | ForEach-Object { Write-Host $_ }
        ($stderr -split '\r?\n' | Select-Object -Last 60) | ForEach-Object { Write-Host $_ }
        $failure = if ($timedOut) { "exceeded $($TimeoutMs / 1000) seconds" } else { "failed (exit $exitCode)" }
        throw "$MainClass $failure. See $stdoutPath and $stderrPath"
    }
    ($stdout -split '\r?\n' | Where-Object { $_ -match '^PASS ' }) | ForEach-Object { Write-Host $_ }
    Write-Host "Full output: $stdoutPath and $stderrPath"
}

$mainClass = if ($Classic -and $Network) { 'forge.neo.net.ClassicLobbyNetworkTest' }
             elseif ($Classic -and $LocalMatch) { 'forge.neo.match.ClassicLocalMatchTest' }
             elseif ($Classic) { 'forge.neo.horde.ClassicEngineTest' }
             elseif ($Eldrazi -and $Network) { 'forge.neo.net.EldraziLobbyNetworkTest' }
             elseif ($Eldrazi -and $LocalMatch) { 'forge.neo.match.EldraziLocalMatchTest' }
             elseif ($Eldrazi) { 'forge.neo.horde.EldraziEngineTest' }
             elseif ($Network) { 'forge.neo.net.HordeLobbyNetworkTest' }
             elseif ($LocalMatch) { 'forge.neo.match.HordeLocalMatchTest' }
             else { 'forge.neo.horde.HordeEngineTest' }
$deadline = if ($Network) { 360000 } else { 240000 }
$logPrefix = if ($Network) { 'network' } elseif ($LocalMatch) { 'local' } else { 'test' }
if ($Eldrazi) { $logPrefix = "eldrazi-$logPrefix" }
if ($Classic) { $logPrefix = "classic-$logPrefix" }
Invoke-HordeCheck $mainClass $logPrefix $deadline
if (!$Classic -and !$Eldrazi -and !$Network -and !$LocalMatch) {
    Invoke-HordeCheck 'forge.neo.HordeSettingsTest' 'difficulty-settings' $deadline
    Invoke-HordeCheck 'forge.neo.ui.HordeSetupControlsTest' 'difficulty-ui' $deadline
    Invoke-HordeCheck 'forge.neo.match.HordeDifficultyLocalMatchTest' 'difficulty-local' $deadline
}
