package forge.neo.horde;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import forge.LobbyPlayer;
import forge.ai.LobbyPlayerAi;
import forge.card.CardEdition;
import forge.card.CardRarity;
import forge.card.CardRules;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.card.CardView;
import forge.game.card.CounterType;
import forge.game.player.Player;
import forge.game.player.PlayerController;
import forge.game.player.PlayerView;
import forge.game.player.RegisteredPlayer;
import forge.item.IPaperCard;
import forge.item.PaperCard;
import forge.model.FModel;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.neo.match.NeoFormat;
import forge.neo.match.NeoGame;

/** Four-seat cooperative scenario. The host owns every horde decision. */
public final class HordeMode {
    public enum Health { DECK, LIFE }
    public enum Scenario { ZOMBIE, ELDRAZI, CLASSIC }
    public enum Haste { DEFAULT, GRANTED, OFF }
    public enum Blocking { DEFAULT, ALLOW, DISALLOW }
    public enum Ramp {
        CURRENT(4, 6, 8, 10, 12, 20), FAST(8, 12, 20), D20(20);

        private final List<Integer> dice;

        Ramp(final Integer... dice) { this.dice = List.of(dice); }

        int dieSides(final int waveIndex) { return dice.get(Math.min(waveIndex, dice.size() - 1)); }
    }
    public enum Preset { STANDARD, HARD, EXPERT, CUSTOM }
    public static final String NAME = "Zombie Apocalypse";
    public static final String CLASSIC_NAME = "Classic Zombie Horde";
    public static final String RULES_VERSION = "zombie-horde-2";
    public static final int PREPARATION_TURNS = 3;
    public static final int HORDE_SEAT = 3;
    public static final List<Integer> DECK_SIZES = List.of(100, 150, 200);
    static final String RULES_PREFIX = "Zombie Apocalypse Rules - ";
    static final String ELDRAZI_RULES = "Eldrazi Horde Rules";
    static final String CLASSIC_RULES = "Classic Zombie Horde Rules";
    static final CounterType BREACHES = CounterType.getType("Breaches opened");
    static final CounterType BREACH_LEFT = CounterType.getType("Breach cards");
    static final CounterType BALANCE_LEFT = CounterType.getType("Balance cards");
    static final String ENTRY_PREFIX = "Horde Zombie ";
    private static final Set<String> CUSTOM_NAMES = new HashSet<>();
    private static final List<PaperCard> ENTRIES = new ArrayList<>();
    private static PaperCard firstPlayer;
    private static boolean installed;

    private HordeMode() { }

