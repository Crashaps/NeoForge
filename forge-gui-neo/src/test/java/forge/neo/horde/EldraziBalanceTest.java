package forge.neo.horde;

import com.google.common.eventbus.Subscribe;
import forge.ai.ComputerUtil;
import forge.game.GameActionUtil;
import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.event.GameEventCardChangeZone;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.item.PaperCard;
import forge.localinstance.properties.ForgeConstants;
import forge.model.FModel;
import forge.neo.NeoBoot;
import forge.neo.platform.ConsoleUiDispatcher;
import forge.neo.platform.NeoGuiBase;

import java.nio.file.Path;
import java.util.List;

/** Real Forge rules and views for the Balance deck. The private lobby test covers the remote UI path. */
public final class EldraziBalanceTest {
    private EldraziBalanceTest() { }

    public static void main(final String[] args) {
        try {
            GuiBase.setInterface(new NeoGuiBase(new ConsoleUiDispatcher()));
            NeoBoot.prepareTexts();
            final Path profile = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
            require(Path.of(ForgeConstants.USER_DIR).toAbsolutePath().normalize().startsWith(profile)
                            && Path.of(ForgeConstants.CACHE_DIR).toAbsolutePath().normalize().startsWith(profile),
                    "use an isolated Forge profile for Balance tests");
            FModel.initialize(null, null);
            HordeMode.install();
            run();
            System.exit(0);
        } catch (final Throwable error) {
            error.printStackTrace();
            System.exit(1);
        }
    }

    static void run() {
        delayedFreeCast();
        triggerEligibility();
        System.out.println("PASS Balance rewards use native exile permissions, timing, casting, and one-time marks");
    }

    private static void delayedFreeCast() {
        final HordeGameFixture f = new HordeGameFixture(HordeMode.Health.DECK);
        final EldraziBalance balance = balance(f, "Divination", "Lightning Bolt", "Unsummon");
        final Card marked = f.add("Grizzly Bears", 3, ZoneType.Battlefield);
        final SpellAbility cause = cause(f);
        balance.mark(marked);
        f.game.getAction().moveToGraveyard(marked, cause);
        require(balance.hasPending(), "marked creature death queues a draft");
        require(f.horde.getCardsIn(ZoneType.Exile).isEmpty(), "zone callback does not materialize or choose rewards");
        f.activeMain(12);
        balance.draftNext(cause);
        require(balance.remaining() == 0 && !balance.hasPending(), "one public card offered per living survivor");
        final Player survivor = f.player(0);
        final Card reward = f.horde.getCardsIn(ZoneType.Exile).stream()
                .filter(c -> "Divination".equals(c.getName())).findFirst().orElseThrow();
        require(EldraziBalance.isRewardFor(reward.getView(), survivor.getView())
                        && !EldraziBalance.isRewardFor(reward.getView(), f.player(1).getView()),
                "tracked exile association belongs only to the chooser");
        require(!reward.mayPlay(survivor).isEmpty() && reward.mayPlay(f.player(1)).isEmpty(),
                "permission grants one survivor access, not their teammates");
        require(survivor.getView().getFlashback().stream().anyMatch(c -> c.getId() == reward.getId()),
                "recipient sees playable exile card in Forge's synchronized Flashback view");
        require(alternatives(reward, survivor).stream().noneMatch(SpellAbility::canPlay),
                "a sorcery reward cannot be cast on the Horde turn");

        f.game.getPhaseHandler().devModeSet(PhaseType.MAIN1, survivor, false, 13);
        final SpellAbility cast = alternatives(reward, survivor).stream()
                .filter(SpellAbility::canPlay).findFirst().orElseThrow();
        require(ComputerUtil.playStack(cast, survivor, f.game), "survivor casts reward without mana");
        require(f.game.getStack().size() == 1, "reward goes on the normal spell stack");
        for (int i = 0; i < 6 && !f.game.getStack().isEmpty(); i++) { f.game.getStack().resolveStack(); }
        final Card spent = f.game.findById(reward.getId());
        require(spent.isInZone(ZoneType.Graveyard), "resolved reward uses the normal owner's graveyard");
        final Card returned = f.game.getAction().exile(spent, cause, AbilityKey.newMap());
        f.game.getAction().checkStaticAbilities();
        require(returned.mayPlay(survivor).isEmpty() && !EldraziBalance.isRewardFor(returned.getView(), survivor.getView()),
                "a card that left exile cannot regain its old permission upon reentry");
    }

