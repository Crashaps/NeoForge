# Builds the dedicated room against a matching release without modifying its JARs.
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [string]$Jdk,
    [Parameter(Mandatory)]
    [string]$Installation,
    [Parameter(Mandatory)]
    [string]$ForgeSource,
    [Parameter(Mandatory)]
    [string]$OutputDirectory,
    [switch]$LegacyLoopback,
    [switch]$PortableBundle
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path $PSScriptRoot -Parent
$module = Join-Path $repo 'forge-gui-neo'
$installationPath = (Resolve-Path -LiteralPath $Installation).Path
$forgePath = (Resolve-Path -LiteralPath $ForgeSource).Path
$javac = (Resolve-Path -LiteralPath (Join-Path $Jdk 'bin/javac.exe')).Path
$app = Join-Path $installationPath 'app'
if (!(Test-Path -LiteralPath (Join-Path $app 'neo.jar'))) {
    $app = Join-Path $installationPath 'lib/app'
}
$output = [IO.Path]::GetFullPath($OutputDirectory)
if ((Test-Path -LiteralPath $output) -and (Get-ChildItem -LiteralPath $output -Force | Select-Object -First 1)) {
    throw 'Choose an empty build output directory.'
}

$workflow = Get-Content -LiteralPath (Join-Path $repo '.github/workflows/linux.yml') -Raw
$pin = [regex]::Match($workflow, '(?m)^\s+FORGE_REF:\s+([a-f0-9]{40})\s*$').Groups[1].Value
if (!$pin) { throw 'Cannot read the pinned Card-Forge revision.' }
& git -C $forgePath merge-base --is-ancestor $pin HEAD
if ($LASTEXITCODE -ne 0) { throw 'ForgeSource must contain the pinned Card-Forge revision.' }

$pom = [xml](Get-Content -LiteralPath (Join-Path $module 'pom.xml') -Raw)
$version = [string]$pom.project.properties.'neo.version'
$stockJar = [IO.Compression.ZipFile]::OpenRead((Join-Path $app 'neo.jar'))
try {
    $entry = $stockJar.GetEntry('forge/neo/build.properties')
    if (!$entry) { throw 'Release JAR is missing its build metadata.' }
    $reader = [IO.StreamReader]::new($entry.Open())
    try { $buildProperties = $reader.ReadToEnd() } finally { $reader.Dispose() }
} finally {
    $stockJar.Dispose()
}
if ($buildProperties -notmatch ('(?m)^neoVersion=' + [regex]::Escape($version) + '\r?$')) {
    throw "Use the matching NeoForge $version release as -Installation."
}

$pathspec = 'forge-gui/src/main/java'
$changes = @(& git -C $forgePath diff --name-only --diff-filter=AMR $pin -- $pathspec)
if ($LASTEXITCODE -ne 0) { throw 'Could not read the changed Forge sources.' }
$added = @(& git -C $forgePath ls-files --others --exclude-standard -- $pathspec)
if ($LASTEXITCODE -ne 0) { throw 'Could not read the new Forge sources.' }
$engineSources = @($changes + $added | Where-Object { $_ -like '*.java' } | Sort-Object -Unique |
    ForEach-Object { (Resolve-Path -LiteralPath (Join-Path $forgePath $_)).Path })
if ($engineSources.Count -eq 0) {
    throw 'ForgeSource is missing the dedicated transport changes.'
}

