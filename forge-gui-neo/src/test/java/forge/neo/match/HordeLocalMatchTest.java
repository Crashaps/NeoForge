package forge.neo.match;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.neo.NeoBoot;
import forge.neo.horde.HordeController;
import forge.neo.horde.HordeMode;
import forge.neo.platform.NeoGuiBase;

/** Exercises the actual local launch path with its headless human pilot and two AI allies. */
public final class HordeLocalMatchTest {
    private HordeLocalMatchTest() { }
    public static void main(String[] args) {
        try {
            GuiBase.setInterface(new NeoGuiBase());
            NeoBoot.prepareTexts();
            FModel.initialize(null, null);
            HordeMode.install();
            FModel.getPreferences().setPref(forge.localinstance.properties.ForgePreferences.FPref.MATCH_AI_TIMEOUT, "2");
            forge.util.MyRandom.setRandom(new java.util.Random(731));
            AtomicBoolean wave = new AtomicBoolean();
            AtomicBoolean token = new AtomicBoolean();
            AtomicBoolean seats = new AtomicBoolean();
            AtomicReference<String> crash = new AtomicReference<>();
            NeoGuiBase.setOnEngineCrash(crash::set);
            NeoGame.onUiForTest = ui -> ui.setAutoPlayHold(() -> {
                Game game = ui.getGameView() == null ? null : ui.getGameView().getGame();
                if (game != null && game.getPlayers().size() == 4) {
                    Player horde = game.getPlayers().stream().filter(p -> p.getController() instanceof HordeController).findFirst().orElse(null);
                    if (horde != null) {
                        seats.set(horde.getCardsIn(ZoneType.Hand).isEmpty()
                                && game.getPlayers().stream().filter(p -> p != horde).allMatch(p -> p.isOpponentOf(horde)));
                        wave.set(wave.get() || ((HordeController) horde.getController()).rules().waves() > 0);
                        token.set(token.get() || !horde.getCreaturesInPlay().isEmpty());
                    }
                }
                return false;
            });
            Deck deck = new Deck("Headless Horde survivor");
            deck.getMain().add(FModel.getMagicDb().getCommonCards().getCard("Island"), 60);
            final var setup = new HordeMode.Setup(HordeMode.Health.DECK, 150);
            NeoGame.Result result;
            try {
                result = NeoGame.play(deck, 3, NeoMatchUI.Mode.AUTO_PLAY, 75, false, null, null, true,
                        NeoFormat.STANDARD, List.of((Deck) deck.copyTo("Ally 1"), (Deck) deck.copyTo("Ally 2"), HordeMode.deck(setup)),
                        1, HordeMode.seating(NeoFormat.STANDARD, setup));
            } finally {
                NeoGame.onUiForTest = null;
                NeoGuiBase.setOnEngineCrash(null);
            }
            check(crash.get() == null, "local match has no engine crash: " + crash.get());
            check(seats.get(), "local seating creates HordeController, zero-card horde hand and opposing survivors");
            check(wave.get() && token.get(), "local AUTO_PLAY advances through preparation into waves and tokens");
            check(result.completed, "local horde match completes within 75 seconds (turns=" + result.turns + ")");
            System.out.println("PASS local launch: AUTO_PLAY with human pilot, two AI allies and Horde; turns=" + result.turns + ", winner=" + result.winner);
            final Deck creatures = new Deck("Seeded creature survivor");
            creatures.getMain().add(FModel.getMagicDb().getCommonCards().getCard("Forest"), 24);
            for (String card : List.of("Llanowar Elves", "Elvish Mystic", "Grizzly Bears", "Runeclaw Bear",
                    "Lovestruck Beast", "Garruk's Companion", "Leatherback Baloth", "Dwynen's Elite", "Overrun")) {
                creatures.getMain().add(FModel.getMagicDb().getCommonCards().getCard(card), 4);
            }
            forge.util.MyRandom.setRandom(new java.util.Random(1138));
            final long started = System.nanoTime();
            final NeoGame.Result stronger = NeoGame.play(creatures, 3, NeoMatchUI.Mode.AUTO_PLAY, 135, false,
                    null, null, true, NeoFormat.STANDARD, List.of(creatures, creatures, HordeMode.deck(setup)),
                    1, HordeMode.seating(NeoFormat.STANDARD, setup));
            check(stronger.completed, "seeded creature table completes");
            System.out.printf(java.util.Locale.ROOT, "PASS seeded creature table; turns=%d, seconds=%.1f, winner=%s%n",
                    stronger.turns, (System.nanoTime() - started) / 1e9, stronger.winner);
            NeoGame.Seating base = HordeMode.seating(NeoFormat.STANDARD, setup);
            NeoGame.Seating finalEntry = new NeoGame.Seating() {
                @Override public java.util.EnumSet<forge.game.GameType> variants() { return base.variants(); }
                @Override public forge.game.player.RegisteredPlayer human(Deck chosen, int count) { return base.human(chosen, count); }
                @Override public forge.game.player.RegisteredPlayer opponent(int index, Deck chosen, int count) {
                    forge.game.player.RegisteredPlayer player = base.opponent(index, chosen, count);
                    if (index == 2) {
                        player.getDeck().getMain().clear();
                        player.getDeck().getMain().add(FModel.getMagicDb().getCommonCards().getCard("Horde Zombie 10/10"), 1);
                    }
                    return player;
                }
                @Override public forge.LobbyPlayer player(int index, String profile) { return base.player(index, profile); }
            };
            NeoGame.Result exhausted = NeoGame.play(deck, 3, NeoMatchUI.Mode.AUTO_PLAY, 75, false, null, null, true,
                    NeoFormat.STANDARD, List.of(deck, deck, HordeMode.deck(setup)), 1, finalEntry);
            check(exhausted.completed && !"Zombie Horde".equals(exhausted.winner), "real priority loop ends when final horde entry is consumed");
            check(exhausted.turns == 12, "final-entry victory occurs on first active wave, after all three preparation rounds");
            System.out.println("PASS local final-entry victory through complete priority loop; turns=" + exhausted.turns);
            System.exit(0);
        } catch (Throwable failure) { failure.printStackTrace(); System.exit(1); }
    }
    private static void check(boolean condition, String message) { if (!condition) { throw new AssertionError(message); } }
}
