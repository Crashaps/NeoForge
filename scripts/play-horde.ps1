[CmdletBinding()]
param(
    [string]$Jdk = 'C:\Tools\GameMashup\jdk-21.0.12.1+1',
    [string]$Installation = 'C:\Users\Crash\Downloads\neo-forge-win64\NeoForge',
    [switch]$CopyInstalledDecks,
    [switch]$PrepareOnly
)
$ErrorActionPreference = 'Stop'
# ProcessStartInfo.ArgumentList is absent in Windows PowerShell 5.1. Quote for
# Windows' native argument parser there; UseShellExecute=false never invokes a shell.
function ConvertTo-HordeNativeArgument {
    param([AllowEmptyString()][string]$Value)
    $escaped = [regex]::Replace($Value, '(\\*)"', '$1$1\"')
    $escaped = [regex]::Replace($escaped, '(\\+)$', '$1$1')
    return '"' + $escaped + '"'
}
$repo = Split-Path $PSScriptRoot -Parent
$output = Join-Path $repo 'target/horde'
$jar = Join-Path $output 'neo-horde.jar'
$manifestPath = Join-Path $output 'build-manifest.json'
if (!(Test-Path -LiteralPath $jar) -or !(Test-Path -LiteralPath $manifestPath)) { throw 'Run scripts/build-horde.ps1 first' }
$manifest = Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json
if ((Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash -ne $manifest.jarSha256) { throw 'Staged jar differs from build manifest; rebuild first' }
$installedJars = @(Get-ChildItem -LiteralPath (Join-Path $Installation 'app') -Filter '*.jar')
if ($installedJars.Count -ne $manifest.dependencies.Count) { throw 'Installed dependency set changed; rebuild against this installation' }
foreach ($dependency in $manifest.dependencies) {
    $path = Join-Path (Join-Path $Installation 'app') $dependency.name
    if (!(Test-Path -LiteralPath $path) -or (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash -ne $dependency.sha256) {
        throw "Installed dependency differs from build baseline: $($dependency.name); rebuild first"
    }
}
$java = Join-Path $Jdk 'bin/javaw.exe'
if (!(Test-Path -LiteralPath $java)) { throw "Missing Java runtime: $java" }
$assets = Join-Path $output 'play-assets'
$profile = Join-Path $output 'play-profile'
New-Item -ItemType Directory -Force $assets, $profile | Out-Null
# A private resource copy keeps NeoPortable's profile writes away from the installation.
& robocopy (Join-Path $Installation 'res') (Join-Path $assets 'res') /E /XO /R:1 /W:1 /NFL /NDL /NJH /NJS /NP /XD adventure | Out-Null
if ($LASTEXITCODE -ge 8) { throw "Resource copy failed (robocopy exit $LASTEXITCODE)" }
if ($CopyInstalledDecks) {
    $installedDecks = Join-Path $Installation 'datos/decks'
    if (!(Test-Path -LiteralPath $installedDecks)) { throw "No installed portable deck folder: $installedDecks" }
    & robocopy $installedDecks (Join-Path $profile 'decks') /E /XC /XN /XO /R:1 /W:1 /NFL /NDL /NJH /NJS /NP | Out-Null
    if ($LASTEXITCODE -ge 8) { throw "Deck copy failed (robocopy exit $LASTEXITCODE)" }
}
$start = [System.Diagnostics.ProcessStartInfo]::new()
$start.FileName = $java
$start.WorkingDirectory = $output
$start.UseShellExecute = $false
$start.CreateNoWindow = $true
$javaArguments = @('-Xmx3g', '-Dfile.encoding=UTF-8', "-Duser.home=$profile", "-Dneo.dataDir=$profile", "-Dforge.assetsDir=$assets/", '-cp', "$jar;$(Join-Path $Installation 'app/*')", 'forge.neo.NeoMain', 'ui')
if ($PSVersionTable.PSVersion.Major -ge 7) {
    foreach ($arg in $javaArguments) { $start.ArgumentList.Add($arg) }
} else {
    $start.Arguments = ($javaArguments | ForEach-Object { ConvertTo-HordeNativeArgument $_ }) -join ' '
}
$start.EnvironmentVariables['APPDATA'] = Join-Path $profile 'appdata'
$start.EnvironmentVariables['LOCALAPPDATA'] = Join-Path $profile 'localappdata'
$start.EnvironmentVariables['USERPROFILE'] = $profile
Write-Host "Validated staged NeoForge $($manifest.neoVersion), Forge $($manifest.forgeVersion), built $($manifest.builtAt) UTC"
Write-Host "Private data: $profile"
if ($PrepareOnly) { Write-Host 'Prepared and validated; no application process started'; return }
$process = [System.Diagnostics.Process]::Start($start)
Write-Host "Started staged Horde build (PID $($process.Id)). Log: $profile/neo/neo.log"
