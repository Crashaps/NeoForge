package forge.neo.horde;

import java.util.HashMap;
import java.util.Map;
import java.util.ArrayDeque;
import java.util.Deque;

import com.google.common.collect.HashMultiset;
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
import forge.game.event.GameEventCardStatsChanged;
import forge.game.event.GameEventPlayerDamaged;
import forge.game.event.GameEventSpellRemovedFromStack;
import forge.game.event.GameEventTurnPhase;
import forge.game.phase.PhaseType;
import forge.game.player.GameLossReason;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.item.PaperCard;

/** Per-game wave state; no timers, background mutation or global match counters. */
public final class HordeRules {
    private final Game game;
    private final Player horde;
    private final HordeMode.Health health;
    private final EldraziBalance balance;
    private final Deque<PaperCard> breachPile;
    private final Map<Integer, Integer> preparation = new HashMap<>();
    private int lastCompletedTurn = -1;
    private int waveTurn = -1;
    private int remaining;
    private int lastRoll;
    private int lastDieSides;
    private int waves;
    private int entriesPlayed;
    private int breaches;
    private int nonTokensRemaining;
    private int pendingDamage;
    private boolean scheduled;
    private boolean settling;
    private boolean terminal;
    private boolean eldraziInitialized;

    HordeRules(final Game game, final Player horde, final HordeMode.Setup setup) {
        this.game = game;
        this.horde = horde;
        this.health = setup.health();
        final boolean eldrazi = setup.scenario() == HordeMode.Scenario.ELDRAZI;
        balance = eldrazi ? new EldraziBalance(game, horde, EldraziDecks.shuffledBalance()) : null;
        breachPile = eldrazi ? new ArrayDeque<>(EldraziDecks.shuffledBreach()) : null;
        game.subscribeToEvents(this);
    }

