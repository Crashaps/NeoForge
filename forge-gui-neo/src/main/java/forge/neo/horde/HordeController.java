package forge.neo.horde;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import forge.LobbyPlayer;
import forge.ai.ComputerUtil;
import forge.ai.PlayerControllerAi;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.util.MyRandom;

/** Mandatory scenario actions, with ordinary Forge casting/targeting and blocking. */
public final class HordeController extends PlayerControllerAi {
    private final HordeRules rules;

    public HordeController(final Game game, final Player player, final LobbyPlayer lobby,
                           final HordeMode.Setup setup) {
        super(game, player, lobby);
        rules = player.getController() instanceof HordeController existing
                ? existing.rules() : new HordeRules(game, player, setup);
    }

    public HordeRules rules() { return rules; }

    @Override public boolean mulliganKeepHand(final Player player, final int returnCards) { return true; }

    @Override public Player chooseStartingPlayer(final boolean first) {
        return getGame().getPlayers().stream().filter(p -> p != getPlayer()).findFirst().orElse(getPlayer());
    }

    @Override public List<SpellAbility> chooseSpellAbilityToPlay() {
        final SpellAbility step = rules.nextAction();
        return step == null ? null : List.of(step);
    }

    @Override public boolean playChosenSpellAbility(final SpellAbility ability) {
        if (rules.isWaveAction(ability)) {
            // Scenario action goes on the real stack. Everyone gets normal responses.
            getGame().getStack().add(ability);
            return true;
        }
        return super.playChosenSpellAbility(ability);
    }

    boolean castWaveSpell(final Card card) {
        final SpellAbility original = card.getFirstSpellAbility();
        if (original == null) { return false; }
        final SpellAbility spell = original.copyWithNoManaCost(getPlayer());
        if (spell == null) { return false; }
        spell.setActivatingPlayer(getPlayer());
        if (rules.isEldrazi()) {
            // The curated creatures have no cast targets, but may have separate cast triggers.
            // The wave supplies casting permission, while Forge still checks costs and the stack.
            spell.setCastFromPlayEffect(true);
            if (spell.usesTargeting() && !chooseTargetsFor(spell)) { return false; }
            return spell.isTargetNumberValid() && ComputerUtil.playStack(spell, getPlayer(), getGame());
        }
        // Curated removal has one opposing permanent target. Stock mandatory AI targeting
        // falls back to destroying its own creatures, which is not a horde wave choice.
        final List<Card> legal = new ArrayList<>();
        for (final Card target : getGame().getCardsIn(forge.game.zone.ZoneType.Battlefield)) {
            if (target.getController().isOpponentOf(getPlayer()) && spell.canTarget(target)) { legal.add(target); }
        }
        if (legal.isEmpty()) { return false; }
        spell.getTargets().add(legal.get(MyRandom.getRandom().nextInt(legal.size())));
        if (!spell.isTargetNumberValid()) { return false; }
        return ComputerUtil.playStack(spell, getPlayer(), getGame());
    }

    @Override public void declareAttackers(final Player attacker, final Combat combat) {
        // Forge may retry a declaration after a restriction changes. Do not retain an invalid attempt.
        combat.clearAttackers();
        if (!rules.isActive()) { return; }
        final List<Card> creatures = new ArrayList<>();
        for (final Card card : attacker.getCreaturesInPlay()) { creatures.add(card); }
        Collections.shuffle(creatures, MyRandom.getRandom());
        for (final Card card : creatures) {
            final List<GameEntity> defenders = new ArrayList<>();
            for (final GameEntity defender : CombatUtil.getAllPossibleDefenders(attacker)) {
                // The horde has no mana economy. Do not declare attacks with unpaid taxes.
                if (CombatUtil.canAttack(card, defender)
                        && CombatUtil.getAttackCost(getGame(), card, defender) == null) { defenders.add(defender); }
            }
            if (!defenders.isEmpty()) {
                combat.addAttacker(card, defenders.get(MyRandom.getRandom().nextInt(defenders.size())));
            }
        }
        // Individual legality does not cover restrictions such as Silent Arbiter or Crawlspace.
        // Retain a random subset when possible, then honor any mandatory attack requirements.
        for (int i = creatures.size() - 1; i >= 0 && !CombatUtil.validateAttackers(combat); i--) {
            combat.removeFromCombat(creatures.get(i));
        }
        if (!CombatUtil.validateAttackers(combat)) {
            combat.clearAttackers();
            final var legal = combat.getAttackConstraints().getLegalAttackers().getLeft();
            for (final var entry : legal.entrySet()) { combat.addAttacker(entry.getKey(), entry.getValue()); }
        }
    }
}
