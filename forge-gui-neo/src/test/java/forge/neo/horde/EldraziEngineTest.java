package forge.neo.horde;

import forge.game.GameEntityCounterTable;
import forge.game.ability.AbilityFactory;
import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.neo.NeoBoot;
import forge.neo.platform.ConsoleUiDispatcher;
import forge.neo.platform.NeoGuiBase;

import java.util.List;

/** Engine-level coverage for the new policies on the shared Horde runtime. */
public final class EldraziEngineTest {
    private EldraziEngineTest() { }

    public static void main(final String[] args) {
        try {
            GuiBase.setInterface(new NeoGuiBase(new ConsoleUiDispatcher()));
            NeoBoot.prepareTexts();
            FModel.initialize(null, null);
            HordeMode.install();
            openingCap();
            breachAndQuota();
            nativeCastTrigger();
            spellTax();
            exhaustedBreach();
            lastBreachDefeat();
            milledMarker();
            survivorLossPrecedesClear();
            EldraziBalanceTest.run();
            HordeDifficultyTest.eldrazi();
            System.exit(0);
        } catch (Throwable error) {
            error.printStackTrace();
            System.exit(1);
        }
    }

    private static HordeGameFixture fixture(final String... topFirst) {
        final HordeGameFixture f = new HordeGameFixture(HordeMode.Setup.eldrazi());
        require(HordeMode.usesDeckHealth(f.horde.getView()), "Eldrazi uses deck health");
        require(HordeMode.eldraziStatus(f.horde.getView()).equals(new HordeMode.EldraziStatus(0, 3, 12)),
                "first game view exposes only initial side-pile counts");
        require(f.rules.nextAction() == null, "preparation produces no wave");
        f.horde.getZone(ZoneType.Library).setCards(List.of());
        for (String name : topFirst) { f.add(name, 3, ZoneType.Library); }
        f.preparationRounds(3);
        f.activeMain(12);
        return f;
    }