    public record Setup(Health health, int deckSize, Scenario scenario, int preparationRounds, Haste haste,
                        Blocking blocking, Ramp ramp, int removalPercent, int sharedLife, int openingThreats,
                        int breachWave) {
        public Setup(final Health health, final int deckSize) {
            this(health, deckSize, Scenario.ZOMBIE);
        }

        public Setup(final Health health, final int deckSize, final Scenario scenario) {
            this(health, deckSize, scenario, PREPARATION_TURNS, Haste.DEFAULT, Blocking.DEFAULT,
                    Ramp.CURRENT, 10, 60, 1, 0);
        }

        public Setup {
            Objects.requireNonNull(health);
            Objects.requireNonNull(scenario);
            Objects.requireNonNull(haste);
            Objects.requireNonNull(blocking);
            Objects.requireNonNull(ramp);
            if (!deckSizes(scenario).contains(deckSize)) {
                throw new IllegalArgumentException("Invalid deck size for " + scenario + ": " + deckSize);
            }
            if (preparationRounds < 0 || preparationRounds > PREPARATION_TURNS) {
                throw new IllegalArgumentException("Preparation must be between 0 and 3 rounds");
            }
            if (scenario == Scenario.ZOMBIE ? removalPercent != 10 && removalPercent != 15 && removalPercent != 20
                    : health != Health.DECK || ramp != Ramp.CURRENT || removalPercent != 10) {
                throw new IllegalArgumentException("Invalid health model, dice or removal setting for " + scenario);
            }
            if (scenario == Scenario.CLASSIC ? sharedLife != 40 && sharedLife != 50 && sharedLife != 60
                    : sharedLife != 60) {
                throw new IllegalArgumentException("Invalid shared life for " + scenario);
            }
            if (scenario == Scenario.ELDRAZI ? openingThreats < 1 || openingThreats > 2 || breachWave < 0 || breachWave > 2
                    : openingThreats != 1 || breachWave != 0) {
                throw new IllegalArgumentException("Invalid opening wave settings for " + scenario);
            }
        }

        public static Setup eldrazi() {
            return new Setup(Health.DECK, EldraziDecks.MAIN_SIZE, Scenario.ELDRAZI);
        }
        public static Setup classic() {
            return new Setup(Health.DECK, ClassicHordeDeck.DECK_SIZE, Scenario.CLASSIC);
        }

        public static Setup forPreset(final Scenario scenario, final Health health, final Preset preset) {
            final Setup standard = switch (scenario) {
                case ZOMBIE -> new Setup(health, defaultDeckSize(health));
                case CLASSIC -> classic();
                case ELDRAZI -> eldrazi();
            };
            return switch (preset) {
                case STANDARD -> standard;
                case HARD -> switch (scenario) {
                    case ZOMBIE -> standard.withPreparationRounds(2).withHaste(Haste.GRANTED);
                    case CLASSIC -> standard.withPreparationRounds(2);
                    case ELDRAZI -> standard.withOpeningThreats(2).withBreachWave(2);
                };
                case EXPERT -> switch (scenario) {
                    case ZOMBIE -> standard.withPreparationRounds(1).withHaste(Haste.GRANTED)
                            .withRamp(Ramp.FAST).withDeckSize(200);
                    case CLASSIC -> standard.withPreparationRounds(1).withDeckSize(100);
                    case ELDRAZI -> standard.withPreparationRounds(2).withOpeningThreats(2).withBreachWave(1);
                };
                case CUSTOM -> throw new IllegalArgumentException("A custom setup is chosen by editing the rules");
            };
        }

        public Preset preset() {
            final Setup effective = normalized();
            for (final Preset preset : List.of(Preset.STANDARD, Preset.HARD, Preset.EXPERT)) {
                if (effective.equals(forPreset(scenario, health, preset).normalized())) { return preset; }
            }
            return Preset.CUSTOM;
        }

        private Setup normalized() {
            final Haste effectiveHaste = grantsHaste() ? Haste.GRANTED : Haste.OFF;
            final Blocking effectiveBlocking = blocking == Blocking.DEFAULT && scenario != Scenario.CLASSIC
                    ? Blocking.ALLOW : blocking;
            return withHaste(effectiveHaste).withBlocking(effectiveBlocking);
        }

        boolean grantsHaste() { return haste == Haste.GRANTED || (haste == Haste.DEFAULT && scenario == Scenario.CLASSIC); }

        public Setup withHealth(final Health value) {
            return new Setup(value, deckSize, scenario, preparationRounds, haste, blocking, ramp,
                    removalPercent, sharedLife, openingThreats, breachWave);
        }
        public Setup withDeckSize(final int value) {
            return new Setup(health, value, scenario, preparationRounds, haste, blocking, ramp,
                    removalPercent, sharedLife, openingThreats, breachWave);
        }
        public Setup withPreparationRounds(final int value) {
            return new Setup(health, deckSize, scenario, value, haste, blocking, ramp,
                    removalPercent, sharedLife, openingThreats, breachWave);
        }
        public Setup withHaste(final Haste value) {
            return new Setup(health, deckSize, scenario, preparationRounds, value, blocking, ramp,
                    removalPercent, sharedLife, openingThreats, breachWave);
        }
        public Setup withBlocking(final Blocking value) {
            return new Setup(health, deckSize, scenario, preparationRounds, haste, value, ramp,
                    removalPercent, sharedLife, openingThreats, breachWave);
        }
        public Setup withRamp(final Ramp value) {
            return new Setup(health, deckSize, scenario, preparationRounds, haste, blocking, value,
                    removalPercent, sharedLife, openingThreats, breachWave);
        }
        public Setup withRemovalPercent(final int value) {
            return new Setup(health, deckSize, scenario, preparationRounds, haste, blocking, ramp,
                    value, sharedLife, openingThreats, breachWave);
        }
        public Setup withSharedLife(final int value) {
            return new Setup(health, deckSize, scenario, preparationRounds, haste, blocking, ramp,
                    removalPercent, value, openingThreats, breachWave);
        }
        public Setup withOpeningThreats(final int value) {
            return new Setup(health, deckSize, scenario, preparationRounds, haste, blocking, ramp,
                    removalPercent, sharedLife, value, breachWave);
        }
        public Setup withBreachWave(final int value) {
            return new Setup(health, deckSize, scenario, preparationRounds, haste, blocking, ramp,
                    removalPercent, sharedLife, openingThreats, value);
        }
    }

