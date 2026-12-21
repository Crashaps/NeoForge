package forge.neo.horde;

import forge.deck.Deck;
import forge.item.PaperCard;
import forge.model.FModel;
import forge.util.MyRandom;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** A 100-card Zombie pool, shuffled and sampled for the selected deck size. */
final class ClassicHordeDeck {
    static final String ZOMBIE = "Classic Zombie Entry";
    static final String GIANT = "Classic Zombie Giant Entry";
    static final int DECK_SIZE = 75;
    static final List<String> MARKERS = List.of(ZOMBIE, GIANT);
    private static final Map<String, Integer> SPELLS = Map.ofEntries(
            Map.entry("Walking Corpse", 4), Map.entry("Shambling Ghast", 4),
            Map.entry("Diregraf Ghoul", 4), Map.entry("Undead Butler", 4),
            Map.entry("Lord of the Accursed", 3), Map.entry("Cemetery Reaper", 3),
            Map.entry("Fleshbag Marauder", 3), Map.entry("Murder", 3),
            Map.entry("Go for the Throat", 3), Map.entry("Victim of Night", 3),
            Map.entry("Barter in Blood", 2), Map.entry("Damnation", 2),
            Map.entry("Moan of the Unhallowed", 2));

    private ClassicHordeDeck() { }

    static Deck deck(final int size) {
        final List<PaperCard> pool = new ArrayList<>(100);
        add(pool, ZOMBIE, 55);
        add(pool, GIANT, 5);
        // Stable input order makes seeded games repeatable across Java processes.
        SPELLS.keySet().stream().sorted().forEach(name -> add(pool, name, SPELLS.get(name)));
        if (pool.size() != 100) { throw new IllegalStateException("Classic Zombie Horde needs a 100-card source pool"); }
        Collections.shuffle(pool, MyRandom.getRandom());
        final Deck deck = new Deck(HordeMode.CLASSIC_NAME);
        for (final PaperCard card : pool.subList(0, size)) {
            deck.getMain().add(card);
        }
        return deck;
    }

    private static void add(final List<PaperCard> pool, final String name, final int count) {
        final PaperCard card = FModel.getMagicDb().getCommonCards().getCard(name);
        if (card == null) { throw new IllegalStateException("Missing Classic Horde card: " + name); }
        for (int i = 0; i < count; i++) { pool.add(card); }
    }
}
