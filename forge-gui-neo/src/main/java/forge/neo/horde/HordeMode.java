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
import forge.game.GameType;
import forge.game.card.CardView;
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
    public static final String NAME = "Zombie Apocalypse";
    public static final String RULES_VERSION = "zombie-horde-2";
    public static final int PREPARATION_TURNS = 3;
    public static final int HORDE_SEAT = 3;
    public static final List<Integer> DECK_SIZES = List.of(100, 150, 200);
    private static final List<Integer> WAVE_DICE = List.of(4, 6, 8, 10, 12, 20);
    static final String RULES_PREFIX = "Zombie Apocalypse Rules - ";
    static final String ENTRY_PREFIX = "Horde Zombie ";
    private static final Set<String> CUSTOM_NAMES = new HashSet<>();
    private static final List<PaperCard> ENTRIES = new ArrayList<>();
    private static final PaperCard[] RULES = new PaperCard[2];
    private static PaperCard firstPlayer;
    private static boolean installed;

    private HordeMode() { }

    public record Setup(Health health, int deckSize) {
        public Setup {
            java.util.Objects.requireNonNull(health);
            if (!DECK_SIZES.contains(deckSize)) {
                throw new IllegalArgumentException("Horde deck size must be 100, 150 or 200");
            }
        }
    }

    public static int defaultDeckSize(final Health health) { return health == Health.DECK ? 150 : 100; }

    /** waveIndex is zero-based and counts active horde waves only. */
    static int dieSides(final int waveIndex) {
        return WAVE_DICE.get(Math.min(waveIndex, WAVE_DICE.size() - 1));
    }

    /** The command-zone card's rules identity is available on both host and guest views. */
    public static boolean usesDeckHealth(final PlayerView player) {
        final var command = player.getCommand();
        if (command != null) {
            for (final CardView card : command) {
                if ((RULES_PREFIX + Health.DECK.name()).equals(card.getName())) { return true; }
            }
        }
        return false;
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
        final String filter = "Card.named" + ENTRY_PREFIX + "1/1,Card.named" + ENTRY_PREFIX
                + "5/5,Card.named" + ENTRY_PREFIX + "10/10";
        for (final Health health : Health.values()) {
            final List<String> script = new ArrayList<>(List.of(
                    "Name:" + RULES_PREFIX + health.name(), "ManaCost:no cost", "Types:Enchantment",
                    "R:Event$ BeginPhase | ActiveZones$ Command | ValidPlayer$ You | Phase$ Draw | Skip$ True | Description$ The horde skips its draw step.",
                    "S:Mode$ CantDraw | ValidPlayer$ You | EffectZone$ Command",
                    "S:Mode$ CantBeCast | ValidCard$ " + filter + " | EffectZone$ Command",
                    "R:Event$ Moved | ActiveZones$ Command | ValidCard$ " + filter + " | Destination$ Battlefield,Stack | ReplaceWith$ ExileEntry",
                    "SVar:ExileEntry:DB$ ChangeZone | Defined$ ReplacedCard | Origin$ All | Destination$ Exile",
                    "Oracle:Three survivors take separate turns. Each gets three preparation turns. Roll D4, D6, D8, D10, D12, then D20 on successive active horde turns. Play that many total entries, including black spells. Zombies have no abilities or haste. Attacks choose random legal targets. "
                            + (health == Health.DECK ? "The horde's library is its health and its life total cannot change. Each damage dealt mills one card. An empty library defeats the horde immediately." : "The horde starts at 200 life. An empty library stops waves but does not defeat it. Normal poison, commander damage and alternate wins apply."),
                    "AI:RemoveDeck:All"));
            if (health == Health.DECK) {
                script.add("S:Mode$ CantChangeLife | ValidPlayer$ You | EffectZone$ Command");
                script.add("R:Event$ GameLoss | ActiveZones$ Command | ValidPlayer$ You | Layer$ CantHappen | Description$ The horde can only be defeated by an empty library.");
                script.add("R:Event$ GameWin | ActiveZones$ Command | ValidPlayer$ Opponent | Layer$ CantHappen | Description$ Survivors must empty the horde library to win.");
                // Preserve the confirmed empty-deck victory through Forge's early game-over check.
                script.add("R:Event$ GameLoss | ActiveZones$ Command | ValidPlayer$ Opponent | Layer$ CantHappen | IsPresent$ Card | PresentPlayer$ You | PresentZone$ Library | PresentCompare$ EQ0");
            }
            RULES[health.ordinal()] = custom(script);
        }
        // Forge's established first-player mechanism; no extra scheme/turn variant.
        firstPlayer = custom(List.of("Name:Power Play", "ManaCost:no cost", "Types:Conspiracy",
                "Oracle:The first survivor starts this Zombie Apocalypse scenario.", "AI:RemoveDeck:All"));
        installed = true;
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
        seat.addExtraCardsInCommandZone(new ArrayList<IPaperCard>(List.of(RULES[health.ordinal()])));
        seat.setPlayer(new HordePlayer(health));
        return seat;
    }

    /** Preserve survivor identities: the lobby maps them to their connected clients. */
    public static List<RegisteredPlayer> prepare(final List<RegisteredPlayer> original, final Setup setup) {
        if (original.size() != 4) { throw new IllegalArgumentException("Zombie Apocalypse requires four seats"); }
        install();
        final List<RegisteredPlayer> result = new ArrayList<>(original);
        for (int i = 0; i < HORDE_SEAT; i++) { result.get(i).setTeamNumber(0); }
        result.get(0).addExtraCardsInCommandZone(new ArrayList<IPaperCard>(List.of(firstPlayer)));
        result.set(HORDE_SEAT, hordeSeat(setup));
        return result;
    }

    public static NeoGame.Seating seating(final NeoFormat format, final Setup setup) {
        if (!appliesTo(format)) { throw new IllegalArgumentException("Unsupported horde format"); }
        install();
        return new NeoGame.Seating() {
            @Override public EnumSet<GameType> variants() { return EnumSet.of(format.getGameType()); }
            @Override public RegisteredPlayer human(final Deck deck, final int seats) {
                if (seats != 4) { throw new IllegalArgumentException("Zombie Apocalypse requires four seats"); }
                final RegisteredPlayer p = format.register(deck, seats);
                p.setTeamNumber(0);
                p.addExtraCardsInCommandZone(new ArrayList<IPaperCard>(List.of(firstPlayer)));
                return p;
            }
            @Override public RegisteredPlayer opponent(final int i, final Deck deck, final int seats) {
                if (i == 2) { return hordeSeat(setup); }
                final RegisteredPlayer p = format.register(deck, seats);
                p.setTeamNumber(0);
                return p;
            }
            @Override public LobbyPlayer player(final int i, final String profile) {
                return i == 2 ? new HordePlayer(setup.health()) : null;
            }
        };
    }

    /** Controller exists before opening hands/mulligans, and on every rematch. */
    private static final class HordePlayer extends LobbyPlayerAi {
        private final Health health;
        HordePlayer(final Health health) { super("Zombie Horde", Set.of()); this.health = health; }
        @Override public Player createIngamePlayer(final Game game, final int id) {
            final Player player = new Player(getName(), game, id);
            player.setFirstController(new HordeController(game, player, this, health));
            return player;
        }
        @Override public PlayerController createMindSlaveController(final Player master, final Player slave) {
            return new HordeController(slave.getGame(), slave, this, health);
        }
    }
}