    private static void triggerEligibility() {
        final HordeGameFixture f = new HordeGameFixture(HordeMode.Health.DECK);
        final EldraziBalance balance = balance(f, "Lightning Bolt", "Unsummon", "Giant Growth", "Divination", "Swords to Plowshares");
        final SpellAbility cause = cause(f);
        final Card unmarked = f.add("Grizzly Bears", 3, ZoneType.Battlefield);
        f.game.getAction().moveToGraveyard(unmarked, cause);
        require(!balance.hasPending(), "unmarked lookalike earns no reward");
        final Card stolen = f.add("Grizzly Bears", 3, ZoneType.Battlefield);
        balance.mark(stolen);
        stolen.setController(f.player(0), f.game.getNextTimestamp());
        f.game.getAction().controllerChangeZoneCorrection(stolen);
        f.game.getAction().moveToGraveyard(stolen, cause);
        require(!balance.hasPending(), "a marked creature stolen by a survivor earns no reward");
        final Card marked = f.add("Grizzly Bears", 3, ZoneType.Battlefield);
        balance.mark(marked);
        final Card bounced = f.game.getAction().moveTo(ZoneType.Hand, marked, cause, AbilityKey.newMap());
        require(!balance.hasPending(), "bounce earns no reward");
        final Card replayed = f.game.getAction().moveTo(ZoneType.Battlefield, bounced, cause, AbilityKey.newMap());
        final Card exiled = f.game.getAction().exile(replayed, cause, AbilityKey.newMap());
        require(balance.hasPending(), "exile of a marked creature queues a draft");
        final Card blinked = f.game.getAction().moveTo(ZoneType.Battlefield, exiled, cause, AbilityKey.newMap());
        balance.mark(blinked);
        f.game.getAction().moveToGraveyard(blinked, cause);
        balance.draftNext(cause);
        require(balance.remaining() == 2 && !balance.hasPending(), "the same physical card never earns a second reward draft");
        final Card second = f.add("Grizzly Bears", 3, ZoneType.Battlefield);
        balance.mark(second);
        f.game.getAction().moveToGraveyard(second, cause);
        balance.draftNext(cause);
        require(balance.remaining() == 0 && !balance.hasPending(), "partial Balance pile is handled safely");
        require(f.horde.getCardsIn(ZoneType.Exile).size() == 5, "only remaining rewards are materialized");
        require(f.horde.getCardsIn(ZoneType.Exile).stream().filter(c -> !c.mayPlay(f.player(2)).isEmpty()).count() == 1,
                "seat order gives the two remaining rewards to the first two survivors");
    }

    private static EldraziBalance balance(final HordeGameFixture f, final String... cardNames) {
        final List<PaperCard> rewards = java.util.Arrays.stream(cardNames)
                .map(FModel.getMagicDb().getCommonCards()::getCard).toList();
        final EldraziBalance balance = new EldraziBalance(f.game, f.horde, rewards);
        f.game.subscribeToEvents(new Object() {
            @Subscribe public void zoneChanged(final GameEventCardChangeZone move) { balance.observe(move); }
        });
        return balance;
    }

    private static SpellAbility cause(final HordeGameFixture f) {
        return new SpellAbility.EmptySa(f.horde.getCardsIn(ZoneType.Command).get(0), f.horde);
    }

    private static List<SpellAbility> alternatives(final Card card, final Player player) {
        return GameActionUtil.getAlternativeCosts(card.getFirstSpellAbility(), player, true);
    }

    private static void require(final boolean condition, final String message) {
        if (!condition) { throw new AssertionError(message); }
    }
}
