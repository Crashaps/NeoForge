package forge.neo.horde;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import forge.LobbyPlayer;
import forge.ai.ComputerUtil;
import forge.ai.ComputerUtilMana;
import forge.ai.PlayerControllerAi;
import forge.card.mana.ManaCost;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.cost.Cost;
import forge.game.cost.CostPartMana;
import forge.game.mana.ManaConversionMatrix;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.util.MyRandom;
import forge.util.collect.FCollectionView;

/** Mandatory scenario actions, with ordinary Forge casting/targeting and blocking. */
public final class HordeController extends PlayerControllerAi {
    private final HordeRules rules;

    public HordeController(final Game game, final Player player, final LobbyPlayer lobby,
                           final HordeMode.Setup setup) {
        super(game, player, lobby);
        rules = player.getController() instanceof HordeController existing
                ? existing.rules() : new HordeRules(game, player, setup,
                        lobby instanceof HordeMode.HordePlayer hordeLobby ? hordeLobby : null);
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
        if (rules.isClassic()) { return castClassicSpell(card); }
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

    private boolean castClassicSpell(final Card card) {
        final SpellAbility original = ClassicHordeDeck.MARKERS.contains(card.getName())
                ? card.getSpellAbilities().stream().filter(sa -> sa.isSpell() && sa.getApi() == ApiType.Token).findFirst().orElse(null)
                : card.getFirstSpellAbility();
        if (original == null) { return false; }
        final SpellAbility spell = original.copy();
        spell.setActivatingPlayer(getPlayer());
        spell.setCastFromPlayEffect(true);
        return ClassicMana.withSupply(getPlayer(), rules.host(), spell.getPayCosts(), spell, false, () ->
                (!spell.usesTargeting() || chooseTargetsFor(spell)) && spell.isTargetNumberValid()
                        && ComputerUtil.playStack(spell, getPlayer(), getGame()));
    }

    @Override public boolean payManaCost(final ManaCost cost, final CostPartMana part, final SpellAbility ability,
                                         final String prompt, final ManaConversionMatrix conversion, final boolean effect) {
        if (!rules.isClassic()) { return super.payManaCost(cost, part, ability, prompt, conversion, effect); }
        // The payment callback already received the adjusted ManaCost.
        return ClassicMana.withMana(getPlayer(), rules.host(), cost, ability, effect, () ->
                ComputerUtilMana.payManaCost(new ManaCostBeingPaid(cost), ability, getPlayer(), effect));
    }

    @Override public boolean payCombatCost(final Card card, final Cost cost, final SpellAbility ability, final String prompt) {
        if (!rules.isClassic()) { return super.payCombatCost(card, cost, ability, prompt); }
        return ClassicMana.withSupply(getPlayer(), rules.host(), cost, ability, true,
                () -> super.payCombatCost(card, cost, ability, prompt));
    }

    @Override public boolean payCostToPreventEffect(final Cost cost, final SpellAbility ability, final boolean alreadyPaid,
                                                    final FCollectionView<Player> payers) {
        if (!rules.isClassic()) { return super.payCostToPreventEffect(cost, ability, alreadyPaid, payers); }
        if (alreadyPaid) { return false; }
        if (cost.isOnlyManaCost()) { return ClassicMana.payUnless(getPlayer(), rules.host(), cost, ability); }
        return ClassicMana.withSupply(getPlayer(), rules.host(), cost, ability, true,
                () -> super.payCostToPreventEffect(cost, ability, false, payers));
    }

    @Override public void declareAttackers(final Player attacker, final Combat combat) {
        // Forge may retry a declaration after a restriction changes. Do not retain an invalid attempt.
        combat.clearAttackers();
        if (!rules.isActive()) {
            // Preparation skips optional attacks, but a creature may still be required to attack.
            ensureLegalAttack(combat);
            return;
        }
        final List<Card> creatures = new ArrayList<>();
        for (final Card card : attacker.getCreaturesInPlay()) { creatures.add(card); }
        Collections.shuffle(creatures, MyRandom.getRandom());
        for (final Card card : creatures) {
            final List<GameEntity> defenders = new ArrayList<>();
            for (final GameEntity defender : CombatUtil.getAllPossibleDefenders(attacker)) {
                if (!CombatUtil.canAttack(card, defender)) { continue; }
                final Cost tax = CombatUtil.getAttackCost(getGame(), card, defender);
                if (tax == null || (rules.isClassic() && tax.isOnlyManaCost())) { defenders.add(defender); }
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
        ensureLegalAttack(combat);
    }

    private static void ensureLegalAttack(final Combat combat) {
        if (CombatUtil.validateAttackers(combat)) { return; }
        combat.clearAttackers();
        combat.getAttackConstraints().getLegalAttackers().getLeft().forEach(combat::addAttacker);
    }
}
