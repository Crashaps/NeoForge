[CmdletBinding()]
param([Parameter(Position = 0)][string]$SourcePath)

$ErrorActionPreference = 'Stop'

function Get-PlainDirectory {
    param([string]$Path)
    $item = Get-Item -LiteralPath $Path -Force -ErrorAction SilentlyContinue
    if ($null -eq $item) {
        $item = [IO.Directory]::CreateDirectory($Path)
    }
    if (!$item.PSIsContainer -and !($item -is [IO.DirectoryInfo])) {
        throw "Expected a destination folder at '$Path'."
    }
    if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) {
        throw "The destination folder '$Path' is a link or junction."
    }
    return $item.FullName
}

function Copy-DeckFolder {
    param([string]$From, [string]$To, [hashtable]$Counts)
    foreach ($entry in Get-ChildItem -LiteralPath $From -Force) {
        if ($entry.Attributes -band [IO.FileAttributes]::ReparsePoint) { continue }
        $target = Join-Path $To $entry.Name
        if ($entry.PSIsContainer) {
            Copy-DeckFolder -From $entry.FullName -To (Get-PlainDirectory $target) -Counts $Counts
        } elseif ($entry.Extension -ieq '.dck') {
            if (Test-Path -LiteralPath $target) {
                $Counts.Skipped++
            } else {
                [IO.File]::Copy($entry.FullName, $target, $false)
                $Counts.Copied++
            }
        }
    }
}

try {
    if ([string]::IsNullOrWhiteSpace($SourcePath)) {
        $SourcePath = Read-Host 'Enter the old NeoForge folder or its decks folder'
    }
    if ([string]::IsNullOrWhiteSpace($SourcePath)) { throw 'Enter a source folder.' }
    $source = Get-Item -LiteralPath $SourcePath.Trim().Trim('"') -Force
    if (!$source.PSIsContainer -and $source.Name -ieq 'NeoForge.exe') {
        $source = Get-Item -LiteralPath $source.DirectoryName -Force
    }
    if (!$source.PSIsContainer) { throw 'Enter a NeoForge installation or a decks folder.' }

    $sourceDecks = if ($source.Name -ieq 'decks') {
        $source
    } else {
        foreach ($relative in @('datos\decks', 'decks')) {
            $candidate = Get-Item -LiteralPath (Join-Path $source.FullName $relative) -Force -ErrorAction SilentlyContinue
            if ($candidate -and $candidate.PSIsContainer) { $candidate; break }
        }
    }
    if (!$sourceDecks) {
        throw "No decks folder found in '$($source.FullName)'. Looked for datos\decks and decks."
    }

    $destination = Join-Path $PSScriptRoot 'datos\decks'
    $fromKey = $sourceDecks.FullName.TrimEnd('\') + '\'
    $toKey = $destination.TrimEnd('\') + '\'
    if ($fromKey.StartsWith($toKey, [StringComparison]::OrdinalIgnoreCase) -or
        $toKey.StartsWith($fromKey, [StringComparison]::OrdinalIgnoreCase)) {
        throw 'Choose a source deck folder from a different copy of NeoForge.'
    }
    if ($sourceDecks.Attributes -band [IO.FileAttributes]::ReparsePoint) {
        throw 'Enter the actual source deck folder for linked or junctioned decks.'
    }

    $data = Get-PlainDirectory (Join-Path $PSScriptRoot 'datos')
    $deckFolder = Get-PlainDirectory (Join-Path $data 'decks')
    $counts = @{ Copied = 0; Skipped = 0 }
    Copy-DeckFolder -From $sourceDecks.FullName -To $deckFolder -Counts $counts
    Write-Host "Copied $($counts.Copied) deck(s) to '$deckFolder'."
    if ($counts.Skipped) { Write-Host "Kept $($counts.Skipped) existing deck(s) with matching paths." }
    exit 0
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 1
}
