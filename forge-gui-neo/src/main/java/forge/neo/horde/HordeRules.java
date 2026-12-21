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
    private enum Action { WAVE_ENTRY, BALANCE_DRAFT, CLASSIC_REVEAL, CLASSIC_CAST }

    record PreparationSnapshot(int turn, int teamRounds, Map<Integer, Integer> rounds) {
        static final PreparationSnapshot EMPTY = new PreparationSnapshot(-1, 0, Map.of());
    }

    private final Game game;
    private final Player horde;
    private final HordeMode.Setup setup;
    private final HordeMode.HordePlayer lobby;
    private final HordeMode.Health health;
    private final boolean classic;
    private final Deque<Card> classicQueue = new ArrayDeque<>();
    private final EldraziBalance balance;
    private final Deque<PaperCard> breachPile;
    private final Map<Integer, Integer> preparation = new HashMap<>();
    private boolean preparationInitialized;
    private int lastCompletedTurn = -1;
    private int teamPreparation;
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

    HordeRules(final Game game, final Player horde, final HordeMode.Setup setup, final HordeMode.HordePlayer lobby) {
        this.game = game;
        this.horde = horde;
        this.setup = setup;
        this.lobby = lobby;
        this.health = setup.health();
        classic = setup.scenario() == HordeMode.Scenario.CLASSIC;
        final boolean eldrazi = setup.scenario() == HordeMode.Scenario.ELDRAZI;
        balance = eldrazi ? new EldraziBalance(game, horde, EldraziDecks.shuffledBalance()) : null;
        breachPile = eldrazi ? new ArrayDeque<>(EldraziDecks.shuffledBreach()) : null;
        game.subscribeToEvents(this);
    }

    public int lastRoll() { return lastRoll; }
    public int lastDieSides() { return lastDieSides; }
    public int waves() { return waves; }
    public int remaining() { return classic ? classicQueue.size() : remaining; }
    public int entriesPlayed() { return entriesPlayed; }
    public int breaches() { return breaches; }
    boolean isEldrazi() { return balance != null; }
    boolean isClassic() { return classic; }
    public boolean isActive() {
        final int required = setup.preparationRounds();
        if (required == 0) { return true; }
        initializePreparation();
        if (classic) { return teamPreparation >= required; }
        for (final Player player : game.getPlayers()) {
            if (player != horde && preparation.getOrDefault(player.getId(), 0) < required) {
                return false;
            }
        }
        return true;
    }

    Card host() {
        for (final Card card : horde.getCardsIn(ZoneType.Command)) {
            if (card.getName().startsWith(HordeMode.RULES_PREFIX) || HordeMode.ELDRAZI_RULES.equals(card.getName())
                    || HordeMode.CLASSIC_RULES.equals(card.getName())) { return card; }
        }
        throw new IllegalStateException("Horde rule card missing");
    }

    @Subscribe public void receive(final GameEvent event) {
        if (terminal || game.isGameOver() || horde.hasLost()) { return; }
        // Forge sets the starting phase of its AI copy before inserting command-zone cards.
        if (event instanceof GameEventTurnPhase phase) {
            initializePreparation();
            if (game.isSimulationCopy() && "dev".equals(phase.phaseDesc())) { return; }
        }
        if (isEldrazi() && !game.isSimulationCopy()) {
            if (event instanceof GameEventTurnPhase && !eldraziInitialized) {
                initializeEldrazi();
            }
            if (event instanceof GameEventCardChangeZone move) { balance.observe(move); }
        }
        if (event instanceof GameEventTurnPhase phase && phase.phase() == PhaseType.CLEANUP
                && phase.playerTurn().getId() != horde.getId() && lastCompletedTurn != game.getPhaseHandler().getTurn()) {
            countPreparation(phase);
        }
        if (health == HordeMode.Health.DECK) {
            if (event instanceof GameEventPlayerDamaged damage && damage.target().getId() == horde.getId()) {
                pendingDamage += damage.amount();
                applyDamageMill();
                scheduleSettlement();
            } else if (event instanceof GameEventCardChangeZone
                    || (requiresBoardClear() && event instanceof GameEventSpellRemovedFromStack)) {
                scheduleSettlement();
            }
        }
    }

    private void initializePreparation() {
        if (preparationInitialized || lobby == null) { return; }
        preparationInitialized = true;
        if (game.isSimulationCopy()) {
            // Forge builds its copy with the same registered Horde seat.
            final PreparationSnapshot snapshot = lobby.preparationSnapshot();
            lastCompletedTurn = snapshot.turn();
            teamPreparation = snapshot.teamRounds();
            preparation.putAll(snapshot.rounds());
        } else {
            lobby.publishPreparation(PreparationSnapshot.EMPTY);
        }
    }

    private void countPreparation(final GameEventTurnPhase phase) {
        lastCompletedTurn = game.getPhaseHandler().getTurn();
        final int required = setup.preparationRounds();
        if (classic) {
            if (teamPreparation >= required) { return; }
            teamPreparation++;
            publishPreparation();
            log("The survivors completed " + teamPreparation + "/" + required + " shared preparation turns.");
            return;
        }
        if (preparation.getOrDefault(phase.playerTurn().getId(), 0) < required) {
            preparation.merge(phase.playerTurn().getId(), 1, Integer::sum);
            publishPreparation();
            log("Preparation: " + phase.playerTurn().getName() + " " + preparation.get(phase.playerTurn().getId()) + "/" + required + " turns.");
        }
    }

    private void publishPreparation() {
        if (lobby != null && !game.isSimulationCopy()) {
            lobby.publishPreparation(new PreparationSnapshot(lastCompletedTurn, teamPreparation, Map.copyOf(preparation)));
        }
    }

    /** Invoked only by the horde controller when it has priority. */
    SpellAbility nextAction() {
        // Forge copies combat and library health, while waves and Balance drafts belong to the live match.
        if (game.isSimulationCopy() || terminal || game.isGameOver() || horde.hasLost() || !game.getStack().isEmpty()
                || game.getStack().hasSimultaneousStackEntries()) { return null; }
        if (isEldrazi()) {
            initializeEldrazi();
            if (libraryEmpty() && horde.getCreaturesInPlay().isEmpty()) {
                scheduleSettlement();
                return null;
            }
            if (balance.hasPending()) { return new HordeAction(Action.BALANCE_DRAFT); }
        }
        if (!game.getPhaseHandler().isPlayerTurn(horde)
                || game.getPhaseHandler().getPhase() != PhaseType.MAIN1
                || !isActive()) { return null; }
        if (classic) { return nextClassicAction(); }
        if (libraryEmpty()) {
            scheduleSettlement();
            return null;
        }
        if (waveTurn != game.getPhaseHandler().getTurn()) {
            waveTurn = game.getPhaseHandler().getTurn();
            if (isEldrazi()) {
                remaining = waves == 0 ? 6 : 10;
                nonTokensRemaining = waves == 0 ? setup.openingThreats() : 1 + breaches;
                log("Wave " + (waves + 1) + " reveals up to " + remaining
                        + " entries, stopping after " + nonTokensRemaining + " non-token(s).");
            } else {
                final SpellAbility roll = new SpellAbility.EmptySa(host(), horde);
                lastDieSides = setup.ramp().dieSides(waves);
                lastRoll = RollDiceEffect.rollDiceForPlayer(roll, horde, 1, lastDieSides);
                remaining = lastRoll;
                log("D" + lastDieSides + " = " + lastRoll + ": play " + remaining + " total cards (spells included).");
            }
            waves++;
        }
        return remaining > 0 && (!isEldrazi() || nonTokensRemaining > 0) ? new HordeAction(Action.WAVE_ENTRY) : null;
    }

    boolean isWaveAction(final SpellAbility ability) { return ability instanceof HordeAction; }

    private SpellAbility nextClassicAction() {
        if (classicQueue.isEmpty() && victoryReady()) {
            scheduleSettlement();
            return null;
        }
        if (!classicQueue.isEmpty()) { return new HordeAction(Action.CLASSIC_CAST); }
        if (waveTurn == game.getPhaseHandler().getTurn()
                || (libraryEmpty() && horde.getCardsIn(ZoneType.Hand).stream().noneMatch(HordeRules::canRecast))) {
            return null;
        }
        waveTurn = game.getPhaseHandler().getTurn();
        return new HordeAction(Action.CLASSIC_REVEAL);
    }

    private static boolean canRecast(final Card card) {
        return card.getFirstSpellAbility() != null && !ClassicHordeDeck.MARKERS.contains(card.getName());
    }

    private void revealClassicWave(final SpellAbility cause) {
        if (!libraryEmpty()) {
            // Snapshot the wave before anyone reacts. The deck's remaining order, and any
            // replacement affecting exile, cannot cause additional entries this turn.
            final var revealed = new java.util.ArrayList<Card>();
            for (final Card card : horde.getCardsIn(ZoneType.Library)) {
                revealed.add(card);
                if (!ClassicHordeDeck.MARKERS.contains(card.getName())) { break; }
            }
            waves++;
            for (final Card card : revealed) {
                final Card exiled = game.getAction().exile(card, cause, AbilityKey.newMap());
                if (exiled != null && exiled.isInZone(ZoneType.Exile)) { classicQueue.addLast(exiled); }
            }
            log("Wave " + waves + " revealed " + revealed.stream().map(Card::getName)
                    .collect(java.util.stream.Collectors.joining(", ")) + ".");
        }
        // Cards bounced earlier are tried once this main phase, after the revealed cards.
        for (final Card card : horde.getCardsIn(ZoneType.Hand)) {
            if (canRecast(card)) { classicQueue.addLast(card); }
        }
    }

    private void castClassicEntry(final SpellAbility cause) {
        final Card queued = classicQueue.pollFirst();
        if (queued == null) { return; }
        final Card current = game.getCardState(queued);
        if (current == null || !current.equalsWithGameTimestamp(queued)) { return; }
        if (current.isInZone(ZoneType.Hand)) {
            if (((HordeController) horde.getController()).castWaveSpell(current)) {
                log("Recast " + current.getName() + " from the Horde's hand.");
            }
        } else if (current.isInZone(ZoneType.Exile)) {
            entriesPlayed++;
            castOrDiscard(current, cause);
        }
    }

    private boolean libraryEmpty() { return horde.getCardsIn(ZoneType.Library).isEmpty(); }
    private boolean requiresBoardClear() { return classic || isEldrazi(); }

    private boolean victoryReady() {
        return libraryEmpty() && (!requiresBoardClear() || (horde.getCreaturesInPlay().isEmpty()
                && classicQueue.isEmpty() && game.getStack().isEmpty() && !game.getStack().hasSimultaneousStackEntries()));
    }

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
        private final Action action;

        HordeAction(final Action action) {
            super(host(), horde);
            this.action = action;
            setDescription(switch (action) {
                case BALANCE_DRAFT -> "Eldrazi Horde: draft Balance rewards";
                case CLASSIC_REVEAL -> "Classic Zombie Horde: reveal the next wave";
                case CLASSIC_CAST -> "Classic Zombie Horde: play the next card";
                case WAVE_ENTRY -> scenarioName() + ": play the next horde entry (" + remaining + " remaining)";
            });
            setStackDescription(getDescription());
        }
        @Override public boolean canPlay() { return !terminal && !game.isGameOver(); }
        @Override public void resolve() {
            // Engine AI snapshots can copy stack entries. A simulation must never mutate the live scenario.
            if (getHostCard().getGame() != game || getHostCard().getGame().isSimulationCopy()) { return; }
            if (terminal || game.isGameOver() || horde.hasLost()) { return; }
            if (action == Action.BALANCE_DRAFT) {
                if (!libraryEmpty() || !horde.getCreaturesInPlay().isEmpty()) {
                    balance.draftNext(this);
                    if (!game.isGameOver()) { publishEldraziStatus(); }
                }
                scheduleSettlement();
                return;
            }
            if (action == Action.CLASSIC_REVEAL || action == Action.CLASSIC_CAST) {
                if (action == Action.CLASSIC_REVEAL) { revealClassicWave(this); }
                else { castClassicEntry(this); }
                scheduleSettlement();
                return;
            }
            if (libraryEmpty()) {
                scheduleSettlement();
                return;
            }
            if (isEldrazi() && waves == setup.breachWave() && breaches == 0
                    && remaining == (waves == 1 ? 6 : 10)) {
                prioritizeBreach();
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

    private void prioritizeBreach() {
        for (final Card card : horde.getCardsIn(ZoneType.Library)) {
            if (EldraziDecks.BREACH_MARKER.equals(card.getName())) {
                horde.getZone(ZoneType.Library).reorder(card, 0);
                return;
            }
        }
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
        if (current != null && classic && ClassicHordeDeck.MARKERS.contains(current.getName())) {
            if (!current.isInZone(ZoneType.Exile)) { game.getAction().exile(current, cause, AbilityKey.newMap()); }
        } else if (current != null && !current.isInZone(ZoneType.Graveyard)) {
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
                    if (victoryReady()) {
                        terminal = true;
                        log(requiresBoardClear() ? "Horde library and battlefield are clear. Survivors win."
                                : "Horde library is empty. Survivors win.");
                        // Scenario defeat is unconditional, including if the horde stole a loss-prevention card.
                        horde.loseConditionMet(GameLossReason.OpponentWon, scenarioName());
                        game.getAction().checkGameOverCondition();
                    }
                } finally { settling = false; scheduled = false; }
            }
        });
    }

    private String scenarioName() {
        if (classic) { return HordeMode.CLASSIC_NAME; }
        return isEldrazi() ? "Eldrazi Horde" : HordeMode.NAME;
    }

    private void log(final String text) {
        game.fireEvent(new GameEventAddLog(GameLogEntryType.INFORMATION, "[" + scenarioName() + "] " + text));
    }
}
