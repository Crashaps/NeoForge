package forge.neo.horde;

import java.nio.file.Path;
import java.util.Random;
import forge.game.GameEntityCounterTable;
import forge.game.card.Card;
import forge.game.card.CardDamageTable;
import forge.game.combat.CombatUtil;
import forge.game.keyword.Keyword;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.localinstance.properties.ForgeConstants;
import forge.model.FModel;
import forge.neo.NeoBoot;
import forge.neo.platform.ConsoleUiDispatcher;
import forge.neo.platform.NeoGuiBase;
import forge.util.MyRandom;

/** Real-engine checks, launched only by scripts/check-horde.ps1. Never starts JavaFX. */
public final class HordeEngineTest {
    private static int passed;
    private HordeEngineTest() { }
    public static void main(String[] args) {
        try {
            GuiBase.setInterface(new NeoGuiBase(new ConsoleUiDispatcher()));
            NeoBoot.prepareTexts();
            Path isolated = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
            require(Path.of(ForgeConstants.USER_DIR).toAbsolutePath().normalize().startsWith(isolated),
                    "engine user directory stays inside isolated profile");
            require(Path.of(ForgeConstants.CACHE_DIR).toAbsolutePath().normalize().startsWith(isolated),
                    "engine cache directory stays inside isolated profile");
            FModel.initialize(null, null);
            require(FModel.getMagicDb().getCommonCards().getCard("Swamp") != null, "real card database loads");
            HordeMode.install();
            test("all three presets contain exactly 90 percent Zombies in both modes", HordeEngineTest::deckPresets);
            test("three preparation turns for every survivor", HordeEngineTest::preparation);
            test("dice ramp advances on active turns and stops rolling at an empty library", HordeEngineTest::diceRamp);
            test("opening D4 counts all entries; plain tokens have summoning sickness", HordeEngineTest::wave);
            test("real damage mills exactly one card per damage", HordeEngineTest::damage);
            test("empty library defeats deck-health horde immediately", HordeEngineTest::deckDefeat);
            test("life-health starts at 200 and survives empty library", HordeEngineTest::lifeHealth);
            test("horde casts targeted black spells on normal stack without mana", HordeEngineTest::blackSpell);
            test("mandatory attacks choose legal random survivors", HordeEngineTest::attacks);
            test("roll twelve consumes nine tokens and three black spell slots", HordeEngineTest::mixedWave);
            test("last marker creates token before deck-health defeat", HordeEngineTest::finalMarker);
            test("life-health uses normal life and poison loss; deck-health blocks both", HordeEngineTest::normalLosses);
            test("marker cannot be cast or reanimated and returns to library as supply", HordeEngineTest::markers);
            test("deck health blocks survivor alternate win; life health permits it", HordeEngineTest::alternateWin);
            test("simultaneous lethal damage settles library health before outcome", HordeEngineTest::simultaneousLethal);
            test("mass damage resolves before simultaneous defeat; empty draw is not swallowed", HordeEngineTest::damageAllAndDraw);
            test("aggregate attack restrictions produce legal declarations", HordeEngineTest::attackRestrictions);
            test("difficulty presets, Zombie deck composition, preparation, dice and combat options", HordeDifficultyTest::zombie);
            System.out.println("PASS " + passed + " horde engine tests");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }
    private static void deckPresets() {
        for (var health : HordeMode.Health.values()) {
            for (int size : HordeMode.DECK_SIZES) {
                var cards = HordeMode.deck(new HordeMode.Setup(health, size)).getMain().toFlatList();
                require(cards.size() == size, "deck contains the selected number of cards");
                var counts = cards.stream().collect(java.util.stream.Collectors.groupingBy(
                        forge.item.PaperCard::getName, java.util.stream.Collectors.counting()));
                require(counts.remove("Horde Zombie 1/1") == size * 80 / 100
                        && counts.remove("Horde Zombie 5/5") == size * 8 / 100
                        && counts.remove("Horde Zombie 10/10") == size * 2 / 100, "Zombie sizes scale with the preset");
                require(counts.size() == 5 && counts.values().stream().allMatch(n -> n == size / 50),
                        "ten percent removal is split evenly among five spells");
            }
        }
    }

    private static void diceRamp() {
        HordeGameFixture f = new HordeGameFixture(HordeMode.Health.LIFE);
        f.preparationRounds(3);
        final int[] dice = {4, 6, 8, 10, 12, 20, 20};
        for (int i = 0; i < dice.length; i++) {
            // Consecutive turn numbers also exercise the case of extra Horde turns.
            f.activeMain(12 + i);
            final boolean maximum = i % 2 == 0;
            seedRoll(dice[i], maximum ? dice[i] : 1);
            final SpellAbility first = f.rules.nextAction();
            require(first != null && f.rules.lastDieSides() == dice[i], "expected D" + dice[i]);
            require(f.rules.lastRoll() == (maximum ? dice[i] : 1), "roll reaches die endpoints");
            require(f.rules.nextAction() != null && f.rules.waves() == i + 1, "same turn does not reroll");
        }
        f.horde.getZone(ZoneType.Library).setCards(java.util.List.of());
        f.activeMain(30);
        require(f.rules.nextAction() == null && f.rules.waves() == dice.length, "empty life-mode deck stops rolls");
    }

    private static void seedRoll(int sides, int face) {
        int seed = 0;
        while (new Random(seed).nextInt(sides) != face - 1) { seed++; }
        MyRandom.setRandom(new Random(seed));
    }

    private static void preparation() {
        HordeGameFixture f = new HordeGameFixture(HordeMode.Health.DECK);
        f.activeMain(0);
        require(f.rules.nextAction() == null, "no wave before preparation");
        f.preparationRounds(2);
        f.activeMain(8);
        require(!f.rules.isActive() && f.rules.nextAction() == null, "two rounds do not activate horde");
        f.game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.CLEANUP, f.player(0), false, 9);
        f.game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.CLEANUP, f.player(1), false, 10);
        require(!f.rules.isActive(), "last survivor still needs their third turn");
        f.game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.CLEANUP, f.player(2), false, 11);
        require(f.rules.isActive(), "every survivor has completed three turns");
        require(f.player(0).isOpponentOf(f.horde) && !f.player(0).isOpponentOf(f.player(1)), "three survivors are allied against horde");
    }
    private static void wave() {
        HordeGameFixture f = new HordeGameFixture(HordeMode.Health.DECK);
        f.horde.getZone(ZoneType.Library).setCards(java.util.List.of());
        for (int i = 0; i < 5; i++) { f.add("Horde Zombie 1/1", 3, ZoneType.Library); }
        f.preparationRounds(3);
        f.activeMain(12);
        MyRandom.setRandom(new Random(7));
        SpellAbility first = f.rules.nextAction();
        require(first != null && f.rules.lastDieSides() == 4 && f.rules.lastRoll() >= 1 && f.rules.lastRoll() <= 4, "engine rolls D4");
        int roll = f.rules.lastRoll();
        int library = f.horde.getCardsIn(ZoneType.Library).size();
        ((HordeController) f.horde.getController()).playChosenSpellAbility(first);
        require(f.game.getStack().size() == 1, "wave action uses normal stack");
        require(f.rules.nextAction() == null, "next entry waits for stack to clear");
        f.game.getStack().resolveStack();
        for (int i = 1; i < roll; i++) {
            SpellAbility next = f.rules.nextAction();
            require(next != null, "each rolled slot is playable");
            next.resolve();
        }
        require(f.rules.nextAction() == null && f.rules.entriesPlayed() == roll, "one wave consumes exactly the rolled number of entries");
        require(f.horde.getCardsIn(ZoneType.Library).size() == library - roll, "each entry consumes one library card");
        require(f.rules.waves() == 1, "cannot reroll within same turn");
        require(!f.horde.getCreaturesInPlay().isEmpty(), "entries create real battlefield creatures");
        for (Card token : f.horde.getCreaturesInPlay()) {
            require(token.isToken() && token.getType().hasSubtype("Zombie"), "entry becomes Zombie token");
            require(!token.hasKeyword(Keyword.HASTE), "token has no haste");
            require(!CombatUtil.canAttack(token, f.player(0)), "new token cannot attack immediately");
        }
    }
    private static void damage() {
        HordeGameFixture f = new HordeGameFixture(HordeMode.Health.DECK);
        Card source = f.add("Vampire Nighthawk", 0, ZoneType.Battlefield);
        int library = f.horde.getCardsIn(ZoneType.Library).size();
        int life = f.player(0).getLife();
        dealDamage(f, source, 7);
        f.game.runSBACheckedCommands();
        require(f.horde.getCardsIn(ZoneType.Library).size() == library - 7, "seven damage mills seven cards");
        require(f.horde.getCardsIn(ZoneType.Graveyard).size() == 7, "damage mills cards into graveyard");
        require(f.horde.getLife() == 200 && f.player(0).getLife() == life + 7, "Horde life stays fixed while survivor lifelink works");
        require(HordeMode.usesDeckHealth(f.horde.getView())
                && f.horde.getView().getZoneSize(ZoneType.Library) == library - 7
                && !HordeMode.usesDeckHealth(f.player(0).getView()), "view supplies deck health only for the Horde");
        f.horde.setLife(1, null);
        f.horde.setLife(300, null);
        require(f.horde.getLife() == 200 && f.horde.getZone(ZoneType.Library).size() == library - 7,
                "direct life changes affect neither counter");
        f.add("Glacial Chasm", 3, ZoneType.Battlefield);
        f.game.getAction().checkStaticAbilities();
        dealDamage(f, source, 7);
        require(f.horde.getZone(ZoneType.Library).size() == library - 7 && f.player(0).getLife() == life + 7,
                "fully prevented damage does not mill or gain lifelink life");
    }

    private static void dealDamage(HordeGameFixture f, Card source, int amount) {
        CardDamageTable damage = new CardDamageTable();
        damage.put(source, f.horde, amount);
        f.game.getAction().dealDamage(false, damage, new CardDamageTable(), new GameEntityCounterTable(), null);
    }
    private static void deckDefeat() {
        HordeGameFixture f = new HordeGameFixture(HordeMode.Health.DECK);
        for (Card card : new java.util.ArrayList<Card>(f.horde.getCardsIn(ZoneType.Library))) {
            f.game.getAction().moveTo(ZoneType.Exile, card, null, forge.game.ability.AbilityKey.newMap());
        }
        f.game.runSBACheckedCommands();
        require(f.horde.hasLost() && f.game.isGameOver(), "empty deck ends game before next draw");
        require(f.game.getOutcome().isWinner(f.seats.get(0).getPlayer()), "survivors win together");
    }
    private static void lifeHealth() {
        HordeGameFixture f = new HordeGameFixture(HordeMode.Health.LIFE);
        require(f.horde.getLife() == 200, "alternate mode starts at 200 life");
        int library = f.horde.getZone(ZoneType.Library).size();
        dealDamage(f, f.add("Grizzly Bears", 0, ZoneType.Battlefield), 7);
        require(f.horde.getLife() == 193 && f.horde.getZone(ZoneType.Library).size() == library
                && !HordeMode.usesDeckHealth(f.horde.getView()), "life mode retains ordinary damage and life display");
        for (Card card : new java.util.ArrayList<Card>(f.horde.getCardsIn(ZoneType.Library))) {
            f.game.getAction().moveTo(ZoneType.Exile, card, null, forge.game.ability.AbilityKey.newMap());
        }
        f.game.runSBACheckedCommands();
        require(!f.horde.hasLost() && !f.game.isGameOver(), "empty library is not life-health defeat");
    }
    private static void blackSpell() {
        HordeGameFixture f = new HordeGameFixture(HordeMode.Health.LIFE);
        f.activeMain(12);
        Card target = f.add("Grizzly Bears", 0, ZoneType.Battlefield);
        Card murder = f.add("Murder", 3, ZoneType.Library);
        require(((HordeController) f.horde.getController()).castWaveSpell(murder), "Murder casts for free");
        require(f.game.getStack().size() == 1, "black spell remains on stack for responses");
        SpellAbility spell = f.game.getStack().peekAbility();
        require(spell.getTargets().getTargetCards().contains(target), "spell selects legal opposing creature");
        Card counterspell = f.add("Counterspell", 0, ZoneType.Hand);
        require(spell.isCounterableBy(counterspell.getFirstSpellAbility()), "ordinary counterspell may counter horde spell");
        f.game.getStack().resolveStack();
        require(target.getZone().is(ZoneType.Graveyard), "normal engine resolution destroys target");
        require(f.horde.getCardsIn(ZoneType.Graveyard).stream().anyMatch(c -> c.getName().equals("Murder")), "resolved spell goes to graveyard");
        HordeGameFixture ownOnly = new HordeGameFixture(HordeMode.Health.LIFE);
        ownOnly.activeMain(12);
        Card own = ownOnly.add("Grizzly Bears", 3, ZoneType.Battlefield);
        Card removal = ownOnly.add("Murder", 3, ZoneType.Library);
        require(!((HordeController) ownOnly.horde.getController()).castWaveSpell(removal), "horde skips removal when only its own creatures are legal targets");
        require(own.getZone().is(ZoneType.Battlefield), "horde removal cannot destroy its own zombie army");
    }
    private static void attacks() {
        HordeGameFixture f = new HordeGameFixture(HordeMode.Health.LIFE);
        f.preparationRounds(3);
        f.game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS, f.horde, false, 12);
        Card creature = f.add("Grizzly Bears", 3, ZoneType.Battlefield);
        creature.setSickness(false);
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        MyRandom.setRandom(new Random(19));
        for (int i = 0; i < 48; i++) {
            forge.game.combat.Combat combat = new forge.game.combat.Combat(f.horde);
            ((HordeController) f.horde.getController()).declareAttackers(f.horde, combat);
            require(combat.getAttackers().contains(creature), "legal creature must attack");
            forge.game.GameEntity defender = combat.getDefenderByAttacker(creature);
            require(CombatUtil.canAttack(creature, defender), "selected defender is legal");
            seen.add(defender.getId());
        }
        require(seen.size() == 3, "seeded attacks select all three legal survivors");
    }
    private static void mixedWave() {
        HordeGameFixture f = new HordeGameFixture(HordeMode.Health.LIFE);
        f.preparationRounds(3);
        for (int i = 0; i < 5; i++) {
            f.activeMain(12 + i * 4);
            require(f.rules.nextAction() != null, "advance to wave six");
        }
        f.horde.getZone(ZoneType.Library).setCards(java.util.List.of());
        for (int i = 0; i < 3; i++) { f.add("Murder", 3, ZoneType.Library); }
        for (int i = 0; i < 3; i++) {
            f.add("Horde Zombie 1/1", 3, ZoneType.Library);
            f.add("Horde Zombie 5/5", 3, ZoneType.Library);
            f.add("Horde Zombie 10/10", 3, ZoneType.Library);
        }
        f.activeMain(32);
        seedRoll(20, 12);
        for (int i = 0; i < 12; i++) {
            SpellAbility entry = f.rules.nextAction();
            require(entry != null, "all twelve mixed entries are offered");
            entry.resolve();
            while (!f.game.getStack().isEmpty()) { f.game.getStack().resolveStack(); }
        }
        require(f.rules.lastRoll() == 12 && f.rules.entriesPlayed() == 12, "engine D20 twelve means twelve total entries");
        // No opposing creatures exist, so the three Murder slots are consumed without casting.
        require(f.horde.getCardsIn(ZoneType.Graveyard).size() == 3, "three uncastable black spells still consume slots");
        require(f.horde.getCreaturesInPlay().size() == 9, "twelve mixed entries create nine tokens");
        for (int size : new int[] {1, 5, 10}) {
            require(f.horde.getCreaturesInPlay().stream().filter(c -> c.getNetPower() == size && c.getNetToughness() == size).count() == 3,
                    "three plain tokens of size " + size);
        }
        for (Card token : f.horde.getCreaturesInPlay()) { require(token.getKeywords().isEmpty(), "Zombie tokens have no abilities"); }
        require(f.rules.nextAction() == null, "no thirteenth entry or extra roll");
    }
    private static void finalMarker() {
        HordeGameFixture f = new HordeGameFixture(HordeMode.Health.DECK);
        f.horde.getZone(ZoneType.Library).setCards(java.util.List.of());
        f.add("Horde Zombie 10/10", 3, ZoneType.Library);
        f.preparationRounds(3);
        f.activeMain(12);
        seedRoll(4, 4);
        f.rules.nextAction().resolve();
        require(f.horde.getCreaturesInPlay().size() == 1 && f.rules.lastRoll() == 4 && f.rules.nextAction() == null,
                "only the final marker is played when the roll is larger than the remaining library");
        f.game.runSBACheckedCommands();
        require(f.game.isGameOver() && f.horde.hasLost(), "then empty library defeats horde at same settlement");
    }
    private static void normalLosses() {
        for (HordeMode.Health health : HordeMode.Health.values()) {
            HordeGameFixture life = new HordeGameFixture(health);
            life.horde.setLife(0, null);
            life.game.getAction().checkGameOverCondition();
            require(life.horde.hasLost() == (health == HordeMode.Health.LIFE), "zero life behavior for " + health);
            HordeGameFixture poison = new HordeGameFixture(health);
            poison.horde.setPoisonCounters(10, poison.player(0));
            poison.game.getAction().checkGameOverCondition();
            require(poison.horde.hasLost() == (health == HordeMode.Health.LIFE), "ten poison behavior for " + health);
        }
    }
    private static void markers() {
        HordeGameFixture f = new HordeGameFixture(HordeMode.Health.LIFE);
        f.activeMain(12);
        Card marker = f.add("Horde Zombie 5/5", 0, ZoneType.Hand);
        f.game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, f.player(0), false, 12);
        SpellAbility original = marker.getFirstSpellAbility();
        if (original != null) {
            SpellAbility free = original.copyWithNoManaCost(f.player(0));
            free.setActivatingPlayer(f.player(0));
            require(!free.canPlay(), "even free-cast marker is forbidden");
        }
        require(original == null || !original.canPlay(), "marker has no playable spell ability");
        Card moved = f.game.getAction().moveTo(ZoneType.Battlefield, marker, null, forge.game.ability.AbilityKey.newMap());
        require(!moved.isInPlay(), "sorcery marker cannot enter battlefield through reanimation");
        require(f.player(0).getCreaturesInPlay().isEmpty(), "reanimation creates no token");
        moved = f.game.getAction().moveTo(ZoneType.Exile, moved, null, forge.game.ability.AbilityKey.newMap());
        require(f.player(0).getCardsIn(ZoneType.Exile).stream().anyMatch(c -> c.getName().equals("Horde Zombie 5/5")), "marker can be exiled as a real card");
        int library = f.player(0).getCardsIn(ZoneType.Library).size();
        f.game.getAction().moveTo(ZoneType.Library, moved, null, forge.game.ability.AbilityKey.newMap());
        require(f.player(0).getCardsIn(ZoneType.Library).size() == library + 1, "returned marker occupies one real library slot");
        require(f.player(0).getCreaturesInPlay().isEmpty(), "returning marker to supply creates no free token");
    }
    private static void alternateWin() {
        for (HordeMode.Health health : HordeMode.Health.values()) {
            HordeGameFixture f = new HordeGameFixture(health);
            f.player(0).altWinBySpellEffect("Laboratory Maniac");
            f.game.getAction().checkGameOverCondition();
            require(f.game.isGameOver() == (health == HordeMode.Health.LIFE), "alternate win behavior for " + health);
            if (health == HordeMode.Health.LIFE) { require(f.game.getOutcome().isWinner(f.seats.get(0).getPlayer()), "survivor alternate win resolves normally"); }
        }
    }
    private static void simultaneousLethal() {
        HordeGameFixture empty = new HordeGameFixture(HordeMode.Health.DECK);
        Card source = empty.add("Grizzly Bears", 0, ZoneType.Battlefield);
        int size = empty.horde.getCardsIn(ZoneType.Library).size();
        empty.horde.addDamageAfterPrevention(size, source, null, false, new GameEntityCounterTable());
        for (int i = 0; i < 3; i++) { empty.player(i).setLife(0, null); }
        empty.game.getAction().checkStateEffects(false);
        require(empty.game.isGameOver() && empty.horde.hasLost(), "lethal damage empties library before survivor defeat is applied");
        require(empty.game.getOutcome().isWinner(empty.seats.get(0).getPlayer()), "simultaneous library depletion gives survivor victory");
        HordeGameFixture survives = new HordeGameFixture(HordeMode.Health.DECK);
        Card other = survives.add("Grizzly Bears", 0, ZoneType.Battlefield);
        survives.horde.addDamageAfterPrevention(1, other, null, false, new GameEntityCounterTable());
        for (int i = 0; i < 3; i++) { survives.player(i).setLife(0, null); }
        survives.game.getAction().checkStateEffects(false);
        require(survives.horde.getCardsIn(ZoneType.Library).size() == 149, "nonlethal horde damage still mills before ending game");
        require(survives.game.isGameOver() && survives.game.getOutcome().isWinner(survives.seats.get(3).getPlayer()), "surviving horde defeats dead survivors after settlement");
    }
    private static void damageAllAndDraw() {
        HordeGameFixture f = new HordeGameFixture(HordeMode.Health.DECK);
        Card hurricane = f.add("Hurricane", 0, ZoneType.Hand);
        SpellAbility damage = forge.game.ability.AbilityFactory.getAbility("DB$ DamageAll | NumDmg$ 150 | ValidPlayers$ Player", hurricane);
        damage.setActivatingPlayer(f.player(0));
        forge.game.ability.AbilityUtils.resolve(damage);
        f.game.getAction().checkStateEffects(false);
        require(f.game.isGameOver() && f.horde.hasLost(), "actual DamageAll engine resolution depletes deck before lethal survivor outcome");
        require(f.game.getOutcome().isWinner(f.seats.get(0).getPlayer()), "survivor wins simultaneous full-damage resolution");
        HordeGameFixture draw = new HordeGameFixture(HordeMode.Health.DECK);
        forge.game.player.Player victim = draw.player(0);
        Card source = draw.add("Grizzly Bears", 0, ZoneType.Battlefield);
        draw.horde.addDamageAfterPrevention(1, source, null, false, new GameEntityCounterTable());
        draw.player(0).getZone(ZoneType.Library).setCards(java.util.List.of());
        draw.player(0).drawCard();
        draw.game.getAction().checkStateEffects(false);
        require(victim.hasLost(), "nonlethal horde damage cannot shield one-shot empty-draw loss");
    }
    private static void attackRestrictions() {
        for (String restriction : new String[] {"Silent Arbiter", "Crawlspace"}) {
            HordeGameFixture f = new HordeGameFixture(HordeMode.Health.LIFE);
            f.preparationRounds(3);
            f.game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS, f.horde, false, 12);
            for (int i = 0; i < 6; i++) { f.add("Grizzly Bears", 3, ZoneType.Battlefield).setSickness(false); }
            for (int i = 0; i < 3; i++) { f.add(restriction, i, ZoneType.Battlefield); }
            f.game.getAction().checkStaticAbilities();
            forge.game.combat.Combat combat = new forge.game.combat.Combat(f.horde);
            ((HordeController) f.horde.getController()).declareAttackers(f.horde, combat);
            require(CombatUtil.validateAttackers(combat), restriction + " yields globally legal attack");
            if (restriction.equals("Silent Arbiter")) { require(combat.getAttackers().size() <= 1, "Silent Arbiter caps total attackers at one"); }
        }
    }
    private static void test(String name, Runnable test) { test.run(); passed++; System.out.println("PASS " + name); }
    static void require(boolean condition, String message) {
        if (!condition) { throw new AssertionError(message); }
    }
}
