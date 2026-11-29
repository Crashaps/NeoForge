package forge.neo.horde;

import forge.ai.AiCostDecision;
import forge.ai.ComputerUtilCost;
import forge.ai.ComputerUtilMana;
import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.cost.CostPayment;
import forge.game.event.GameEventManaPool;
import forge.game.event.EventValueChangeType;
import forge.game.mana.Mana;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Supplies ordinary mana for a Classic action while Forge still handles payment. */
final class ClassicMana {
    // Forge uses one object per mana. Reject pathological single payments before allocating.
    private static final int MAX_SUPPLIED_MANA = 4096;
    private static final byte COLORLESS = ManaAtom.COLORLESS;

    private ClassicMana() { }

    static boolean withSupply(Player payer, Card source, Cost cost, SpellAbility spell, boolean effect,
                              BooleanSupplier pay) {
        if (cost == null) { return pay.getAsBoolean(); }
        final ManaCostBeingPaid adjusted = ComputerUtilMana.calculateManaCost(cost, spell, payer, true, 0, effect);
        return withDemand(payer, source, adjusted, spell, pay);
    }

    static boolean withMana(Player payer, Card source, ManaCost manaCost, SpellAbility spell, BooleanSupplier pay) {
        return withMana(payer, source, manaCost, spell, false, pay);
    }

    static boolean withMana(Player payer, Card source, ManaCost manaCost, SpellAbility spell, boolean effect,
                            BooleanSupplier pay) {
        final var demand = ComputerUtilMana.calculateManaCost(new Cost(manaCost, effect), spell, payer,
                false, 0, effect);
        return withDemand(payer, source, demand, spell, pay);
    }

    static boolean payUnless(Player payer, Card source, Cost cost, SpellAbility spell) {
        return withSupply(payer, source, cost, spell, true, () ->
                ComputerUtilCost.canPayCost(cost, spell, payer, true)
                        && new CostPayment(cost, spell).payComputerCosts(new AiCostDecision(payer, spell, true)));
    }

    private static boolean withDemand(Player payer, Card source, ManaCostBeingPaid demand, SpellAbility spell,
                                      BooleanSupplier pay) {
        if (demand.isPaid()) { return pay.getAsBoolean(); }
        final var supplied = new ArrayList<Mana>();
        for (final ManaCostShard shard : demand.getDistinctShards()) {
            if (shard == ManaCostShard.X || shard.isSnow()) { continue; }
            final byte color = colorFor(shard, source, spell);
            if (color == 0) { continue; }
            final int perShard = shard.isOr2Generic() && !shard.isColor(color) ? 2 : 1;
            final long amount = (long) demand.getUnpaidShards(shard) * perShard;
            if (amount + supplied.size() > MAX_SUPPLIED_MANA) { return false; }
            for (int i = 0; i < amount; i++) { supplied.add(new Mana(color, source, null, payer)); }
        }
        final var pool = payer.getManaPool();
        final Set<Mana> generatedUnits = Collections.newSetFromMap(new IdentityHashMap<>());
        generatedUnits.addAll(supplied);
        try {
            pool.addMana(supplied);
            return pay.getAsBoolean();
        } finally {
            // Mana equality groups payment options, so remove unused units by identity.
            final Set<MagicColor.Color> colors = EnumSet.noneOf(MagicColor.Color.class);
            for (var iterator = pool.iterator(); iterator.hasNext();) {
                final Mana mana = iterator.next();
                if (generatedUnits.contains(mana)) {
                    iterator.remove();
                    colors.add(MagicColor.Color.fromByte(mana.getColor()));
                }
            }
            if (!colors.isEmpty()) {
                payer.updateManaForView();
                payer.getGame().fireEvent(new GameEventManaPool(payer, EventValueChangeType.Removed, colors));
            }
        }
    }

    private static byte colorFor(ManaCostShard shard, Card source, SpellAbility spell) {
        if (shard == ManaCostShard.GENERIC && spell.allowsPayingWithShard(source, COLORLESS)) {
            return COLORLESS;
        }
        for (final byte color : ManaAtom.MANATYPES) {
            if (shard.isColor(color) && spell.allowsPayingWithShard(source, color)) { return color; }
        }
        for (final byte color : ManaAtom.MANATYPES) {
            if (shard.canBePaidWithManaOfColor(color) && spell.allowsPayingWithShard(source, color)) { return color; }
        }
        return 0;
    }
}
