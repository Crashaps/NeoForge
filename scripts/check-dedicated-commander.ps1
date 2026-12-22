# Requires PowerShell 7 and a matching Windows NeoForge release bundle.
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [string]$Jdk,
    [Parameter(Mandatory)]
    [string]$Installation,
    [ValidateRange(1024, 65535)]
    [int]$Port = 36798,
    [ValidateSet(2, 4)]
    [int]$Players = 2,
    [switch]$StockClients,
    [string]$ForgeSource = (Join-Path $PSScriptRoot '../../forge-cloud-engine')
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path $PSScriptRoot -Parent
$bundle = (Resolve-Path -LiteralPath $Installation).Path
$java = (Resolve-Path -LiteralPath (Join-Path $Jdk 'bin/java.exe')).Path
$app = Join-Path $bundle 'app'
$runId = [guid]::NewGuid().ToString('N')
$run = Join-Path $repo "target/dedicated-commander/$runId"
$profile = Join-Path $run 'server-profile'
Write-Host "Check files: $run"
& (Join-Path $PSScriptRoot 'build-dedicated-room.ps1') -Jdk $Jdk -Installation $bundle `
    -ForgeSource $ForgeSource -OutputDirectory $run -LegacyLoopback
$build = Get-Content -LiteralPath (Join-Path $run 'room-build.json') -Raw | ConvertFrom-Json
New-Item -ItemType Directory -Path $profile | Out-Null

$start = [Diagnostics.ProcessStartInfo]::new($java)
$start.WorkingDirectory = $run
$start.UseShellExecute = $false
$start.CreateNoWindow = $true
$start.Environment['APPDATA'] = Join-Path $profile 'appdata'
$start.Environment['LOCALAPPDATA'] = Join-Path $profile 'localappdata'
$start.Environment['USERPROFILE'] = $profile
$start.ArgumentList.Add('-Xmx2g')
$start.ArgumentList.Add('-Djava.awt.headless=true')
$start.ArgumentList.Add('-Dfile.encoding=UTF-8')
$start.ArgumentList.Add("-Duser.home=$profile")
$start.ArgumentList.Add("-Dforge.assetsDir=$($build.assets)/")
foreach ($package in @('util', 'lang', 'lang.reflect', 'text', 'util.concurrent', 'math', 'net')) {
    $start.ArgumentList.Add("--add-opens=java.base/java.$package=ALL-UNNAMED")
}
$classPath = $build.classPath
foreach ($arg in @('-cp', $classPath, 'forge.neo.NeoMain', 'dedicatedcommandercheck',
        '--loopback-sandbox', "--port=$Port", "--profile=$profile", "--players=$Players")) {
    $start.ArgumentList.Add($arg)
}
if ($StockClients) { $start.ArgumentList.Add("--stock-app=$app") }
$process = [Diagnostics.Process]::Start($start)
try {
    $timeoutSeconds = 90 * $Players + 180
    if (!$process.WaitForExit($timeoutSeconds * 1000)) {
        $process.Kill($true)
        $process.WaitForExit()
        throw "Dedicated Commander check exceeded $timeoutSeconds seconds. See $run."
    }
    if ($process.ExitCode -ne 0) { throw "Dedicated Commander check failed (exit $($process.ExitCode)). See $run." }
} finally {
    $process.Dispose()
}
