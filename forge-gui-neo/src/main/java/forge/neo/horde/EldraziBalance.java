package forge.neo.horde;

import forge.game.Game;
import forge.game.GameLogEntryType;
import forge.game.ability.AbilityFactory;
import forge.game.ability.AbilityKey;
import forge.game.ability.SpellAbilityEffect;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardView;
import forge.game.event.GameEventAddLog;
import forge.game.event.GameEventCardChangeZone;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.TriggerHandler;
import forge.game.zone.ZoneType;
import forge.item.PaperCard;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;

/** Host-owned Balance pile and one-time rewards for removing marked threats. */
public final class EldraziBalance {
    private static final String GRANT_PREFIX = "Balance reward: ";

    private final Game game;
    private final Player horde;
    private final Deque<PaperCard> rewards;
    private final Set<Integer> marked = new HashSet<>();
    private final Set<Integer> rewarded = new HashSet<>();
    private final TreeMap<Integer, String> pending = new TreeMap<>();

    EldraziBalance(final Game game, final Player horde, final List<PaperCard> shuffledRewards) {
        this.game = game;
        this.horde = horde;
        rewards = new ArrayDeque<>(shuffledRewards);
    }

    public static boolean isRewardFor(final CardView card, final PlayerView recipient) {
        if (card == null || recipient == null || card.getZone() != ZoneType.Exile) { return false; }
        final CardView permission = card.getExiledWith();
        return permission != null && permission.getName().startsWith(GRANT_PREFIX)
                && permission.getZone() == ZoneType.Command && permission.getController() != null
                && permission.getController().getId() == recipient.getId();
    }

    void mark(final Card threat) {
        if (threat.getGame() == game && threat.getOwner() == horde && !threat.isToken()) { marked.add(threat.getId()); }
    }

    void observe(final GameEventCardChangeZone move) {
        if (game.isGameOver() || move.from() == null || move.to() == null || move.card() == null
                || move.from().zoneType() != ZoneType.Battlefield
                || move.from().player() == null || move.from().player().getId() != horde.getId()
                || move.to().zoneType() != ZoneType.Exile && move.to().zoneType() != ZoneType.Graveyard) {
            return;
        }
        // The event's CardView comes from the old object. The source zone also records
        // who controlled it, which matters when a survivor steals a marked threat.
        final int id = move.card().getId();
        if (move.card().getController() == null || move.card().getController().getId() != horde.getId()) { return; }
        if (move.to().zoneType() == ZoneType.Graveyard && !move.card().getCurrentState().isCreature()) { return; }
        if (marked.contains(id) && rewarded.add(id) && !rewards.isEmpty()) { pending.put(id, move.card().getName()); }
    }

    boolean hasPending() { return !pending.isEmpty() && !rewards.isEmpty(); }

    int remaining() { return rewards.size(); }

    /** Run after the triggering effect has settled, never inside a zone-change callback. */
    void draftNext(final SpellAbility cause) {
        if (game.isGameOver() || !hasPending()) { return; }
        final String threat = pending.pollFirstEntry().getValue();
        final List<Player> survivors = game.getRegisteredPlayers().stream().filter(this::canDraft).toList();
        if (survivors.isEmpty()) { return; }
        final CardCollection offered = new CardCollection();
        for (int i = 0; i < survivors.size() && !rewards.isEmpty(); i++) {
            final Card reward = Card.fromPaperCard(rewards.removeFirst(), horde);
            final Card exiled = game.getAction().exile(reward, cause, AbilityKey.newMap());
            if (exiled.isInZone(ZoneType.Exile)) { offered.add(exiled); }
        }
        log(threat + " fell. Balance offers " + offered.size() + " reward card(s) in public exile.");
        for (final Player survivor : survivors) {
            if (game.isGameOver() || offered.isEmpty()) { break; }
            if (!canDraft(survivor)) { continue; }
            final Card choice = survivor.isAI() ? offered.get(0)
                    : survivor.getController().chooseSingleEntityForEffect(offered, cause, "Choose a Balance reward", null);
            if (!game.isGameOver() && canDraft(survivor) && choice != null && offered.contains(choice)
                    && choice.isInZone(ZoneType.Exile)) {
                offered.remove(choice);
                grant(choice, survivor, cause);
                log(survivor.getName() + " may cast " + choice.getName() + " from exile without paying its mana cost.");
            }
        }
    }

    private boolean canDraft(final Player player) {
        return player != horde && player.isInGame() && player.isOpponentOf(horde);
    }

    private void grant(final Card reward, final Player survivor, final SpellAbility cause) {
        final Card permission = SpellAbilityEffect.createEffect(cause, survivor,
                GRANT_PREFIX + reward.getName(), reward.getImageKey());
        permission.setOracleText("You may cast the chosen exiled card without paying its mana cost.");
        permission.addRemembered(reward);
        permission.addStaticAbility("Mode$ Continuous | EffectZone$ Command | AffectedZone$ Exile"
                + " | Affected$ Card.IsRemembered | MayPlay$ True | MayPlayWithoutManaCost$ True");
        // This is the same expiry used by Forge's ExileOnMoved command effects.
        final var expiry = TriggerHandler.parseTrigger("Mode$ ChangesZone | ValidCard$ Card.IsRemembered"
                + " | Origin$ Exile | Destination$ Any | TriggerZones$ Command | Static$ True", permission, true);
        expiry.setOverridingAbility(AbilityFactory.getAbility(
                "DB$ ChangeZone | Defined$ Self | Origin$ Command | Destination$ Exile", permission));
        permission.addTrigger(expiry);
        game.getAction().moveToCommand(permission, cause);
        reward.setExiledWith(permission);
        permission.addExiledCard(reward);
        game.getAction().checkStaticAbilities();
        survivor.updateFlashbackForView();
    }

    private void log(final String message) {
        game.fireEvent(new GameEventAddLog(GameLogEntryType.INFORMATION, "[Eldrazi Horde] " + message));
    }
}
