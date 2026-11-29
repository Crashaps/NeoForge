package forge.neo.match;

import forge.deck.Deck;
import forge.game.Game;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.neo.NeoBoot;
import forge.neo.horde.HordeController;
import forge.neo.horde.HordeMode;
import forge.neo.platform.NeoGuiBase;
import forge.util.MyRandom;

import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** The real local match path with a headless human and AI allies. */
public final class ClassicLocalMatchTest {
    private ClassicLocalMatchTest() { }

    public static void main(final String[] args) {
        try {
            GuiBase.setInterface(new NeoGuiBase());
            NeoBoot.prepareTexts();
            FModel.initialize(null, null);
            HordeMode.install();
            FModel.getPreferences().setPref(forge.localinstance.properties.ForgePreferences.FPref.MATCH_AI_TIMEOUT, "2");
            MyRandom.setRandom(new Random(2857));
            final Deck deck = new Deck("Local Classic survivor");
            deck.getMain().add(FModel.getMagicDb().getCommonCards().getCard("Island"), 60);
            final AtomicReference<String> crash = new AtomicReference<>();
            final AtomicBoolean shared = new AtomicBoolean();
            final AtomicBoolean waveOnFour = new AtomicBoolean();
            NeoGuiBase.setOnEngineCrash(crash::set);
            NeoGame.onUiForTest = ui -> ui.setAutoPlayHold(() -> {
                final Game game = ui.getGameView() == null ? null : ui.getGameView().getGame();
                if (game == null || game.getRegisteredPlayers().size() != 4) { return false; }
                final var horde = game.getRegisteredPlayers().get(3);
                final var survivor = game.getRegisteredPlayers().get(0);
                if (horde.getController() instanceof HordeController controller) {
                    shared.set(shared.get() || (survivor.getLife() == 60 && survivor.getSharedTeam().size() == 3
                            && horde.getSharedTeam().size() == 1));
                    waveOnFour.set(waveOnFour.get() || (game.getPhaseHandler().getTurn() == 4
                            && controller.rules().waves() == 1));
                }
                return false;
            });
            final HordeMode.Setup classic = HordeMode.Setup.classic();
            final NeoGame.Result result;
            try {
                result = NeoGame.play(deck, 3, NeoMatchUI.Mode.AUTO_PLAY, 100, false, null, null, true,
                        NeoFormat.STANDARD, List.of(deck, deck, new Deck("Horde placeholder")), 1,
                        HordeMode.seating(NeoFormat.STANDARD, classic));
            } finally {
                NeoGame.onUiForTest = null;
                NeoGuiBase.setOnEngineCrash(null);
            }
            if (crash.get() != null || !result.completed || !shared.get() || !waveOnFour.get()) {
                throw new AssertionError("Classic local match, expected 3v1, 60 shared life, wave on turn four and completion"
                        + " [completed=" + result.completed + ", shared=" + shared + ", waveOnFour=" + waveOnFour
                        + ", turns=" + result.turns + ", crash=" + crash.get() + "]");
            }
            System.out.println("PASS actual local Classic match, shared 60 life, three team setup turns, wave on turn four, winner="
                    + result.winner + ", turns=" + result.turns);
            System.exit(0);
        } catch (Throwable problem) {
            problem.printStackTrace();
            System.exit(1);
        }
    }
}