    public static List<Integer> deckSizes(final Scenario scenario) {
        return switch (scenario) {
            case ZOMBIE -> DECK_SIZES;
            case CLASSIC -> List.of(ClassicHordeDeck.DECK_SIZE, 100);
            case ELDRAZI -> List.of(EldraziDecks.MAIN_SIZE, 75, 90);
        };
    }

    public static String rulesVersion(final Scenario scenario) {
        return switch (scenario) {
            case ZOMBIE -> RULES_VERSION;
            case ELDRAZI -> "eldrazi-horde-rules1-pool1";
            case CLASSIC -> "classic-zombie-horde-rules1-pool1";
        };
    }

    public static GameRules gameRules(final GameType format, final Setup setup) {
        if (setup != null && setup.scenario() == Scenario.CLASSIC) {
            // The lobby must keep its normal variant settings and 3v1 seat assignment.
            return new GameRules(format) {
                @Override public boolean hasSharedTeamTurns() { return true; }
            };
        }
        return new GameRules(format);
    }

    public record EldraziStatus(int breaches, int breachRemaining, int balanceRemaining) { }

    public static EldraziStatus eldraziStatus(final PlayerView player) {
        final CardView rules = commandCard(player, ELDRAZI_RULES);
        if (rules == null) { return null; }
        final var counts = rules.getCounters();
        return counts == null ? new EldraziStatus(0, 0, 0)
                : new EldraziStatus(counts.count(BREACHES), counts.count(BREACH_LEFT), counts.count(BALANCE_LEFT));
    }

    public static int defaultDeckSize(final Health health) { return health == Health.DECK ? 150 : 100; }

    /** The command-zone card's rules identity is available on both host and guest views. */
    public static boolean usesDeckHealth(final PlayerView player) {
        return commandCard(player, RULES_PREFIX + Health.DECK.name()) != null
                || commandCard(player, ELDRAZI_RULES) != null
                || isClassicHorde(player);
    }

    public static boolean isClassicHorde(final PlayerView player) { return commandCard(player, CLASSIC_RULES) != null; }

    private static CardView commandCard(final PlayerView player, final String name) {
        if (player == null) { return null; }
        final var command = player.getCommand();
        if (command != null) {
            for (final CardView card : command) {
                if (name.equals(card.getName())) { return card; }
            }
        }
        return null;
    }

    public static boolean appliesTo(final NeoFormat format) {
        return format != null && (format.getGameType() == GameType.Constructed
                || format.getGameType() == GameType.Commander);
    }