$classes = Join-Path $output 'classes'
$assets = Join-Path $output 'assets'
New-Item -ItemType Directory -Force -Path $classes, $assets | Out-Null
if ($LegacyLoopback) {
    # The stock compatibility check uses the legacy protocol on loopback.
    $serverSource = Join-Path $forgePath 'forge-gui/src/main/java/forge/gamemodes/net/server/FServerManager.java'
    $manager = Get-Content -LiteralPath $serverSource -Raw
    $wildcard = 'startListener(new InetSocketAddress(port), null, null, startUPnP);'
    if ([regex]::Matches($manager, [regex]::Escape($wildcard)).Count -ne 1) {
        throw 'The legacy listener no longer matches the expected bind.'
    }
    $loopbackSource = Join-Path $output 'FServerManager.java'
    $manager.Replace($wildcard, 'startListener(new InetSocketAddress("127.0.0.1", port), null, null, false);') |
        Set-Content -LiteralPath $loopbackSource -Encoding utf8NoBOM
    $engineSources = @($engineSources | Where-Object { $_ -ne $serverSource }) + $loopbackSource
}
$sources = Join-Path $output 'sources.txt'
$neoSources = @(Get-ChildItem -LiteralPath (Join-Path $module 'src/main/java') -Filter '*.java' -Recurse |
    Select-Object -ExpandProperty FullName)
$engineSources + $neoSources |
    ForEach-Object { '"' + $_.Replace('\', '/') + '"' } |
    Set-Content -LiteralPath $sources -Encoding utf8NoBOM
& $javac --release 17 -encoding UTF-8 -cp (Join-Path $app '*') -d $classes "@$sources"
if ($LASTEXITCODE -ne 0) { throw "Compilation failed (exit $LASTEXITCODE)." }

& robocopy (Join-Path $installationPath 'res') (Join-Path $assets 'res') /E /R:1 /W:1 /NFL /NDL /NJH /NJS /NP /XD music sound adventure | Out-Null
if ($LASTEXITCODE -ge 8) { throw "Resource copy failed (robocopy exit $LASTEXITCODE)." }

$manifest = [ordered]@{
    neoVersion = $version
    forgeRevision = $pin
    assets = $assets
}
if ($PortableBundle) {
    $neoRevision = & git -C $repo rev-parse HEAD
    if ($LASTEXITCODE -ne 0) { throw 'Could not read the NeoForge source revision.' }
    $appOutput = Join-Path $output 'app'
    New-Item -ItemType Directory -Path $appOutput | Out-Null
    Get-ChildItem -LiteralPath $app -Filter '*.jar' -File | Copy-Item -Destination $appOutput
    Copy-Item -LiteralPath (Join-Path $module 'src/main/resources') -Destination $output -Recurse
    foreach ($notice in @('LICENSE-GPL3.txt', 'AVISOS.txt')) {
        $path = Join-Path $installationPath $notice
        if (Test-Path -LiteralPath $path) { Copy-Item -LiteralPath $path -Destination $output }
    }
    $manifest.neoRevision = $neoRevision
    $manifest.releaseJarSha256 = (Get-FileHash -LiteralPath (Join-Path $app 'neo.jar') -Algorithm SHA256).Hash.ToLowerInvariant()
    $sourceFingerprints = foreach ($source in ($engineSources + $neoSources)) {
        $base = if ($source.StartsWith("$forgePath$([IO.Path]::DirectorySeparatorChar)", [StringComparison]::OrdinalIgnoreCase)) {
            $forgePath
        } else {
            $repo
        }
        $relative = [IO.Path]::GetRelativePath($base, $source).Replace('\', '/')
        $hash = (Get-FileHash -LiteralPath $source -Algorithm SHA256).Hash.ToLowerInvariant()
        "$relative $hash"
    }
    $fingerprintBytes = [Text.Encoding]::UTF8.GetBytes(($sourceFingerprints | Sort-Object) -join "`n")
    $manifest.sourceSha256 = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($fingerprintBytes)).ToLowerInvariant()
    $manifest.assets = 'assets'
    $manifest.classPathEntries = @('classes', 'resources', 'app/*')
} else {
    $manifest.classPath = "$classes;$(Join-Path $module 'src/main/resources');$(Join-Path $app '*')"
}
$manifest | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $output 'room-build.json') -Encoding utf8NoBOM
Write-Host "Dedicated room build: $output"
