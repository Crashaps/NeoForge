package forge.neo.horde;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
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
    public static final String NAME = "Zombie Apocalypse";
    public static final String CLASSIC_NAME = "Classic Zombie Horde";
    public static final String RULES_VERSION = "zombie-horde-2";
    public static final int PREPARATION_TURNS = 3;
    public static final int HORDE_SEAT = 3;
    public static final List<Integer> DECK_SIZES = List.of(100, 150, 200);
    private static final List<Integer> WAVE_DICE = List.of(4, 6, 8, 10, 12, 20);
    static final String RULES_PREFIX = "Zombie Apocalypse Rules - ";
    static final String ELDRAZI_RULES = "Eldrazi Horde Rules";
    static final String CLASSIC_RULES = "Classic Zombie Horde Rules";
    static final CounterType BREACHES = CounterType.getType("Breaches opened");
    static final CounterType BREACH_LEFT = CounterType.getType("Breach cards");
    static final CounterType BALANCE_LEFT = CounterType.getType("Balance cards");
    static final String ENTRY_PREFIX = "Horde Zombie ";
    private static final Set<String> CUSTOM_NAMES = new HashSet<>();
    private static final List<PaperCard> ENTRIES = new ArrayList<>();
    private static final PaperCard[] RULES = new PaperCard[2];
    private static PaperCard eldraziRules;
    private static PaperCard classicRules;
    private static PaperCard firstPlayer;
    private static boolean installed;

    private HordeMode() { }

    public record Setup(Health health, int deckSize, Scenario scenario) {
        public Setup(final Health health, final int deckSize) {
            this(health, deckSize, Scenario.ZOMBIE);
        }

        public Setup {
            java.util.Objects.requireNonNull(health);
            java.util.Objects.requireNonNull(scenario);
            if (scenario == Scenario.ELDRAZI) {
                if (health != Health.DECK || deckSize != EldraziDecks.MAIN_SIZE) {
                    throw new IllegalArgumentException("Eldrazi Horde uses the fixed 60-card deck health setup");
                }
            } else if (scenario == Scenario.CLASSIC) {
                if (health != Health.DECK || deckSize != ClassicHordeDeck.DECK_SIZE) {
                    throw new IllegalArgumentException("Classic uses the fixed 75-card deck health setup");
                }
            } else if (!DECK_SIZES.contains(deckSize)) {
                throw new IllegalArgumentException("Horde deck size must be 100, 150 or 200");
            }
        }

        public static Setup eldrazi() {
            return new Setup(Health.DECK, EldraziDecks.MAIN_SIZE, Scenario.ELDRAZI);
        }
        public static Setup classic() {
            return new Setup(Health.DECK, ClassicHordeDeck.DECK_SIZE, Scenario.CLASSIC);
        }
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

    /** waveIndex is zero-based and counts active horde waves only. */
    static int dieSides(final int waveIndex) {
        return WAVE_DICE.get(Math.min(waveIndex, WAVE_DICE.size() - 1));
    }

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
        final String filter = markerFilter(List.of(ENTRY_PREFIX + "1/1", ENTRY_PREFIX + "5/5", ENTRY_PREFIX + "10/10"));
        for (final Health health : Health.values()) {
            final List<String> script = ruleScript(RULES_PREFIX + health.name(), filter,
                    "Roll D4, D6, D8, D10, D12, then D20 on successive active horde turns. Play that many entries, including black spells. Zombies have no abilities or haste. "
                            + (health == Health.DECK ? "Damage mills the Horde. Its life stays fixed. An empty library defeats it immediately." : "The horde starts at 200 life. An empty library stops waves. Normal poison, commander damage and alternate wins apply."));
            if (health == Health.DECK) {
                addDeckHealthRules(script);
                // Preserve the confirmed empty-deck victory through Forge's early game-over check.
                script.add("R:Event$ GameLoss | ActiveZones$ Command | ValidPlayer$ Opponent | Layer$ CantHappen | IsPresent$ Card | PresentPlayer$ You | PresentZone$ Library | PresentCompare$ EQ0");
            }
            RULES[health.ordinal()] = custom(script);
        }
        for (final String name : EldraziDecks.markerNames()) {
            final String text = EldraziDecks.BREACH_MARKER.equals(name)
                    ? "A Horde wave that plays this entry opens a Breach and reveals a boss."
                    : "A Horde wave that plays this entry creates an Eldrazi token.";
            custom(List.of("Name:" + name, "ManaCost:no cost", "Types:Sorcery", "Oracle:" + text, "AI:RemoveDeck:All"));
        }
        final List<String> eldrazi = ruleScript(ELDRAZI_RULES, markerFilter(EldraziDecks.markerNames()),
                "The first wave reveals up to six entries, and later waves reveal up to ten. A wave stops after one non-token plus one per prior breach. A breach reveals a boss. Removing a marked threat unlocks Balance rewards. Damage mills only the main deck. Empty the deck and defeat the remaining Horde creatures to win.");
        addDeckHealthRules(eldrazi);
        eldraziRules = custom(eldrazi);
        classicMarker(ClassicHordeDeck.ZOMBIE, 2);
        classicMarker(ClassicHordeDeck.GIANT, 5);
        final String markers = markerFilter(ClassicHordeDeck.MARKERS);
        final List<String> classic = new ArrayList<>(List.of(
                "Name:" + CLASSIC_RULES, "ManaCost:no cost", "Types:Enchantment",
                "SVar:ClassicPreparation:Number$0",
                "R:Event$ BeginTurn | ActiveZones$ Command | ValidPlayer$ You | CheckSVar$ ClassicPreparation | SVarCompare$ LT3 | Skip$ True",
                "R:Event$ BeginPhase | ActiveZones$ Command | ValidPlayer$ You | Phase$ Draw | Skip$ True",
                "S:Mode$ CantDraw | ValidPlayer$ You | EffectZone$ Command",
                "S:Mode$ CantBeCast | ValidCard$ " + markers + " | Caster$ Opponent | EffectZone$ Command",
                "R:Event$ Moved | ActiveZones$ Command | ValidCard$ " + markers + " | Origin$ Stack | ExcludeDestination$ Exile | ReplaceWith$ ExileMarker",
                "R:Event$ Moved | ActiveZones$ Command | ValidCard$ " + markers + " | Destination$ Battlefield | ReplaceWith$ ExileMarker",
                "SVar:ExileMarker:DB$ ChangeZone | Defined$ ReplacedCard | Origin$ All | Destination$ Exile",
                "S:Mode$ Continuous | Affected$ Creature.Zombie+YouCtrl | EffectZone$ Command | AddKeyword$ Haste",
                "S:Mode$ MustAttack | ValidCreature$ Creature.Zombie+YouCtrl | EffectZone$ Command",
                "S:Mode$ CantBlock | ValidCard$ Creature.Zombie+YouCtrl | EffectZone$ Command",
                "Oracle:Three survivors share a turn and 60 life. Take three team turns to prepare. Then the Horde reveals tokens up to the first non-token and casts the revealed entries. Horde Zombies have haste, must attack if able, and cannot block. Damage mills the Horde. Empty its library and clear its creatures to win.",
                "AI:RemoveDeck:All"));
        addDeckHealthRules(classic);
        classicRules = custom(classic);
        // Forge's established first-player mechanism; no extra scheme/turn variant.
        firstPlayer = custom(List.of("Name:Power Play", "ManaCost:no cost", "Types:Conspiracy",
                "Oracle:The first survivor starts this Zombie Apocalypse scenario.", "AI:RemoveDeck:All"));
        installed = true;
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

    private static List<String> ruleScript(final String name, final String markerFilter, final String rules) {
        return new ArrayList<>(List.of(
                "Name:" + name, "ManaCost:no cost", "Types:Enchantment",
                "R:Event$ BeginPhase | ActiveZones$ Command | ValidPlayer$ You | Phase$ Draw | Skip$ True | Description$ The horde skips its draw step.",
                "S:Mode$ CantDraw | ValidPlayer$ You | EffectZone$ Command",
                "S:Mode$ CantBeCast | ValidCard$ " + markerFilter + " | EffectZone$ Command",
                "R:Event$ Moved | ActiveZones$ Command | ValidCard$ " + markerFilter + " | Destination$ Battlefield,Stack | ReplaceWith$ ExileEntry",
                "SVar:ExileEntry:DB$ ChangeZone | Defined$ ReplacedCard | Origin$ All | Destination$ Exile",
                "Oracle:Survivors take separate turns and get three preparation turns each. Attacks choose random legal targets. " + rules,
                "AI:RemoveDeck:All"));
    }

    private static void addDeckHealthRules(final List<String> script) {
        script.add("S:Mode$ CantChangeLife | ValidPlayer$ You | EffectZone$ Command");
        script.add("R:Event$ GameLoss | ActiveZones$ Command | ValidPlayer$ You | Layer$ CantHappen | Description$ The horde can only be defeated by its scenario victory condition.");
        script.add("R:Event$ GameWin | ActiveZones$ Command | ValidPlayer$ Opponent | Layer$ CantHappen | Description$ Survivors must fulfill the scenario victory condition.");
    }

    private static PaperCard custom(final List<String> lines) {
        final CardRules rules = new CardRules.Reader().readCard(lines, "horde");
        rules.setCustom();
        final PaperCard card = new PaperCard(rules, CardEdition.UNKNOWN_CODE, CardRarity.Special);
        // Keep Power Play out of the common database: the real card may already exist.
        if (!"Power Play".equals(card.getName())) {
            FModel.getMagicDb().getCommonCards().addCard(card);
            CUSTOM_NAMES.add(card.getName());
        }
        return card;
    }

    public static boolean isCustomCard(final String name) { return CUSTOM_NAMES.contains(name); }
    public static boolean isHordePlayer(final LobbyPlayer player) { return player instanceof HordePlayer; }

    /** Custom Java scenario actions are not yet part of Forge's replay contract. Never save this preference. */
    public static void disableRecordingForMatch() { FModel.getPreferences().setPref(FPref.UI_RECORD_REPLAYS, false); }

    public static Deck deck(final Setup setup) {
        install();
        if (setup.scenario() == Scenario.ELDRAZI) { return EldraziDecks.mainDeck(); }
        if (setup.scenario() == Scenario.CLASSIC) { return ClassicHordeDeck.deck(); }
        final int size = setup.deckSize();
        final Deck deck = new Deck(NAME + " - " + setup.health().name() + " (" + size + ")");
        final var main = deck.getOrCreate(DeckSection.Main);
        main.add(ENTRIES.get(0), size * 80 / 100);
        main.add(ENTRIES.get(1), size * 8 / 100);
        main.add(ENTRIES.get(2), size * 2 / 100);
        for (final String name : List.of("Murder", "Doom Blade", "Go for the Throat", "Cast Down", "Hero's Downfall")) {
            final PaperCard spell = FModel.getMagicDb().getCommonCards().getCard(name);
            if (spell == null) { throw new IllegalStateException("Missing horde spell: " + name); }
            main.add(spell, size / 50);
        }
        return deck;
    }

    public static RegisteredPlayer hordeSeat(final Setup setup) {
        final Health health = setup.health();
        final RegisteredPlayer seat = new RegisteredPlayer(deck(setup));
        seat.setStartingHand(0);
        seat.setStartingLife(200);
        seat.setTeamNumber(1);
        final PaperCard rules = switch (setup.scenario()) {
            case CLASSIC -> classicRules;
            case ELDRAZI -> eldraziRules;
            case ZOMBIE -> RULES[health.ordinal()];
        };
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
        if (setup.scenario() == Scenario.CLASSIC) { seat.setStartingLife(60); }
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
    private static final class HordePlayer extends LobbyPlayerAi {
        private final Setup setup;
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