    /** Called after Forge's database loads, including on network guests. */
    public static synchronized void install() {
        if (installed) { return; }
        for (final int size : new int[] {1, 5, 10}) {
            ENTRIES.add(custom(List.of("Name:" + ENTRY_PREFIX + size + "/" + size,
                    "ManaCost:no cost", "Types:Sorcery", "SVar:HordeSize:" + size,
                    "Oracle:A plain " + size + "/" + size + " black Zombie token entry. Played only by the horde wave.",
                    "AI:RemoveDeck:All")));
        }
        for (final Health health : Health.values()) {
            custom(rulesScript(new Setup(health, defaultDeckSize(health))));
        }
        for (final String name : EldraziDecks.markerNames()) {
            final String text = EldraziDecks.BREACH_MARKER.equals(name)
                    ? "A Horde wave that plays this entry opens a Breach and reveals a boss."
                    : "A Horde wave that plays this entry creates an Eldrazi token.";
            custom(List.of("Name:" + name, "ManaCost:no cost", "Types:Sorcery", "Oracle:" + text, "AI:RemoveDeck:All"));
        }
        custom(rulesScript(Setup.eldrazi()));
        classicMarker(ClassicHordeDeck.ZOMBIE, 2);
        classicMarker(ClassicHordeDeck.GIANT, 5);
        custom(rulesScript(Setup.classic()));
        // Forge's established first-player mechanism; no extra scheme/turn variant.
        firstPlayer = custom(List.of("Name:Power Play", "ManaCost:no cost", "Types:Conspiracy",
                "Oracle:The first survivor starts this Horde scenario.", "AI:RemoveDeck:All"));
        installed = true;
    }

    private static List<String> rulesScript(final Setup setup) {
        final List<String> script = switch (setup.scenario()) {
            case ZOMBIE -> zombieRulesScript(setup);
            case ELDRAZI -> eldraziRulesScript(setup);
            case CLASSIC -> classicRulesScript(setup);
        };
        if (setup.grantsHaste()) {
            final String controlled = setup.scenario() == Scenario.CLASSIC ? "Creature.Zombie+YouCtrl" : "Creature.YouCtrl";
            script.add("S:Mode$ Continuous | Affected$ " + controlled + " | EffectZone$ Command | AddKeyword$ Haste");
        }
        if (setup.blocking() == Blocking.DISALLOW) {
            script.add("S:Mode$ CantBlock | ValidCard$ Creature.YouCtrl | EffectZone$ Command");
        } else if (setup.blocking() == Blocking.DEFAULT && setup.scenario() == Scenario.CLASSIC) {
            script.add("S:Mode$ CantBlock | ValidCard$ Creature.Zombie+YouCtrl | EffectZone$ Command");
        }
        if (setup.health() == Health.DECK) {
            addDeckHealthRules(script);
            if (setup.scenario() == Scenario.ZOMBIE) {
                // Preserve the confirmed empty-deck victory through Forge's early game-over check.
                script.add("R:Event$ GameLoss | ActiveZones$ Command | ValidPlayer$ Opponent | Layer$ CantHappen | IsPresent$ Card | PresentPlayer$ You | PresentZone$ Library | PresentCompare$ EQ0");
            }
        }
        return script;
    }

    private static List<String> zombieRulesScript(final Setup setup) {
        final String filter = markerFilter(List.of(ENTRY_PREFIX + "1/1", ENTRY_PREFIX + "5/5", ENTRY_PREFIX + "10/10"));
        final String dice = switch (setup.ramp()) {
            case CURRENT -> "D4, D6, D8, D10, D12, then D20";
            case FAST -> "D8, D12, then D20";
            case D20 -> "D20";
        };
        return ruleScript(RULES_PREFIX + setup.health().name(), filter, setup.preparationRounds(),
                "Roll " + dice + " on successive active Horde turns. Play that many entries, including black spells. "
                        + (setup.health() == Health.DECK
                        ? "Damage mills the Horde. Its life stays fixed. An empty library defeats it immediately."
                        : "The Horde starts at 200 life. An empty library stops waves. Normal poison, commander damage and alternate wins apply.")
                        + combatText(setup));
    }

