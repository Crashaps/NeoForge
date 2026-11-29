package forge.neo.horde;

import java.util.ArrayList;
import java.util.List;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.zone.ZoneType;
import forge.item.IPaperCard;
import forge.item.PaperCard;
import forge.model.FModel;
import forge.player.GamePlayerUtil;

/** A real Forge game without starting its priority loop or any GUI. */
final class HordeGameFixture {
    List<RegisteredPlayer> seats = new ArrayList<>();
    final Game game;
    final Player horde;
    final HordeRules rules;
    HordeGameFixture(HordeMode.Health health) {
        this(new HordeMode.Setup(health, HordeMode.defaultDeckSize(health)));
    }

    HordeGameFixture(HordeMode.Setup setup) {
        for (int i = 0; i < 3; i++) {
            Deck deck = new Deck("Survivor " + i);
            deck.getMain().add(FModel.getMagicDb().getCommonCards().getCard("Swamp"), 60);
            seats.add(new RegisteredPlayer(deck).setPlayer(GamePlayerUtil.createAiPlayer("Survivor " + i)));
        }
        seats.add(HordeMode.hordeSeat(setup));
        seats = HordeMode.prepare(seats, setup);
        game = new Match(new GameRules(GameType.Constructed), seats, "Horde engine test").createGame();
        horde = player(3);
        rules = ((HordeController) horde.getController()).rules();
        for (int i = 0; i < seats.size(); i++) {
            for (PaperCard paper : seats.get(i).getDeck().getMain().toFlatList()) { add(paper, i, ZoneType.Library); }
            for (IPaperCard paper : seats.get(i).getExtraCardsInCommandZone()) {
                player(i).getZone(ZoneType.Command).add(Card.fromPaperCard(paper, player(i)));
            }
        }
        game.setAge(GameStage.Play);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, player(0), false, 1);
        game.getAction().checkStaticAbilities();
    }
    Player player(int index) { return game.getPlayers().get(index); }
    Card add(String name, int player, ZoneType zone) {
        return add(FModel.getMagicDb().getCommonCards().getCard(name), player, zone);
    }
    Card add(PaperCard paper, int player, ZoneType zone) {
        Card card = Card.fromPaperCard(paper, player(player));
        player(player).getZone(zone).add(card);
        return card;
    }
    void preparationRounds(int rounds) {
        for (int round = 0; round < rounds; round++) {
            for (int survivor = 0; survivor < 3; survivor++) {
                game.getPhaseHandler().devModeSet(PhaseType.CLEANUP, player(survivor), false, round * 4 + survivor + 1);
            }
        }
    }
    void activeMain(int turn) { game.getPhaseHandler().devModeSet(PhaseType.MAIN1, horde, false, turn); }
}
