package forge.neo.match;

import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.Game;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.neo.NeoBoot;
import forge.neo.horde.HordeController;
import forge.neo.horde.HordeMode;
import forge.neo.platform.ConsoleUiDispatcher;
import forge.neo.platform.NeoGuiBase;
import forge.util.MyRandom;

import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises customized seats and waves through the actual local game launcher. */
public final class HordeDifficultyLocalMatchTest {
    private HordeDifficultyLocalMatchTest() { }

    private record Opening(int turn, int die, int survivorLife, int teamSize) { }

    public static void main(final String[] args) {
        try {
            GuiBase.setInterface(new NeoGuiBase(new ConsoleUiDispatcher()));
            NeoBoot.prepareTexts();
            FModel.initialize(null, null);
            HordeMode.install();
            FModel.getPreferences().setPref(FPref.MATCH_AI_TIMEOUT, "2");
            FModel.getPreferences().setPref(FPref.MATCH_AI_FLAT_MONTE_CARLO, "false");

            final Deck constructed = islands("Constructed survivors", 60);
            final var zombie = new HordeMode.Setup(HordeMode.Health.DECK, 100)
                    .withPreparationRounds(0).withRamp(HordeMode.Ramp.D20).withHaste(HordeMode.Haste.GRANTED);
            final Opening zombieOpening = play(constructed, NeoFormat.STANDARD, zombie, 501);
            require(zombieOpening.turn() == 4 && zombieOpening.die() == 20 && zombieOpening.teamSize() == 1,
                    "Constructed sees a d20 on the Horde's first scheduled turn: " + zombieOpening);
            System.out.println("PASS local customized Zombie Apocalypse starts with its d20 wave on turn four");

            final Deck commander = islands("Commander survivors", 99);
            commander.getOrCreate(DeckSection.Commander)
                    .add(FModel.getMagicDb().getCommonCards().getCard("Talrand, Sky Summoner"));
            final var classic = HordeMode.Setup.classic().withPreparationRounds(0).withSharedLife(40);
            final Opening classicOpening = play(commander, NeoFormat.COMMANDER, classic, 802);
            require(classicOpening.turn() == 2 && classicOpening.teamSize() == 3 && classicOpening.survivorLife() == 40,
                    "Commander sees a shared life pool of 40 on the Horde's first scheduled turn: " + classicOpening);
            System.out.println("PASS local customized Classic Commander starts on turn two with 40 shared life");
            System.exit(0);
        } catch (final Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static Deck islands(final String name, final int count) {
        final Deck deck = new Deck(name);
        deck.getMain().add(FModel.getMagicDb().getCommonCards().getCard("Island"), count);
        return deck;
    }

    private static Opening play(final Deck deck, final NeoFormat format, final HordeMode.Setup setup, final long seed) {
        final AtomicReference<String> crash = new AtomicReference<>();
        final AtomicReference<Opening> opening = new AtomicReference<>();
        NeoGuiBase.setOnEngineCrash(crash::set);
        NeoGame.onUiForTest = ui -> ui.setAutoPlayHold(() -> {
            final Game game = ui.getGameView() == null ? null : ui.getGameView().getGame();
            if (game != null && game.getRegisteredPlayers().size() == 4) {
                final var horde = game.getRegisteredPlayers().get(3);
                final var survivor = game.getRegisteredPlayers().get(0);
                if (horde.getController() instanceof HordeController controller && controller.rules().waves() == 1
                        && horde.getCardsIn(ZoneType.Library).size() < setup.deckSize()) {
                    opening.compareAndSet(null, new Opening(game.getPhaseHandler().getTurn(), controller.rules().lastDieSides(),
                            survivor.getLife(), survivor.getSharedTeam().size()));
                }
            }
            return false;
        });
        MyRandom.setRandom(new Random(seed));
        final NeoGame.Result result;
        try {
            result = NeoGame.play(deck, 3, NeoMatchUI.Mode.AUTO_PLAY, 80, false, null, null, true,
                    format, List.of(deck, deck, HordeMode.deck(setup)), 1, HordeMode.seating(format, setup));
        } finally {
            NeoGame.onUiForTest = null;
            NeoGuiBase.setOnEngineCrash(null);
        }
        require(crash.get() == null, "no engine crash: " + crash.get());
        require(result.completed && opening.get() != null, "customized local match completes and records its first wave");
        return opening.get();
    }

    private static void require(final boolean condition, final String description) {
        if (!condition) { throw new AssertionError(description); }
    }
}
