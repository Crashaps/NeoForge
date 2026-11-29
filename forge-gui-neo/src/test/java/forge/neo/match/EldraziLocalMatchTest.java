package forge.neo.match;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.neo.NeoBoot;
import forge.neo.horde.HordeController;
import forge.neo.horde.HordeMode;
import forge.neo.platform.NeoGuiBase;
import forge.util.MyRandom;

import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

/** Two seeded matches using the same launch path as local Horde play. */
public final class EldraziLocalMatchTest {
    private EldraziLocalMatchTest() { }

    public static void main(final String[] args) {
        try {
            GuiBase.setInterface(new NeoGuiBase());
            NeoBoot.prepareTexts();
            FModel.initialize(null, null);
            HordeMode.install();
            FModel.getPreferences().setPref(FPref.MATCH_AI_TIMEOUT, "2");
            final Deck slow = new Deck("All-land survivors");
            add(slow, "Island", 60);
            play(slow, 3313);
            final Deck faster = new Deck("Creature survivors");
            add(faster, "Forest", 24);
            for (var name : List.of("Llanowar Elves", "Elvish Mystic", "Grizzly Bears", "Runeclaw Bear",
                    "Lovestruck Beast", "Garruk's Companion", "Leatherback Baloth", "Dwynen's Elite", "Overrun")) {
                add(faster, name, 4);
            }
            play(faster, 2027);
            System.exit(0);
        } catch (Throwable problem) {
            problem.printStackTrace();
            System.exit(1);
        }
    }

    private static void play(final Deck deck, final int seed) {
        final HordeMode.Setup setup = HordeMode.Setup.eldrazi();
        final AtomicReference<String> crash = new AtomicReference<>();
        final MatchStats stats = new MatchStats();
        NeoGuiBase.setOnEngineCrash(crash::set);
        NeoGame.onUiForTest = ui -> ui.setAutoPlayHold(() -> {
            final Game game = ui.getGameView() == null ? null : ui.getGameView().getGame();
            if (game != null) { stats.observe(game); }
            return false;
        });
        MyRandom.setRandom(new Random(seed));
        final long start = System.nanoTime();
        final NeoGame.Result result;
        try {
            result = NeoGame.play(deck, 3, NeoMatchUI.Mode.AUTO_PLAY, 105, false, null, null, true,
                    NeoFormat.STANDARD, List.of(deck, deck, HordeMode.deck(setup)), 1,
                    HordeMode.seating(NeoFormat.STANDARD, setup));
        } finally {
            NeoGame.onUiForTest = null;
            NeoGuiBase.setOnEngineCrash(null);
        }
        require(crash.get() == null, "engine crash: " + crash.get());
        require(result.completed && stats.waves > 0 && stats.opening > 0 && stats.opening <= 6
                && stats.peak > 0, "real game reached the capped Eldrazi opening and completed: " + result.turns);
        System.out.printf(Locale.ROOT,
                "PASS %s, seed=%d, opening=%d, waves=%d, firstBreachTurn=%d, rewardsCast=%d, peakHorde=%d, turns=%d, seconds=%.1f, winner=%s%n",
                deck.getName(), seed, stats.opening, stats.waves, stats.firstBreachTurn, stats.rewardsCast,
                stats.peak, result.turns, (System.nanoTime() - start) / 1e9, result.winner);
    }

    private static final class MatchStats {
        private int opening;
        private int waves;
        private int firstBreachTurn;
        private int rewardsCast;
        private int peak;
        private Game observed;

        // The autopilot callback only reads state from the engine's active match.
        private void observe(final Game game) {
            if (observed != game) {
                observed = game;
                game.subscribeToEvents(new Object() {
                    @com.google.common.eventbus.Subscribe public void changed(final forge.game.event.GameEvent event) {
                        if (event instanceof forge.game.event.GameEventCardChangeZone move
                                && move.from() != null && move.from().zoneType() == ZoneType.Exile
                                && move.to() != null && move.to().zoneType() == ZoneType.Stack && move.card() != null
                                && move.card().getExiledWith() != null
                                && move.card().getExiledWith().getName().startsWith("Balance reward: ")) {
                            rewardsCast++;
                        }
                    }
                });
            }
            final var horde = game.getRegisteredPlayers().stream()
                    .filter(player -> player.getName().equals("Eldrazi Horde")).findFirst().orElse(null);
            if (horde == null || !(horde.getController() instanceof HordeController controller)) { return; }
            waves = Math.max(waves, controller.rules().waves());
            if (waves <= 1) { opening = Math.max(opening, controller.rules().entriesPlayed()); }
            if (firstBreachTurn == 0 && controller.rules().breaches() > 0) {
                firstBreachTurn = game.getPhaseHandler().getTurn();
            }
            peak = Math.max(peak, horde.getCardsIn(ZoneType.Battlefield).size());
        }
    }

    private static void add(final Deck deck, final String name, final int count) {
        deck.getMain().add(FModel.getMagicDb().getCommonCards().getCard(name), count);
    }

    private static void require(final boolean ok, final String message) {
        if (!ok) { throw new AssertionError(message); }
    }
}
