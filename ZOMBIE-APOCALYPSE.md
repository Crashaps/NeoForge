# Zombie Apocalypse

Three survivors play separate turns against one automated Zombie Horde. Available locally (AI allies or hot seat) and in private lobbies, in Commander and Constructed formats.

## Play the staged build

For the portable Windows package, extract the whole archive and open `Play NeoForge.cmd`. Use `Copy Decks.cmd` to import `.dck` files from a previous installation. See `START HERE.txt` in the ZIP.

The prepared build can be opened with `scripts/play-horde.cmd` from Explorer or either PowerShell version. The launcher works directly in Windows PowerShell 5.1 and PowerShell 7; launching the prepared build does not require installing PowerShell 7. Building and running the developer test suite still use PowerShell 7.

To build from this checkout in PowerShell 7:

```powershell
./scripts/build-horde.ps1 -Installation 'C:\Games\NeoForge-1.0.70'
./scripts/play-horde.ps1 -CopyInstalledDecks
```

The launcher verifies its build/dependency hashes, uses the matching installed NeoForge 1.0.69 libraries, and opens the staged build with a separate profile. `-CopyInstalledDecks` copies decks into that profile without overwriting existing copies. It does not replace the normal NeoForge installation. Use `-PrepareOnly` to prepare and verify the package without opening it. Paths can be changed with `-Installation` and `-Jdk`.

For local play, select Commander or a Constructed format, enable **Zombie Apocalypse** in the game setup, choose your two allies' decks and AI/human controls, then play. The fourth seat is always the automated Horde. Choose **Deck health** (the default) or **200 life**, then choose **100**, **150**, or **200** Horde cards. Deck health defaults to 150 cards and 200 life defaults to 100 cards. Each mode remembers its local choice. Other variants and best-of-three are disabled for this scenario.

For private play, everyone uses this Horde build. The host opens a private lobby and chooses the format, health mode, and deck size. Join the other two survivor seats, choose legal survivor decks and ready up. The Horde seat is locked. Changing the health mode or deck size requires the survivors to ready up again. The host checks that each client acknowledges the new setup. AI allies can fill open survivor seats.

## Rules

- Each living survivor completes three preparation turns before the Horde starts its waves. The first survivor starts the game. Normal additional or skipped turns count only when that survivor actually completes a turn.
- The first five active Horde turns roll D4, D6, D8, D10 and D12 in order. The sixth and later turns roll D20. The result is the number of **total cards** the Horde plays. Black spells and zombie entries each use one slot.
- The deck is 90% Zombies and 10% black removal at every size. The 150-card preset has 120 1/1s, twelve 5/5s, three 10/10s, and fifteen removal spells. Forge shuffles the deck normally. All Zombies are plain black creature tokens with no intrinsic abilities or haste. They obey summoning sickness, and existing card effects can affect them normally.
- The Horde attacks with legal available creatures, choosing random legal defenders. Attack costs and restrictions still apply. Removal chooses a random legal opposing permanent; if it cannot be cast, the card goes to the graveyard and consumes its slot. Spells use the real stack, including responses and counters. Zombie entries create tokens and do not count as card draws or creature spells.
- **Deck health:** every point of damage actually dealt mills one card. Prevented damage mills nothing. Normal mill also reduces health, and returning cards to the library restores supply. The table shows the number of remaining cards as Horde health. The engine's life total stays fixed at 200 for effects that read it. Life, poison, commander damage and alternate wins do not bypass the deck-health rule. Once the library is empty, the survivors win at the next safe engine rules boundary, even with Zombies remaining. A last token is created before the defeat check. A last spell may be on the stack when the game ends. If the same effect kills the survivors and empties the Horde library, the empty-deck survivor victory takes precedence.
- **200 life:** damage reduces life normally and does not also mill. An empty library stops further waves but leaves the board fighting. Normal poison, commander damage and alternate win rules apply in this setting.
- The survivors are one team. The Horde wins after all survivors lose. A surviving AI ally can continue after a human is eliminated.

Internally, zombie deck entries are scenario marker cards because Forge removes actual tokens outside the battlefield. Playing an entry exiles that marker and creates a genuine token. Milling a marker creates no token. Markers are inert in hands, graveyards and exile; normal legal card movement can return them to a library. They are noncreature Sorcery markers, cannot be cast, and cannot be reanimated as creatures or put on the battlefield as permanents. Illegal battlefield moves are rejected by the engine and leave the marker in its prior zone. They are excluded from the ordinary deck catalog. Actual Zombies follow normal token rules when they die or change zones.

## Validation and limits

```powershell
./scripts/check-horde.ps1 -Network
```

See [HORDE-TESTING.md](HORDE-TESTING.md) for isolated headless tests and evidence locations. Tests never open a window or alter the installed user's profile.

The table's game log records preparation, the die size and result, entries, skipped spells and health milling. The command-zone rule card explains the selected scenario. Replay recording is disabled for Horde matches because Forge's replay format has not been validated for the custom scenario actions. The saved recording preference resumes in ordinary matches.

The preset is a starting point for playtesting, not a claim of balanced difficulty. Visual layout has not been inspected on the user's desktop.
