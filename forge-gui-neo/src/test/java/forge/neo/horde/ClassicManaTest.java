package forge.neo.horde;

import forge.ai.ComputerUtil;
import forge.ai.PlayerControllerAi;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCost;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.cost.Cost;
import forge.game.mana.Mana;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.neo.NeoBoot;
import forge.neo.platform.ConsoleUiDispatcher;
import forge.neo.platform.NeoGuiBase;
import forge.util.collect.FCollectionView;

import java.util.List;

/** Runs the Classic mana adapter through Forge's real spell and resolution paths. */
public final class ClassicManaTest {
    private ClassicManaTest() { }

    public static void main(String[] args) {
        try {
            GuiBase.setInterface(new NeoGuiBase(new ConsoleUiDispatcher()));
            NeoBoot.prepareTexts();
            FModel.initialize(null, null);
            run();
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    static void run() {
        final var f = new HordeGameFixture(HordeMode.Health.LIFE);
        final Card source = f.horde.getCardsIn(ZoneType.Command).get(0);
        final Player survivor = f.player(0);
        f.horde.dangerouslySetController(new PlayerControllerAi(f.game, f.horde, f.horde.getLobbyPlayer()) {
            @Override
            public boolean payCostToPreventEffect(Cost cost, SpellAbility spell, boolean alreadyPaid,
                                                  FCollectionView<Player> allPayers) {
                return !alreadyPaid && ClassicMana.payUnless(f.horde, source, cost, spell);
            }

            @Override
            public boolean payCombatCost(Card card, Cost cost, SpellAbility ability, String prompt) {
                return ClassicMana.withSupply(f.horde, source, cost, ability, true,
                        () -> super.payCombatCost(card, cost, ability, prompt));
            }
        });
        f.add("Sphere of Resistance", 0, ZoneType.Battlefield);
        f.game.getAction().checkStaticAbilities(true);
        f.activeMain(12);
        final Card bears = f.add("Grizzly Bears", 3, ZoneType.Hand);
        final SpellAbility bearSpell = free(bears, f.horde);
        require(launch(f.horde, source, bearSpell), "the macro casts a spell taxed by Sphere of Resistance");
        require(bearSpell.getPayingMana().size() == 1, "Forge tracks payment of the one-mana spell tax");
        require(f.horde.getManaPool().isEmpty(), "the cast leaves no supplied mana behind");

        final SpellAbility leak = free(f.add("Mana Leak", 0, ZoneType.Hand), survivor);
        leak.getTargets().add(bearSpell);
        require(launch(survivor, f.add("Forest", 0, ZoneType.Battlefield), leak), "Mana Leak goes on the real stack");
        f.game.getStack().resolveStack();
        require(f.game.getStack().peekAbility().getHostCard().getId() == bears.getId(),
                "Mana Leak resolves and the Horde pays its three-mana condition");
        require(f.horde.getManaPool().isEmpty(), "the Mana Leak payment leaves no supplied mana behind");
        f.game.getStack().resolveStack();
        final Card attacker = f.horde.getCreaturesInPlay().stream().filter(c -> c.getId() == bears.getId())
                .findFirst().orElseThrow(() -> new AssertionError("the original spell still resolves through Forge"));
        f.add("Propaganda", 0, ZoneType.Battlefield);
        f.game.getAction().checkStaticAbilities(true);
        final Combat combat = new Combat(f.horde);
        combat.addAttacker(attacker, survivor);
        final Cost tax = CombatUtil.getAttackCost(f.game, attacker, survivor);
        require(tax != null && tax.getTotalMana().getCMC() == 2, "native attack tax is present");
        require(CombatUtil.checkPropagandaEffects(f.game, attacker, combat, List.of()),
                "Forge pays the two-mana Propaganda attack tax");
        require(f.horde.getManaPool().isEmpty(), "the attack tax leaves no supplied mana");

        final Mana existing = new Mana((byte) ManaAtom.COLORLESS, source, null, f.horde);
        f.horde.getManaPool().addMana(existing);
        require(!ClassicMana.withMana(f.horde, source, ManaCost.get(3), bearSpell, () -> false),
                "the adapter returns the native payment result");
        require(f.horde.getManaPool().totalMana() == 1 && f.horde.getManaPool().iterator().next() == existing,
                "unused scenario mana is removed without touching equal pre-existing mana");
        System.out.println("PASS Classic mana on demand pays Sphere of Resistance, Mana Leak and Propaganda through Forge");
    }

    private static SpellAbility free(Card card, Player activator) {
        final SpellAbility spell = card.getFirstSpellAbility().copyWithNoManaCost(activator);
        spell.setCastFromPlayEffect(true);
        return spell;
    }

    private static boolean launch(Player payer, Card source, SpellAbility spell) {
        return ClassicMana.withSupply(payer, source, spell.getPayCosts(), spell, false,
                () -> ComputerUtil.playStack(spell, payer, payer.getGame()));
    }

    private static void require(boolean condition, String description) {
        if (!condition) { throw new AssertionError(description); }
    }
}
