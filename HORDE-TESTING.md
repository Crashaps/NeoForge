# Headless Horde engine checks

Requirements: PowerShell 7, JDK 21, and the NeoForge 1.0.70 app jars and resources. Maven is not required. Set `-Installation` to an extracted 1.0.70 Windows release or the packaged Horde build.

```powershell
$release = 'C:\Games\NeoForge-1.0.70'
./scripts/build-horde.ps1 -Installation $release
./scripts/check-horde.ps1 -Installation $release
# Reuse a completed production compile:
./scripts/check-horde.ps1 -SkipBuild -Installation $release
# Actual local game launch and real host/two-client transport, including rematch:
./scripts/check-horde.ps1 -SkipBuild -LocalMatch -Installation $release
./scripts/check-horde.ps1 -SkipBuild -Network -Installation $release
# Eldrazi-specific engine, local and private-lobby checks:
./scripts/check-horde.ps1 -SkipBuild -Eldrazi -Installation $release
./scripts/check-horde.ps1 -SkipBuild -Eldrazi -LocalMatch -Installation $release
./scripts/check-horde.ps1 -SkipBuild -Eldrazi -Network -Installation $release
# Classic-specific engine, local and private-lobby checks:
./scripts/check-horde.ps1 -SkipBuild -Classic -Installation $release
./scripts/check-horde.ps1 -SkipBuild -Classic -LocalMatch -Installation $release
./scripts/check-horde.ps1 -SkipBuild -Classic -Network -Installation $release
# Alternate installation/toolchain:
./scripts/check-horde.ps1 -Jdk C:/path/to/jdk -Installation C:/path/to/NeoForge
```

The build compiles every GUI source with `javac --release 17 -encoding UTF-8` against `app/*`. It filters `build.properties` from the POM version, installed engine version, and UTC build date; packages `target/horde/neo-horde.jar`; and records SHA-256 hashes of that jar and its installed dependencies in `build-manifest.json`. Checks compile separately in `target/horde/test-classes`, then run with the freshly built classes ahead of the installed jars.

Everything generated stays under `target/horde/`: classes, compiler source lists, a copied resource tree, test profile/cache, and output logs (`test.*.log`, `local.*.log`, `network.*.log`, plus guest logs). The resource copy excludes adventure, music, and sound; it never creates links or deletes installed resources. The installed `datos` and profile are never copied by checks. Tests use a disposable Forge profile and child-process APPDATA, LOCALAPPDATA, USERPROFILE, and user.home. Network clients share only that disposable engine profile; their model state is process-local. The standalone engine test registers `NeoGuiBase(ConsoleUiDispatcher)`, calls `NeoBoot.prepareTexts()`, and initializes `FModel` directly. No check calls `NeoMain`, starts JavaFX, acquires the application lock, or opens a window. The deadline is 240 seconds for engine/local checks and 360 seconds for network checks.

The engine suite covers all three deck sizes, preparation, the D4-to-D20 ramp, entry totals, plain Zombie tokens, legal removal and attacks, damage prevention and lifelink with fixed Horde life, both victory conditions, and final-entry handling. The local smoke runs seeded all-land and creature scenarios through `NeoGame.play`, plus a short match that ends on the final entry. The network suite uses a real host and two client JVMs to check size changes, rules acknowledgements, token and library updates, and a fresh D4 opening on rematch. Pass `-OutputDirectory` to the build and check scripts to verify a candidate without staging it for play.

A successful build is a source compatibility check against the installed engine. These checks do not verify visual layout. Card-edition warnings emitted while loading the installed database are preserved in the stderr log.

To try the staged build manually after building it:

```powershell
./scripts/play-horde.ps1 -PrepareOnly  # validates hashes and copies private assets; opens nothing
./scripts/play-horde.ps1               # user-invoked GUI launch
# Optional: copy installed portable decks without overwriting private copies:
./scripts/play-horde.ps1 -CopyInstalledDecks
```

`scripts/play-horde.cmd` is an alternative launcher using built-in Windows PowerShell 5.1. The `.ps1` launcher supports both 5.1 and 7 directly, including native argument quoting and isolated environment variables. The `-PrepareOnly` path can verify either entry point without starting the game. The launcher has been checked with a normal user/machine PATH that excludes Codex's bundled PowerShell; building/testing still requires PowerShell 7.

The launcher checks that the staged jar and installed dependencies still match the build manifest, then puts the staged jar first on the classpath. It uses `target/horde/play-profile` and a separate copied resource tree; `NeoPortable` writes only to that private tree. It does not change the installed app or its preferences. Adventure assets are omitted from this scenario launcher. Use the app's deck import flow, or explicitly choose `-CopyInstalledDecks`, to populate the private deck collection. `-PrepareOnly` was used for automated verification; launching and visually inspecting the GUI remain manual work.
