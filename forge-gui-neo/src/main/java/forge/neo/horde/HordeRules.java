package forge.neo.horde;

import java.util.HashMap;
import java.util.Map;

import com.google.common.eventbus.Subscribe;
import forge.GameCommand;
import forge.game.Game;
import forge.game.GameLogEntryType;
import forge.game.ability.AbilityFactory;
import forge.game.ability.AbilityUtils;
import forge.game.ability.AbilityKey;
import forge.game.ability.effects.RollDiceEffect;
import forge.game.card.Card;
import forge.game.event.GameEvent;
import forge.game.event.GameEventAddLog;
import forge.game.event.GameEventCardChangeZone;
import forge.game.event.GameEventPlayerDamaged;
import forge.game.event.GameEventTurnPhase;
import forge.game.phase.PhaseType;
import forge.game.player.GameLossReason;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/** Per-game wave state; no timers, background mutation or global match counters. */
public final class HordeRules {
    private final Game game;
    private final Player horde;
    private final HordeMode.Health health;
    private final Map<Integer, Integer> preparation = new HashMap<>();
    private int lastCompletedTurn = -1;
    private int waveTurn = -1;
    private int remaining;
    private int lastRoll;
    private int lastDieSides;
    private int waves;
    private int entriesPlayed;
    private int pendingDamage;
    private boolean scheduled;
    private boolean settling;
    private boolean terminal;

    HordeRules(final Game game, final Player horde, final HordeMode.Health health) {
        this.game = game;
        this.horde = horde;
        this.health = health;
        game.subscribeToEvents(this);
    }

    public int lastRoll() { return lastRoll; }
    public int lastDieSides() { return lastDieSides; }
    public int waves() { return waves; }
    public int remaining() { return remaining; }
    public int entriesPlayed() { return entriesPlayed; }
    public boolean isActive() {
        for (final Player player : game.getPlayers()) {
            if (player != horde && preparation.getOrDefault(player.getId(), 0) < HordeMode.PREPARATION_TURNS) {
                return false;
            }
        }
        return true;
    }

    private Card host() {
        for (final Card card : horde.getCardsIn(ZoneType.Command)) {
            if (card.getName().startsWith(HordeMode.RULES_PREFIX)) { return card; }
        }
        throw new IllegalStateException("Horde rule card missing");
    }

    @Subscribe public void receive(final GameEvent event) {
        if (terminal || game.isGameOver() || horde.hasLost()) { return; }
        if (event instanceof GameEventTurnPhase phase && phase.phase() == PhaseType.CLEANUP
                && phase.playerTurn().getId() != horde.getId()
                && lastCompletedTurn != game.getPhaseHandler().getTurn()) {
            lastCompletedTurn = game.getPhaseHandler().getTurn();
            preparation.merge(phase.playerTurn().getId(), 1, Integer::sum);
            log("Preparation: " + phase.playerTurn().getName() + " "
                    + Math.min(3, preparation.get(phase.playerTurn().getId())) + "/3 turns.");
        }
        if (health == HordeMode.Health.DECK) {
            if (event instanceof GameEventPlayerDamaged damage && damage.target().getId() == horde.getId()) {
                pendingDamage += damage.amount();
                applyDamageMill();
                scheduleSettlement();
            } else if (event instanceof GameEventCardChangeZone) {
                scheduleSettlement();
            }
        }
    }

    /** Invoked only by the horde controller when it has priority. */
    SpellAbility nextAction() {
        if (terminal || game.isGameOver() || horde.hasLost()
                || !game.getPhaseHandler().isPlayerTurn(horde)
                || game.getPhaseHandler().getPhase() != PhaseType.MAIN1
                || !game.getStack().isEmpty() || !isActive()) { return null; }
        if (horde.getCardsIn(ZoneType.Library).isEmpty()) {
            scheduleSettlement();
            return null;
        }
        if (waveTurn != game.getPhaseHandler().getTurn()) {
            waveTurn = game.getPhaseHandler().getTurn();
            final SpellAbility roll = new SpellAbility.EmptySa(host(), horde);
            lastDieSides = HordeMode.dieSides(waves);
            lastRoll = RollDiceEffect.rollDiceForPlayer(roll, horde, 1, lastDieSides);
            remaining = lastRoll;
            waves++;
            log("D" + lastDieSides + " = " + lastRoll + ": play " + remaining + " total cards (spells included).");
        }
        return remaining > 0 ? new WaveAction(host()) : null;
    }

