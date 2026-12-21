package forge.neo.horde;

import forge.ai.simulation.GameCopier;
import forge.game.ability.AbilityFactory;
import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.keyword.Keyword;
import forge.game.phase.PhaseType;
import forge.game.replacement.ReplacementResult;
import forge.game.replacement.ReplacementType;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbilityMustAttack;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.neo.NeoBoot;
import forge.neo.platform.ConsoleUiDispatcher;
import forge.neo.platform.NeoGuiBase;

import java.util.List;

/** Focused, real-engine probes for the rules specific to Classic. */
public final class ClassicEngineTest {
    private ClassicEngineTest() { }

    public static void main(final String[] args) {
        try {
            GuiBase.setInterface(new NeoGuiBase(new ConsoleUiDispatcher()));
            NeoBoot.prepareTexts();
            FModel.initialize(null, null);
            HordeMode.install();
            sharedPreparation();
            revealAndCounter();
            copiedCombatWithLord();
            bounce();
            terminalTokens();
            ClassicManaTest.run();
            HordeDifficultyTest.classic();
            System.exit(0);
        } catch (Throwable error) {
            error.printStackTrace();
            System.exit(1);
        }
    }

    private static void sharedPreparation() {
        final var f = new HordeGameFixture(HordeMode.Setup.classic());
        require(f.game.getRules().hasSharedTeamTurns() && f.player(0).getSharedTeam().size() == 3
                && f.horde.getSharedTeam().size() == 1, "actual Classic setup shares only the survivors");
        require(f.player(0).getLife() == 60 && f.player(1).getLife() == 60 && f.player(2).getLife() == 60,
                "60 shared life at setup");
        require(f.horde.getCardsIn(ZoneType.Library).size() == 75, "75 cards drawn from Classic pool");
        cleanup(f, 1);
        cleanup(f, 1);
        cleanup(f, 2);
        require(!f.rules.isActive(), "repeated cleanup has not increased the team counter");
        require(f.game.getReplacementHandler().run(ReplacementType.BeginTurn, AbilityKey.mapFromAffected(f.horde))
                != ReplacementResult.NotReplaced, "Forge skips a Horde turn during preparation");
        cleanup(f, 3);
        require(f.rules.isActive(), "exactly three completed team turns enable Classic");
        require(f.game.getReplacementHandler().run(ReplacementType.BeginTurn, AbilityKey.mapFromAffected(f.horde))
                == ReplacementResult.NotReplaced, "Forge permits the first active Horde turn after preparation");
        System.out.println("PASS Classic seating and three deduplicated team preparation turns");
    }

    private static void revealAndCounter() {
        final var f = ready(ClassicHordeDeck.ZOMBIE, ClassicHordeDeck.GIANT, "Walking Corpse", "Diregraf Ghoul");
        action(f); // snapshot the whole wave, with the first non-token at the end
        require(f.rules.remaining() == 3 && f.horde.getCardsIn(ZoneType.Library).size() == 1
                && f.horde.getCardsIn(ZoneType.Exile).size() == 3, "reveal stops at the first non-token");
        action(f);
        final SpellAbility token = f.game.getStack().peekAbility();
        require(token != null && token.isSpell() && token.getHostCard().isCreature()
                && token.getHostCard().getName().equals(ClassicHordeDeck.ZOMBIE), "first token entry is a genuine creature spell");
        final Card essence = f.add("Essence Scatter", 0, ZoneType.Hand);
        final SpellAbility consider = essence.getFirstSpellAbility();
        consider.setActivatingPlayer(f.player(0));
        require(consider.canTargetSpellAbility(token), "creature-only counter can target the Zombie entry");
        final SpellAbility counter = AbilityFactory.getAbility("DB$ Counter | ValidTgts$ Card | TargetType$ Spell", essence);
        counter.setActivatingPlayer(f.player(0));
        counter.getTargets().add(token);
        counter.resolve();
        require(f.horde.getCreaturesInPlay().isEmpty() && f.game.getStack().isEmpty(), "countered entry produces no token");
        require(f.horde.getCardsIn(ZoneType.Graveyard).stream().noneMatch(c -> c.getName().equals(ClassicHordeDeck.ZOMBIE)),
                "countered synthetic entry stays out of the normal graveyard");
        action(f); // cast giant marker
        settleStack(f);
        final Card giant = f.horde.getCreaturesInPlay().get(0);
        require(giant.isToken() && giant.getNetPower() == 5 && giant.hasKeyword(Keyword.HASTE),
                "the next entry resolves as a real 5/5 with haste");
        require(!CombatUtil.canBlock(giant) && !StaticAbilityMustAttack.entitiesMustAttack(giant).isEmpty(),
                "rules apply cannot-block and must-attack to the Zombie");
        action(f);
        require(f.game.getStack().peekAbility().getHostCard().getName().equals("Walking Corpse"),
                "non-token spell comes after the token entries");
        settleStack(f);
        f.game.getPhaseHandler().devModeSet(PhaseType.MAIN2, f.horde, false, 4);
        require(f.rules.nextAction() == null && f.rules.waves() == 1 && f.rules.entriesPlayed() == 3,
                "extra main phase cannot repeat the wave");
        System.out.println("PASS Classic wave order, creature counter, real Zombie, haste and attack/block rules");
    }

    private static void copiedCombatWithLord() {
        copiedCombatWithLord(HordeMode.Setup.classic(), true, false);
        copiedCombatWithLord(HordeMode.Setup.classic().withPreparationRounds(1)
                .withHaste(HordeMode.Haste.OFF).withBlocking(HordeMode.Blocking.ALLOW), false, true);
        System.out.println("PASS Standard and custom Classic copies declare legal attacks after Lord of the Accursed resolves");
    }