    private static void openingCap() {
        final HordeGameFixture f = fixture("Horde Eldrazi Spawn", "Horde Eldrazi Scion",
                "Horde Eldrazi Scion", "Horde Eldrazi Spawn", "Horde Eldrazi Scion",
                "Horde Eldrazi Scion", "Horde Eldrazi Scion");
        for (int i = 0; i < 6; i++) { takeEntry(f); }
        require(f.horde.getCreaturesInPlay().size() == 6 && f.rules.entriesPlayed() == 6,
                "first six entries create six real creatures with printed token types");
        require(f.horde.getCreaturesInPlay().stream().filter(c -> c.isToken() && c.getName().startsWith("Eldrazi Spawn")
                && c.getNetPower() == 0 && c.getNetToughness() == 1).count() == 2,
                "Spawn uses the real Eldrazi Spawn token script");
        require(f.rules.waves() == 1 && f.rules.nextAction() == null, "opening second priority does not start another wave");
        require(f.horde.getCardsIn(ZoneType.Library).size() == 1, "first-wave cap leaves the seventh entry");
        f.game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN2, f.horde, false, 12);
        require(f.rules.nextAction() == null, "a second main phase cannot restart the wave");
        for (int i = 0; i < 10; i++) { f.add("Horde Eldrazi Scion", 3, ZoneType.Library); }
        f.activeMain(16);
        for (int i = 0; i < 10; i++) { takeEntry(f); }
        require(f.rules.nextAction() == null && f.horde.getCardsIn(ZoneType.Library).size() == 1,
                "later waves cap at ten entries if no non-token is revealed");
        System.out.println("PASS Eldrazi opening cap and real Spawn and Scion tokens");
    }

    private static void nativeCastTrigger() {
        final HordeGameFixture f = fixture("Horde Eldrazi Scion");
        f.add("Grizzly Bears", 3, ZoneType.Graveyard);
        final Card artisan = f.add("Artisan of Kozilek", 3, ZoneType.Exile);
        require(((HordeController) f.horde.getController()).castWaveSpell(artisan), "free Eldrazi cast uses Forge");
        settleStack(f);
        require(f.horde.getCreaturesInPlay().stream().anyMatch(c -> c.getName().equals("Grizzly Bears")),
                "Artisan's printed cast trigger returned a creature before the boss resolved");
        System.out.println("PASS native Eldrazi cast trigger resolves through Forge");
    }

    private static void spellTax() {
        final HordeGameFixture f = fixture("Culling Drone", "Horde Eldrazi Scion");
        f.add("Sphere of Resistance", 0, ZoneType.Battlefield);
        f.game.getAction().checkStaticAbilities();
        takeEntry(f);
        require(f.game.getStack().isEmpty() && f.horde.getCreaturesInPlay().isEmpty(), "unpayable additional mana is not ignored");
        require(f.horde.getCardsIn(ZoneType.Graveyard).stream().anyMatch(c -> c.getName().equals("Culling Drone"))
                && f.rules.entriesPlayed() == 1, "blocked spell is discarded and still uses its wave slot");
        System.out.println("PASS Eldrazi free casting still observes mandatory additional costs");
    }

    private static void exhaustedBreach() {
        final HordeGameFixture f = fixture("Eldrazi Breach", "Eldrazi Breach", "Eldrazi Breach", "Eldrazi Breach",
                "Horde Eldrazi Scion");
        takeEntry(f);
        settleStack(f);
        f.activeMain(16);
        takeEntry(f);
        settleStack(f);
        takeEntry(f);
        settleStack(f);
        require(f.rules.breaches() == 3 && HordeMode.eldraziStatus(f.horde.getView()).breachRemaining() == 0, "three bosses exhaust the pile");
        f.activeMain(20);
        takeEntry(f);
        require(f.rules.breaches() == 3 && f.rules.entriesPlayed() == 4 && f.game.getStack().isEmpty(),
                "an exhausted Breach marker consumes a slot without escalation");
        System.out.println("PASS exhausted Eldrazi Breach pile does not loop or escalate");
    }

    private static void breachAndQuota() {
        final HordeGameFixture f = fixture("Eldrazi Breach", "Nest Invader", "Culling Drone", "Salvage Drone");
        f.add("Forest", 0, ZoneType.Battlefield); // World Breaker has a legal cast trigger target.
        f.add("Grizzly Bears", 0, ZoneType.Battlefield); // Elder Deep-Fiend has a legal cast trigger target.
        f.add("Nest Invader", 3, ZoneType.Graveyard); // Artisan has a legal cast trigger target.
        takeEntry(f);
        require(f.rules.breaches() == 1 && HordeMode.eldraziStatus(f.horde.getView()).breachRemaining() == 2,
                "actual marker opens exactly one breach and updates its public count");
        final var stack = f.game.getStack();
        SpellAbility boss = stack.peekAbility();
        require(boss != null && boss.isSpell() && boss.getActivatingPlayer() == f.horde,
                "Breach puts an actual spell on the Forge stack");
        require(boss.getPayCosts().getCostMana().getMana().isZero(), "Breach boss is cast for free");
        final Card counter = f.add("Counterspell", 0, ZoneType.Hand);
        final SpellAbility counterEffect = AbilityFactory.getAbility("DB$ Counter | ValidTgts$ Card | TargetType$ Spell", counter);
        counterEffect.setActivatingPlayer(f.player(0));
        counterEffect.getTargets().add(boss);
        counterEffect.resolve();
        require(f.horde.getCardsIn(ZoneType.Graveyard).stream().anyMatch(c -> c.getName().equals(boss.getHostCard().getName())),
                "a card effect counters the boss before any cast trigger can move that card again");
        settleStack(f);
        require(f.rules.nextAction() == null && f.rules.entriesPlayed() == 1 && f.rules.breaches() == 1,
                "countering a boss does not undo the breach or change the current quota");
        require(HordeMode.eldraziStatus(f.horde.getView()).balanceRemaining() == 12, "countered boss creates no Balance offer");
        f.activeMain(16);
        takeEntry(f);
        settleStack(f);
        takeEntry(f);
        settleStack(f);
        require(f.rules.entriesPlayed() == 3 && f.rules.nextAction() == null,
                "breach raises the next wave quota from one to two non-tokens");
        System.out.println("PASS Eldrazi Breach free boss spell, counter and next-wave quota");
    }

    private static void lastBreachDefeat() {
        final HordeGameFixture f = fixture("Eldrazi Breach");
        takeEntry(f);
        f.game.runSBACheckedCommands();
        require(!f.game.isGameOver(), "empty library with a boss spell pending does not end the game");
        settleStack(f);
        require(!f.game.isGameOver() && f.horde.getCreaturesInPlay().size() == 1,
                "game continues when the last boss resolves");
        final Card boss = f.horde.getCreaturesInPlay().get(0);
        f.game.getAction().exile(boss, null, AbilityKey.newMap());
        f.game.getAction().checkStateEffects(true);
        require(f.game.isGameOver() && f.horde.hasLost(), "empty library and no creatures is a survivor win");
        require(f.rules.nextAction() == null, "no reward selection starts after the game has ended");
        System.out.println("PASS final Breach spell resolves before Eldrazi board-clear victory");
    }

    private static void milledMarker() {
        final HordeGameFixture f = fixture("Eldrazi Breach", "Horde Eldrazi Scion", "Horde Eldrazi Spawn");
        final Card source = f.add("Grizzly Bears", 0, ZoneType.Battlefield);
        f.horde.addDamageAfterPrevention(1, source, null, false, new GameEntityCounterTable());
        require(f.horde.getCardsIn(ZoneType.Graveyard).stream().anyMatch(c -> c.getName().equals("Eldrazi Breach")),
                "one damage mills the main-deck marker");
        require(f.rules.breaches() == 0 && HordeMode.eldraziStatus(f.horde.getView()).breachRemaining() == 3,
                "milling a marker never draws a boss");
        System.out.println("PASS damage mills only the main Eldrazi deck");
    }

    private static void survivorLossPrecedesClear() {
        final HordeGameFixture f = fixture("Horde Eldrazi Scion");
        f.game.getAction().exile(f.horde.getCardsIn(ZoneType.Library).get(0), null, AbilityKey.newMap());
        for (int i = 0; i < 3; i++) { f.player(i).setLife(0, null); }
        f.game.getAction().checkStateEffects(true);
        require(f.game.isGameOver() && f.game.getOutcome().isWinner(f.seats.get(3).getPlayer()),
                "if every survivor loses before the settled clear check, Eldrazi wins");
        System.out.println("PASS Eldrazi simultaneous defeat uses the scenario tie policy");
    }

    static void takeEntry(final HordeGameFixture f) {
        final SpellAbility action = f.rules.nextAction();
        require(action != null, "expected a Horde entry");
        require(((HordeController) f.horde.getController()).playChosenSpellAbility(action), "queue uses actual stack");
        f.game.getStack().resolveStack();
    }

    static void settleStack(final HordeGameFixture f) {
        for (int i = 0; i < 20 && !f.game.isGameOver(); i++) {
            f.game.getTriggerHandler().runWaitingTriggers();
            f.game.getStack().addAllTriggeredAbilitiesToStack();
            if (f.game.getStack().isEmpty()) { f.game.getAction().checkStateEffects(true); return; }
            f.game.getStack().resolveStack();
            f.game.getAction().checkStateEffects(true);
        }
        require(f.game.isGameOver(), "effects settled within fixture budget");
    }

    private static void require(final boolean test, final String description) {
        if (!test) { throw new AssertionError(description); }
    }
}
