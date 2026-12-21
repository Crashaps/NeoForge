package forge.neo.horde;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import forge.deck.Deck;
import forge.item.PaperCard;
import forge.model.FModel;
import forge.util.MyRandom;

/** The three curated card pools for the original Eldrazi Horde scenario. */
final class EldraziDecks {
    static final int MAIN_SIZE = 60;
    static final String BREACH_MARKER = "Eldrazi Breach";
    private static final String SCION = "Horde Eldrazi Scion";
    private static final String SPAWN = "Horde Eldrazi Spawn";
    private static final Map<String, String> TOKEN_SCRIPTS = Map.of(
            SCION, "c_1_1_eldrazi_scion_sac", SPAWN, "c_0_1_eldrazi_spawn_sac");
    private static final List<String> SWARM = List.of("Culling Drone", "Incubator Drone",
            "Eldrazi Aggressor", "Salvage Drone", "Nest Invader", "Kozilek's Predator", "Thought-Knot Seer");
    private static final List<String> BOSSES = List.of("Artisan of Kozilek", "World Breaker", "Elder Deep-Fiend");
    private static final List<String> REWARDS = List.of("Swords to Plowshares", "Unsummon", "Lightning Bolt",
            "Giant Growth", "Pacifism", "Go for the Throat");

    private EldraziDecks() { }

    static List<String> markerNames() { return List.of(SCION, SPAWN, BREACH_MARKER); }
    static String tokenScript(final String marker) { return TOKEN_SCRIPTS.get(marker); }
    static boolean isMarkedThreat(final String name) { return "Thought-Knot Seer".equals(name); }

    static Deck mainDeck(final int size) {
        final int extraGroups = (size - MAIN_SIZE) / 15;
        final int additionalThreats = extraGroups * 5;
        final Deck deck = new Deck("Eldrazi Horde");
        deck.getMain().add(card(SCION), 28 + extraGroups * 8);
        deck.getMain().add(card(SPAWN), 8 + extraGroups * 2);
        deck.getMain().add(card(BREACH_MARKER), 3);
        for (int i = 0; i < SWARM.size(); i++) {
            final String name = SWARM.get(i);
            final PaperCard creature = card(name);
            if (!creature.getRules().getType().isCreature()) { throw new IllegalStateException("Expected creature: " + name); }
            deck.getMain().add(creature, 3 + additionalThreats / SWARM.size() + (i < additionalThreats % SWARM.size() ? 1 : 0));
        }
        if (deck.getMain().countAll() != size) { throw new IllegalStateException("Invalid Eldrazi main deck size"); }
        return deck;
    }

    static List<PaperCard> shuffledBreach() {
        final List<PaperCard> cards = new ArrayList<>();
        for (final String name : BOSSES) {
            final PaperCard boss = card(name);
            if (!boss.getRules().getType().isCreature()) { throw new IllegalStateException("Expected boss creature: " + name); }
            cards.add(boss);
        }
        Collections.shuffle(cards, MyRandom.getRandom());
        return cards;
    }

    static List<PaperCard> shuffledBalance() {
        final List<PaperCard> cards = new ArrayList<>();
        for (final String name : REWARDS) {
            final PaperCard reward = card(name);
            if (reward.getRules().getType().isLand()) { throw new IllegalStateException("Balance reward must be a spell: " + name); }
            cards.add(reward);
            cards.add(reward);
        }
        Collections.shuffle(cards, MyRandom.getRandom());
        return cards;
    }

    private static PaperCard card(final String name) {
        final PaperCard card = FModel.getMagicDb().getCommonCards().getCard(name);
        if (card == null) { throw new IllegalStateException("Missing Eldrazi Horde card: " + name); }
        return card;
    }
}