    private static List<String> eldraziRulesScript(final Setup setup) {
        final String breach = setup.breachWave() == 0 ? "" : " Prioritize an available Breach on wave " + setup.breachWave() + ".";
        return ruleScript(ELDRAZI_RULES, markerFilter(EldraziDecks.markerNames()), setup.preparationRounds(),
                "The first wave reveals up to six entries, including at most " + setup.openingThreats()
                        + " non-token entries. Later waves reveal up to ten, stopping after one non-token plus one per prior Breach."
                        + breach + " A Breach reveals a boss. Removing a marked threat unlocks Balance rewards. Damage mills only the main deck."
                        + " Empty the deck and defeat the remaining Horde creatures to win." + combatText(setup));
    }

    private static List<String> classicRulesScript(final Setup setup) {
        final String markers = markerFilter(ClassicHordeDeck.MARKERS);
        final List<String> classic = new ArrayList<>(List.of(
                "Name:" + CLASSIC_RULES, "ManaCost:no cost", "Types:Enchantment",
                "R:Event$ BeginPhase | ActiveZones$ Command | ValidPlayer$ You | Phase$ Draw | Skip$ True",
                "S:Mode$ CantDraw | ValidPlayer$ You | EffectZone$ Command",
                "S:Mode$ CantBeCast | ValidCard$ " + markers + " | Caster$ Opponent | EffectZone$ Command",
                "R:Event$ Moved | ActiveZones$ Command | ValidCard$ " + markers + " | Origin$ Stack | ExcludeDestination$ Exile | ReplaceWith$ ExileMarker",
                "R:Event$ Moved | ActiveZones$ Command | ValidCard$ " + markers + " | Destination$ Battlefield | ReplaceWith$ ExileMarker",
                "SVar:ExileMarker:DB$ ChangeZone | Defined$ ReplacedCard | Origin$ All | Destination$ Exile",
                "S:Mode$ MustAttack | ValidCreature$ Creature.Zombie+YouCtrl | EffectZone$ Command",
                "Oracle:Three survivors share a turn and " + setup.sharedLife() + " life. Preparation rounds: "
                        + setup.preparationRounds() + ". The Horde reveals tokens up to the first non-token and casts the revealed entries."
                        + " Horde Zombies must attack if able. Damage mills the Horde. Empty its library and clear its creatures to win."
                        + combatText(setup),
                "AI:RemoveDeck:All"));
        if (setup.preparationRounds() > 0) {
            // All started turns before the first Horde turn belong to the survivors.
            // The phase handler copies the turn index when rebuilding this command card for the AI.
            classic.add("SVar:ClassicElapsedTurns:Count$TotalTurns");
            classic.add("R:Event$ BeginTurn | ActiveZones$ Command | ValidPlayer$ You | CheckSVar$ ClassicElapsedTurns | SVarCompare$ LT"
                    + setup.preparationRounds() + " | Skip$ True");
        }
        return classic;
    }

    private static String combatText(final Setup setup) {
        final boolean classic = setup.scenario() == Scenario.CLASSIC;
        final String haste = setup.grantsHaste() ? " Horde " + (classic ? "Zombies" : "creatures") + " have haste." : "";
        final String blocking = switch (setup.blocking()) {
            case DEFAULT -> classic ? " Horde Zombies cannot block." : "";
            case ALLOW -> "";
            case DISALLOW -> " Horde creatures cannot block.";
        };
        return haste + blocking;
    }

    private static void classicMarker(final String name, final int size) {
        custom(List.of("Name:" + name, "ManaCost:no cost", "Types:Creature Zombie", "Colors:black",
                "PT:" + size + "/" + size,
                "A:SP$ Token | Cost$ 0 | TokenScript$ b_2_2_zombie | TokenPower$ " + size
                        + " | TokenToughness$ " + size + " | TokenOwner$ You | SubAbility$ ExileOnResolve",
                "SVar:ExileOnResolve:DB$ ChangeZone | Defined$ Self | Origin$ Stack | Destination$ Exile",
                "Oracle:This Horde entry creates a " + size + "/" + size + " Zombie when its spell resolves.",
                "AI:RemoveDeck:All"));
    }

    private static String markerFilter(final List<String> names) {
        return names.stream().map(name -> "Card.named" + name).collect(java.util.stream.Collectors.joining(","));
    }