    private static void copiedCombatWithLord(final HordeMode.Setup setup, final boolean haste, final boolean canBlock) {
        final var f = ready(setup, "Lord of the Accursed", "Walking Corpse");
        final Card ghast = f.add("Shambling Ghast", 3, ZoneType.Battlefield);
        ghast.setSickness(false);
        f.add("Authority of the Consuls", 1, ZoneType.Battlefield);
        f.game.getAction().checkStaticAbilities();
        action(f); // reveal
        action(f); // cast Lord of the Accursed
        final var copy = new GameCopier(f.game).withStack(true).makeCopy(null, f.player(2));
        final var horde = copy.getPlayer(f.horde.getId());
        require(((HordeController) horde.getController()).rules().isActive()
                        && copy.getReplacementHandler().run(ReplacementType.BeginTurn, AbilityKey.mapFromAffected(horde))
                        == ReplacementResult.NotReplaced,
                "copying a game after the configured preparation does not resume skipping Horde turns");
        copy.getStack().resolveStack();
        require(horde.getCreaturesInPlay().anyMatch(c -> c.getName().equals("Lord of the Accursed") && c.isTapped()),
                "Authority of the Consuls taps Lord of the Accursed as it resolves in the copy");
        final Card copiedGhast = horde.getCreaturesInPlay().stream()
                .filter(c -> c.getId() == ghast.getId()).findFirst().orElseThrow();
        require(copiedGhast.hasKeyword(Keyword.HASTE) == haste && CombatUtil.canBlock(copiedGhast) == canBlock,
                "the copied game retains the original match's haste and blocking settings");
        final Combat combat = new Combat(horde);
        require(!CombatUtil.validateAttackers(combat), "Shambling Ghast must attack in the copy");
        horde.getController().declareAttackers(horde, combat);
        require(CombatUtil.validateAttackers(combat) && combat.getAttackers().anyMatch(c -> c.getId() == ghast.getId()),
                "Classic Horde honors the mandatory attack in a Monte Carlo game copy");
    }

    private static void bounce() {
        final var f = ready("Diregraf Ghoul", "Walking Corpse");
        f.game.getPhaseHandler().devModeSet(PhaseType.MAIN1, f.player(0), false, 3);
        final Card original = f.add("Walking Corpse", 3, ZoneType.Battlefield);
        final Card returned = f.game.getAction().moveTo(ZoneType.Hand, original, null, AbilityKey.newMap());
        require(returned.isInZone(ZoneType.Hand), "bounce puts the original Zombie in hand");
        f.activeMain(4);
        action(f); // reveal
        action(f); // cast and resolve Diregraf Ghoul
        settleStack(f);
        action(f); // cast from hand after wave
        require(f.game.getStack().peekAbility().getHostCard().getId() == returned.getId(), "same physical bounced card is cast");
        settleStack(f);
        require(f.horde.getCreaturesInPlay().stream().anyMatch(c -> c.getId() == returned.getId())
                && f.rules.nextAction() == null, "recast resolves and is attempted once");
        System.out.println("PASS Classic recasts a bounced Zombie from hand on the next main phase");
    }

    private static void terminalTokens() {
        final var f = ready(ClassicHordeDeck.ZOMBIE, ClassicHordeDeck.ZOMBIE);
        action(f);
        require(f.horde.getCardsIn(ZoneType.Library).isEmpty() && f.rules.remaining() == 2
                && !f.game.isGameOver(), "token-only tail stays alive while its entries are queued");
        action(f);
        settleStack(f);
        action(f);
        settleStack(f);
        require(f.horde.getCreaturesInPlay().size() == 2 && !f.game.isGameOver(), "last two Zombies survive empty library");
        for (final Card card : List.copyOf(f.horde.getCreaturesInPlay())) {
            f.game.getAction().exile(card, null, AbilityKey.newMap());
        }
        f.game.getAction().checkStateEffects(true);
        require(f.game.isGameOver() && f.horde.hasLost(), "clearing the creatures awards the survivors the match");
        System.out.println("PASS Classic token-only tail and empty-deck plus board-clear victory");
    }

    private static HordeGameFixture ready(final String... entries) {
        return ready(HordeMode.Setup.classic(), entries);
    }

    private static HordeGameFixture ready(final HordeMode.Setup setup, final String... entries) {
        final var f = new HordeGameFixture(setup);
        f.horde.getZone(ZoneType.Library).setCards(List.of());
        for (final String name : entries) { f.add(name, 3, ZoneType.Library); }
        for (int turn = 1; turn <= setup.preparationRounds(); turn++) { cleanup(f, turn); }
        f.activeMain(setup.preparationRounds() + 1);
        f.game.getAction().checkStaticAbilities();
        return f;
    }

    private static void cleanup(final HordeGameFixture f, final int turn) {
        f.game.getPhaseHandler().devModeSet(PhaseType.CLEANUP, f.player(0), false, turn);
    }

    private static void action(final HordeGameFixture f) {
        final SpellAbility action = f.rules.nextAction();
        require(action != null, "expected Classic Horde action");
        ((HordeController) f.horde.getController()).playChosenSpellAbility(action);
        f.game.getStack().resolveStack();
    }

    private static void settleStack(final HordeGameFixture f) {
        for (int i = 0; i < 20 && !f.game.isGameOver(); i++) {
            f.game.getTriggerHandler().runWaitingTriggers();
            f.game.getStack().addAllTriggeredAbilitiesToStack();
            if (f.game.getStack().isEmpty()) { f.game.getAction().checkStateEffects(true); return; }
            f.game.getStack().resolveStack();
        }
        require(f.game.isGameOver(), "stack settles in fixture budget");
    }

    private static void require(final boolean pass, final String description) {
        if (!pass) { throw new AssertionError(description); }
    }
}
