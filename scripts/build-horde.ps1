[CmdletBinding()]
param(
    [string]$Jdk = 'C:\Tools\GameMashup\jdk-21.0.12.1+1',
    [string]$Installation = 'C:\Users\Crash\Downloads\neo-forge-win64\NeoForge',
    [string]$OutputDirectory
)
$ErrorActionPreference = 'Stop'
$repo = Split-Path $PSScriptRoot -Parent
$output = if ($OutputDirectory) { [IO.Path]::GetFullPath($OutputDirectory) } else { Join-Path $repo 'target/horde' }
$classes = Join-Path $output 'classes'
$javac = Join-Path $Jdk 'bin/javac.exe'
$stockJarPath = Join-Path $Installation 'app/neo.jar'
if (!(Test-Path -LiteralPath $javac)) { throw "Missing compiler: $javac" }
if (!(Test-Path -LiteralPath $stockJarPath)) { throw "Missing NeoForge app jars: $Installation" }
$pom = [xml](Get-Content -LiteralPath (Join-Path $repo 'forge-gui-neo/pom.xml') -Raw)
$neoVersion = [string]$pom.project.properties.'neo.version'
$stockJar = [IO.Compression.ZipFile]::OpenRead($stockJarPath)
try {
    $versionEntry = $stockJar.GetEntry('forge/neo/build.properties')
    if (!$versionEntry) { throw "Missing build metadata in $stockJarPath" }
    $versionReader = [IO.StreamReader]::new($versionEntry.Open())
    try { $stockMetadata = $versionReader.ReadToEnd() } finally { $versionReader.Dispose() }
    if ($stockMetadata -notmatch ('(?m)^neoVersion=' + [regex]::Escape($neoVersion) + '\r?$')) {
        throw "Use the NeoForge $neoVersion Windows bundle as -Installation."
    }
    # The official Windows build embeds these font resources outside the source tree.
    foreach ($name in @('NeoPT-Bold.ttf', 'NeoPT-OFL.txt')) {
        $entry = $stockJar.GetEntry("forge/neo/fonts/$name")
        if (!$entry) { continue }
        $fontDirectory = Join-Path $classes 'forge/neo/fonts'
        New-Item -ItemType Directory -Path $fontDirectory -Force | Out-Null
        [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, (Join-Path $fontDirectory $name), $true)
    }
} finally { $stockJar.Dispose() }
New-Item -ItemType Directory -Force $classes | Out-Null
$sources = @(Get-ChildItem -LiteralPath (Join-Path $repo 'forge-gui-neo/src/main/java') -Filter '*.java' -Recurse | Sort-Object FullName)
$sourceList = Join-Path $output 'main-sources.txt'
$sources | ForEach-Object { '"' + $_.FullName.Replace('\', '/') + '"' } | Set-Content -LiteralPath $sourceList -Encoding utf8
& $javac --release 17 -encoding UTF-8 -cp (Join-Path $Installation 'app/*') -d $classes "@$sourceList"
if ($LASTEXITCODE -ne 0) { throw "Production compilation failed (exit $LASTEXITCODE)" }
Copy-Item -Path (Join-Path $repo 'forge-gui-neo/src/main/resources/*') -Destination $classes -Recurse -Force
$engineJar = Get-ChildItem -LiteralPath (Join-Path $Installation 'app') -Filter 'forge-game-*.jar' | Select-Object -First 1
if (!$engineJar) { throw 'Installed forge-game engine jar not found' }
$forgeVersion = $engineJar.BaseName.Substring('forge-game-'.Length)
$buildDate = [DateTime]::UtcNow.ToString('yyyy-MM-dd')
@"
# Filtered by scripts/build-horde.ps1
neoVersion=$neoVersion
forgeVersion=$forgeVersion
builtAt=$buildDate
"@ | Set-Content -LiteralPath (Join-Path $classes 'forge/neo/build.properties') -Encoding ascii
$jarPath = Join-Path $output 'neo-horde.jar'
& (Join-Path $Jdk 'bin/jar.exe') --create --file $jarPath --main-class forge.neo.NeoMain -C $classes .
if ($LASTEXITCODE -ne 0) { throw "Horde jar packaging failed (exit $LASTEXITCODE)" }
$fingerprints = @(Get-ChildItem -LiteralPath (Join-Path $Installation 'app') -Filter '*.jar' | Sort-Object Name | ForEach-Object {
    [ordered]@{ name = $_.Name; sha256 = (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash }
})
[ordered]@{ neoVersion = $neoVersion; forgeVersion = $forgeVersion; builtAt = $buildDate; installation = [IO.Path]::GetFullPath($Installation); jarSha256 = (Get-FileHash -LiteralPath $jarPath -Algorithm SHA256).Hash; dependencies = $fingerprints } |
    ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $output 'build-manifest.json') -Encoding utf8
Write-Host "Compiled $($sources.Count) production Java sources into $classes"
Write-Host "Packaged $jarPath ($neoVersion / Forge $forgeVersion / $buildDate UTC)"