    private static List<String> ruleScript(final String name, final String markerFilter, final int preparation, final String rules) {
        return new ArrayList<>(List.of(
                "Name:" + name, "ManaCost:no cost", "Types:Enchantment",
                "R:Event$ BeginPhase | ActiveZones$ Command | ValidPlayer$ You | Phase$ Draw | Skip$ True | Description$ The horde skips its draw step.",
                "S:Mode$ CantDraw | ValidPlayer$ You | EffectZone$ Command",
                "S:Mode$ CantBeCast | ValidCard$ " + markerFilter + " | EffectZone$ Command",
                "R:Event$ Moved | ActiveZones$ Command | ValidCard$ " + markerFilter + " | Destination$ Battlefield,Stack | ReplaceWith$ ExileEntry",
                "SVar:ExileEntry:DB$ ChangeZone | Defined$ ReplacedCard | Origin$ All | Destination$ Exile",
                "Oracle:Survivors take separate turns. Each survivor gets " + preparation
                        + " preparation turns. Attacks choose random legal targets. " + rules,
                "AI:RemoveDeck:All"));
    }

    private static void addDeckHealthRules(final List<String> script) {
        script.add("S:Mode$ CantChangeLife | ValidPlayer$ You | EffectZone$ Command");
        script.add("R:Event$ GameLoss | ActiveZones$ Command | ValidPlayer$ You | Layer$ CantHappen | Description$ The horde can only be defeated by its scenario victory condition.");
        script.add("R:Event$ GameWin | ActiveZones$ Command | ValidPlayer$ Opponent | Layer$ CantHappen | Description$ Survivors must fulfill the scenario victory condition.");
    }

    private static PaperCard custom(final List<String> lines) {
        final PaperCard card = createCustom(lines);
        // Keep Power Play out of the common database: the real card may already exist.
        if (!"Power Play".equals(card.getName())) {
            FModel.getMagicDb().getCommonCards().addCard(card);
            CUSTOM_NAMES.add(card.getName());
        }
        return card;
    }

    private static PaperCard createCustom(final List<String> lines) {
        final CardRules rules = new CardRules.Reader().readCard(lines, "horde");
        rules.setCustom();
        return new PaperCard(rules, CardEdition.UNKNOWN_CODE, CardRarity.Special);
    }

    public static boolean isCustomCard(final String name) { return CUSTOM_NAMES.contains(name); }
    public static boolean isHordePlayer(final LobbyPlayer player) { return player instanceof HordePlayer; }

    /** Custom Java scenario actions are not yet part of Forge's replay contract. Never save this preference. */
    public static void disableRecordingForMatch() { FModel.getPreferences().setPref(FPref.UI_RECORD_REPLAYS, false); }

    public static Deck deck(final Setup setup) {
        install();
        if (setup.scenario() == Scenario.ELDRAZI) { return EldraziDecks.mainDeck(setup.deckSize()); }
        if (setup.scenario() == Scenario.CLASSIC) { return ClassicHordeDeck.deck(setup.deckSize()); }
        final int size = setup.deckSize();
        final Deck deck = new Deck(NAME + " - " + setup.health().name() + " (" + size + ")");
        final var main = deck.getOrCreate(DeckSection.Main);
        final int large = size * 8 / 100;
        final int giant = size * 2 / 100;
        final int removal = (size * setup.removalPercent() + 50) / 100;
        main.add(ENTRIES.get(0), size - large - giant - removal);
        main.add(ENTRIES.get(1), large);
        main.add(ENTRIES.get(2), giant);
        final List<String> spells = List.of("Murder", "Doom Blade", "Go for the Throat", "Cast Down", "Hero's Downfall");
        for (int i = 0; i < spells.size(); i++) {
            final String name = spells.get(i);
            final PaperCard spell = FModel.getMagicDb().getCommonCards().getCard(name);
            if (spell == null) { throw new IllegalStateException("Missing horde spell: " + name); }
            main.add(spell, removal / spells.size() + (i < removal % spells.size() ? 1 : 0));
        }
        return deck;
    }