    boolean isWaveAction(final SpellAbility ability) { return ability instanceof WaveAction; }

    /** Apply health after prevention, before ordinary lethal checks. Only zone changes
     * occur in this callback; game termination waits for the SBA boundary. */
    private void applyDamageMill() {
        if (settling) { return; }
        settling = true;
        try {
            while (pendingDamage > 0 && !game.isGameOver()) {
                final int damage = pendingDamage;
                pendingDamage = 0;
                final SpellAbility mill = AbilityFactory.getAbility("DB$ Mill | Defined$ You | NumCards$ " + damage, host());
                mill.setActivatingPlayer(horde);
                AbilityUtils.resolve(mill);
                log(damage + " damage: mill " + damage + " cards. Library health: "
                        + horde.getCardsIn(ZoneType.Library).size() + ".");
            }
        } finally { settling = false; }
    }

    private final class WaveAction extends SpellAbility.EmptySa implements Cloneable {
        WaveAction(final Card source) {
            super(source, horde);
            setDescription("Zombie Apocalypse: play the next horde entry (" + remaining + " remaining)");
            setStackDescription(getDescription());
        }
        @Override public boolean canPlay() { return !terminal && !game.isGameOver(); }
        @Override public void resolve() {
            // Engine AI snapshots can copy stack entries. A simulation must never mutate the live scenario.
            if (getHostCard().getGame() != game || getHostCard().getGame().isSimulationCopy()) { return; }
            if (terminal || game.isGameOver() || horde.hasLost() || horde.getCardsIn(ZoneType.Library).isEmpty()) {
                scheduleSettlement();
                return;
            }
            final Card top = horde.getCardsIn(ZoneType.Library).get(0);
            remaining--;
            entriesPlayed++;
            final SpellAbility cause = this;
            log("Horde plays " + top.getName() + "; " + remaining + " wave cards left.");
            if (top.hasSVar("HordeSize")) {
                final int size = Integer.parseInt(top.getSVar("HordeSize"));
                game.getAction().moveTo(ZoneType.Exile, top, cause, AbilityKey.newMap());
                final SpellAbility create = AbilityFactory.getAbility("DB$ Token | TokenScript$ b_2_2_zombie | TokenPower$ "
                        + size + " | TokenToughness$ " + size + " | TokenAmount$ 1 | TokenOwner$ You", host());
                create.setActivatingPlayer(horde);
                AbilityUtils.resolve(create);
            } else if (!((HordeController) horde.getController()).castWaveSpell(top)) {
                if (top.getZone().getZoneType() != ZoneType.Graveyard) {
                    game.getAction().moveTo(ZoneType.Graveyard, top, cause, AbilityKey.newMap());
                }
                log("Cannot cast " + top.getName() + "; its wave slot is still consumed.");
            }
            scheduleSettlement();
        }
        @Override public boolean isAbility() { return false; }
        @Override public boolean isCounterableBy(final SpellAbility cause) { return false; }
    }

    private void scheduleSettlement() {
        if (scheduled || settling || terminal || health != HordeMode.Health.DECK || game.isGameOver()) { return; }
        scheduled = true;
        game.addSBACheckedCommand(new GameCommand() {
            private static final long serialVersionUID = 1L;
            @Override public void run() {
                // Keep scheduled true while running: zone events must not append to this iterated list.
                settling = true;
                try {
                    if (terminal || game.isGameOver() || horde.hasLost()) { return; }
                    if (horde.getCardsIn(ZoneType.Library).isEmpty()) {
                        terminal = true;
                        log("Horde library is empty. Survivors win.");
                        // Scenario defeat is unconditional, including if the horde stole a loss-prevention card.
                        horde.loseConditionMet(GameLossReason.OpponentWon, HordeMode.NAME);
                        game.getAction().checkGameOverCondition();
                    }
                } finally { settling = false; scheduled = false; }
            }
        });
    }

    private void log(final String text) {
        game.fireEvent(new GameEventAddLog(GameLogEntryType.INFORMATION, "[Zombie Apocalypse] " + text));
    }
}