    public int lastRoll() { return lastRoll; }
    public int lastDieSides() { return lastDieSides; }
    public int waves() { return waves; }
    public int remaining() { return remaining; }
    public int entriesPlayed() { return entriesPlayed; }
    public int breaches() { return breaches; }
    boolean isEldrazi() { return balance != null; }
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
            if (card.getName().startsWith(HordeMode.RULES_PREFIX) || HordeMode.ELDRAZI_RULES.equals(card.getName())) { return card; }
        }
        throw new IllegalStateException("Horde rule card missing");
    }

    @Subscribe public void receive(final GameEvent event) {
        if (terminal || game.isGameOver() || horde.hasLost()) { return; }
        if (isEldrazi()) {
            if (event instanceof GameEventTurnPhase && !eldraziInitialized) {
                initializeEldrazi();
            }
            if (event instanceof GameEventCardChangeZone move) { balance.observe(move); }
        }
        if (event instanceof GameEventTurnPhase phase && phase.phase() == PhaseType.CLEANUP
                && phase.playerTurn().getId() != horde.getId()
                && preparation.getOrDefault(phase.playerTurn().getId(), 0) < HordeMode.PREPARATION_TURNS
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
            } else if (event instanceof GameEventCardChangeZone
                    || (isEldrazi() && event instanceof GameEventSpellRemovedFromStack)) {
                scheduleSettlement();
            }
        }
    }

    /** Invoked only by the horde controller when it has priority. */
    SpellAbility nextAction() {
        if (terminal || game.isGameOver() || horde.hasLost() || !game.getStack().isEmpty()
                || game.getStack().hasSimultaneousStackEntries()) { return null; }
        if (isEldrazi()) {
            initializeEldrazi();
            if (libraryEmpty() && horde.getCreaturesInPlay().isEmpty()) {
                scheduleSettlement();
                return null;
            }
            if (balance.hasPending()) { return new HordeAction(host(), true); }
        }
        if (!game.getPhaseHandler().isPlayerTurn(horde)
                || game.getPhaseHandler().getPhase() != PhaseType.MAIN1
                || !isActive()) { return null; }
        if (libraryEmpty()) {
            scheduleSettlement();
            return null;
        }
        if (waveTurn != game.getPhaseHandler().getTurn()) {
            waveTurn = game.getPhaseHandler().getTurn();
            if (isEldrazi()) {
                remaining = waves == 0 ? 6 : 10;
                nonTokensRemaining = 1 + breaches;
                log("Wave " + (waves + 1) + " reveals up to " + remaining
                        + " entries, stopping after " + nonTokensRemaining + " non-token(s).");
            } else {
                final SpellAbility roll = new SpellAbility.EmptySa(host(), horde);
                lastDieSides = HordeMode.dieSides(waves);
                lastRoll = RollDiceEffect.rollDiceForPlayer(roll, horde, 1, lastDieSides);
                remaining = lastRoll;
                log("D" + lastDieSides + " = " + lastRoll + ": play " + remaining + " total cards (spells included).");
            }
            waves++;
        }
        return remaining > 0 && (!isEldrazi() || nonTokensRemaining > 0) ? new HordeAction(host(), false) : null;
    }

    boolean isWaveAction(final SpellAbility ability) { return ability instanceof HordeAction; }

    private boolean libraryEmpty() { return horde.getCardsIn(ZoneType.Library).isEmpty(); }

    private void initializeEldrazi() {
        if (eldraziInitialized) { return; }
        eldraziInitialized = true;
        for (final Card card : horde.getCardsIn(ZoneType.Library)) {
            if (EldraziDecks.isMarkedThreat(card.getName())) { balance.mark(card); }
        }
        publishEldraziStatus();
    }

    private void publishEldraziStatus() {
        // Only public counts are stored on the tracked command card, never pile order.
        final var counters = HashMultiset.<forge.game.card.CounterType>create();
        counters.add(HordeMode.BREACHES, breaches);
        counters.add(HordeMode.BREACH_LEFT, breachPile.size());
        counters.add(HordeMode.BALANCE_LEFT, balance.remaining());
        final Card ruleCard = host();
        ruleCard.setCounters(counters);
        game.fireEvent(new GameEventCardStatsChanged(ruleCard));
    }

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

    private final class HordeAction extends SpellAbility.EmptySa implements Cloneable {
        private final boolean draft;

        HordeAction(final Card source, final boolean draft) {
            super(source, horde);
            this.draft = draft;
            setDescription(draft ? "Eldrazi Horde: draft Balance rewards"
                    : scenarioName() + ": play the next horde entry (" + remaining + " remaining)");
            setStackDescription(getDescription());
        }
        @Override public boolean canPlay() { return !terminal && !game.isGameOver(); }
        @Override public void resolve() {
            // Engine AI snapshots can copy stack entries. A simulation must never mutate the live scenario.
            if (getHostCard().getGame() != game || getHostCard().getGame().isSimulationCopy()) { return; }
            if (terminal || game.isGameOver() || horde.hasLost()) { return; }
            if (draft) {
                if (!libraryEmpty() || !horde.getCreaturesInPlay().isEmpty()) {
                    balance.draftNext(this);
                    if (!game.isGameOver()) { publishEldraziStatus(); }
                }
                scheduleSettlement();
                return;
            }
            if (libraryEmpty()) {
                scheduleSettlement();
                return;
            }
            final Card top = horde.getCardsIn(ZoneType.Library).get(0);
            remaining--;
            entriesPlayed++;
            if (isEldrazi()) {
                log("Wave reveals " + top.getName() + ".");
                playEldraziEntry(top, this);
            } else {
                log("Horde plays " + top.getName() + "; " + remaining + " wave cards left.");
                if (top.hasSVar("HordeSize")) {
                    final int size = Integer.parseInt(top.getSVar("HordeSize"));
                    game.getAction().exile(top, this, AbilityKey.newMap());
                    createToken("b_2_2_zombie", " | TokenPower$ " + size + " | TokenToughness$ " + size);
                } else {
                    castOrDiscard(top, this);
                }
            }
            scheduleSettlement();
        }
        @Override public boolean isAbility() { return false; }
        @Override public boolean isCounterableBy(final SpellAbility cause) { return false; }
    }

    private void playEldraziEntry(final Card entry, final SpellAbility cause) {
        final String tokenScript = EldraziDecks.tokenScript(entry.getName());
        if (tokenScript != null) {
            game.getAction().exile(entry, cause, AbilityKey.newMap());
            createToken(tokenScript, "");
            return;
        }
        nonTokensRemaining--;
        if (EldraziDecks.BREACH_MARKER.equals(entry.getName())) {
            game.getAction().exile(entry, cause, AbilityKey.newMap());
            openBreach(cause);
        } else {
            castOrDiscard(entry, cause);
        }
    }

    private void createToken(final String script, final String parameters) {
        final SpellAbility create = AbilityFactory.getAbility(
                "DB$ Token | TokenScript$ " + script + " | TokenAmount$ 1 | TokenOwner$ You" + parameters, host());
        create.setActivatingPlayer(horde);
        AbilityUtils.resolve(create);
    }

    private void openBreach(final SpellAbility cause) {
        final PaperCard paper = breachPile.pollFirst();
        if (paper == null) { log("The Breach deck is empty."); return; }
        breaches++;
        final Card boss = game.getAction().exile(Card.fromPaperCard(paper, horde), cause, AbilityKey.newMap());
        balance.mark(boss);
        log("Breach " + breaches + " reveals " + paper.getName() + ".");
        publishEldraziStatus();
        castOrDiscard(boss, cause);
    }

    private void castOrDiscard(final Card card, final SpellAbility cause) {
        if (((HordeController) horde.getController()).castWaveSpell(card)) { return; }
        final Card current = game.getCardState(card);
        if (current != null && !current.isInZone(ZoneType.Graveyard)) {
            game.getAction().moveTo(ZoneType.Graveyard, current, cause, AbilityKey.newMap());
        }
        log("Cannot cast " + card.getName() + ". Its wave slot is used.");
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
                    if (libraryEmpty() && (!isEldrazi() || (horde.getCreaturesInPlay().isEmpty()
                            && game.getStack().isEmpty() && !game.getStack().hasSimultaneousStackEntries()))) {
                        terminal = true;
                        log(isEldrazi() ? "Horde library and battlefield are clear. Survivors win."
                                : "Horde library is empty. Survivors win.");
                        // Scenario defeat is unconditional, including if the horde stole a loss-prevention card.
                        horde.loseConditionMet(GameLossReason.OpponentWon, scenarioName());
                        game.getAction().checkGameOverCondition();
                    }
                } finally { settling = false; scheduled = false; }
            }
        });
    }

    private String scenarioName() { return isEldrazi() ? "Eldrazi Horde" : HordeMode.NAME; }

    private void log(final String text) {
        game.fireEvent(new GameEventAddLog(GameLogEntryType.INFORMATION, "[" + scenarioName() + "] " + text));
    }
}