    public static RegisteredPlayer hordeSeat(final Setup setup) {
        final RegisteredPlayer seat = new RegisteredPlayer(deck(setup));
        seat.setStartingHand(0);
        seat.setStartingLife(200);
        seat.setTeamNumber(1);
        // Custom settings are carried by a separate immutable paper card, including in model copies.
        final PaperCard rules = createCustom(rulesScript(setup));
        seat.addExtraCardsInCommandZone(new ArrayList<IPaperCard>(List.of(rules)));
        seat.setPlayer(new HordePlayer(setup));
        return seat;
    }

    /** Preserve survivor identities: the lobby maps them to their connected clients. */
    public static List<RegisteredPlayer> prepare(final List<RegisteredPlayer> original, final Setup setup) {
        if (original.size() != 4) { throw new IllegalArgumentException("Zombie Apocalypse requires four seats"); }
        install();
        final List<RegisteredPlayer> result = new ArrayList<>(original);
        for (int i = 0; i < HORDE_SEAT; i++) { setSurvivor(result.get(i), setup); }
        result.get(0).addExtraCardsInCommandZone(new ArrayList<IPaperCard>(List.of(firstPlayer)));
        result.set(HORDE_SEAT, hordeSeat(setup));
        return result;
    }

    private static void setSurvivor(final RegisteredPlayer seat, final Setup setup) {
        seat.setTeamNumber(0);
        if (setup.scenario() == Scenario.CLASSIC) { seat.setStartingLife(setup.sharedLife()); }
    }

    public static NeoGame.Seating seating(final NeoFormat format, final Setup setup) {
        if (!appliesTo(format)) { throw new IllegalArgumentException("Unsupported horde format"); }
        install();
        return new NeoGame.Seating() {
            @Override public EnumSet<GameType> variants() { return EnumSet.of(format.getGameType()); }
            @Override public GameRules createRules(final GameType gameType) { return HordeMode.gameRules(gameType, setup); }
            @Override public RegisteredPlayer human(final Deck deck, final int seats) {
                if (seats != 4) { throw new IllegalArgumentException("Zombie Apocalypse requires four seats"); }
                final RegisteredPlayer p = format.register(deck, seats);
                setSurvivor(p, setup);
                p.addExtraCardsInCommandZone(new ArrayList<IPaperCard>(List.of(firstPlayer)));
                return p;
            }
            @Override public RegisteredPlayer opponent(final int i, final Deck deck, final int seats) {
                if (i == 2) { return hordeSeat(setup); }
                final RegisteredPlayer p = format.register(deck, seats);
                setSurvivor(p, setup);
                return p;
            }
            @Override public LobbyPlayer player(final int i, final String profile) {
                return i == 2 ? new HordePlayer(setup) : null;
            }
        };
    }

    /** Controller exists before opening hands/mulligans, and on every rematch. */
    static final class HordePlayer extends LobbyPlayerAi {
        private final Setup setup;
        private volatile HordeRules.PreparationSnapshot preparationSnapshot = HordeRules.PreparationSnapshot.EMPTY;

        HordeRules.PreparationSnapshot preparationSnapshot() { return preparationSnapshot; }
        void publishPreparation(final HordeRules.PreparationSnapshot snapshot) { preparationSnapshot = snapshot; }
        HordePlayer(final Setup setup) {
            super(switch (setup.scenario()) {
                case CLASSIC -> CLASSIC_NAME;
                case ELDRAZI -> "Eldrazi Horde";
                case ZOMBIE -> "Zombie Horde";
            }, Set.of());
            this.setup = setup;
        }
        @Override public Player createIngamePlayer(final Game game, final int id) {
            final Player player = new Player(getName(), game, id);
            player.setFirstController(new HordeController(game, player, this, setup));
            return player;
        }
        @Override public PlayerController createMindSlaveController(final Player master, final Player slave) {
            return new HordeController(slave.getGame(), slave, this, setup);
        }
    }
}
