package forge.neo.net;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import forge.deck.Deck;
import forge.gamemodes.match.GameLobby;
import forge.gamemodes.match.LobbySlot;
import forge.gamemodes.match.LobbySlotType;
import forge.gamemodes.net.server.ServerGameLobby;
import forge.neo.horde.HordeMode;
import forge.neo.horde.HordeSetupCodec;

/** Host-authoritative Horde configuration. The locked AI profile travels in GameLobbyData. */
public final class HordeLobby {
    public static final String RULES = HordeMode.RULES_VERSION;
    private static final String PROFILE = "neoforge-horde:";
    private static final String ACK = "[neoforge-horde-ack:";
    private static final Map<GameLobby, State> STATES = new java.util.WeakHashMap<>();
    private static volatile GameLobby hosting;

    private static final class State {
        final HordeMode.Setup setup;
        String roster;
        String config;
        final Map<Integer, String> acknowledgements = new HashMap<>();
        State(final HordeMode.Setup setup) { this.setup = setup; }
    }

    private HordeLobby() { }

    public static boolean enabled(final GameLobby lobby) {
        return profile(lobby) != null;
    }

    private static String profile(final GameLobby lobby) {
        if (lobby == null || lobby.getNumberOfSlots() != 4) { return null; }
        final LobbySlot slot = lobby.getSlot(3);
        if (slot == null || slot.getType() != LobbySlotType.AI) { return null; }
        final String profile = slot.getAiProfile();
        return profile != null && profile.startsWith(PROFILE) ? profile : null;
    }

    public static HordeMode.Setup setup(final GameLobby lobby) {
        return parseSetup(profile(lobby));
    }

    private static HordeMode.Setup parseSetup(final String profile) {
        if (profile == null) { return null; }
        final int versionSeparator = profile.lastIndexOf(':');
        final int nonceSeparator = profile.lastIndexOf(':', versionSeparator - 1);
        if (nonceSeparator < PROFILE.length()) { return null; }
        try {
            final String nonce = profile.substring(nonceSeparator + 1, versionSeparator);
            if (!UUID.fromString(nonce).toString().equals(nonce)) { return null; }
            final String options = profile.substring(PROFILE.length(), nonceSeparator);
            final var fullSetup = HordeSetupCodec.decode(options);
            final var setup = fullSetup == null ? decodeLegacy(options) : fullSetup;
            return setup != null && HordeMode.rulesVersion(setup.scenario()).equals(profile.substring(versionSeparator + 1))
                    ? setup : null;
        } catch (final IllegalArgumentException e) {
            return null;
        }
    }

    private static HordeMode.Setup decodeLegacy(final String options) {
        final String[] fields = options.split(":", -1);
        if (fields.length != 2 && fields.length != 3) { return null; }
        final int offset = fields.length - 2;
        final var scenario = offset == 0 ? HordeMode.Scenario.ZOMBIE : HordeMode.Scenario.valueOf(fields[0]);
        if (offset == 1 && scenario == HordeMode.Scenario.ZOMBIE) { return null; }
        final var setup = new HordeMode.Setup(HordeMode.Health.valueOf(fields[offset]),
                Integer.parseInt(fields[offset + 1]), scenario);
        return legacyOptions(setup) != null ? setup : null;
    }

    /** Only settings supported by the original wire formats may be sent to older guests. */
    private static String legacyOptions(final HordeMode.Setup setup) {
        return switch (setup.scenario()) {
            case ZOMBIE -> setup.equals(new HordeMode.Setup(setup.health(), setup.deckSize()))
                    ? setup.health().name() + ":" + setup.deckSize() : null;
            case CLASSIC -> setup.equals(HordeMode.Setup.classic()) ? "CLASSIC:DECK:75" : null;
            case ELDRAZI -> setup.equals(HordeMode.Setup.eldrazi()) ? "ELDRAZI:DECK:60" : null;
        };
    }

    public static synchronized void configure(final GameLobby lobby, final HordeMode.Setup setup) {
        if (!(lobby instanceof ServerGameLobby) || lobby.isMatchActive()) {
            throw new IllegalStateException("Only the idle host can configure Horde mode");
        }
        final State current = STATES.get(lobby);
        if (setup == null && !enabled(lobby) && current == null) { return; }
        if (current != null && current.setup.equals(setup) && setup.equals(setup(lobby))) { return; }
        // Never shift a connected guest's transport index.
        for (int i = 3; i < lobby.getNumberOfSlots(); i++) {
            final LobbySlotType type = lobby.getSlot(i).getType();
            if (type == LobbySlotType.REMOTE || type == LobbySlotType.LOCAL) {
                throw new IllegalStateException("Horde mode needs three survivor seats; a guest occupies seat " + (i + 1));
            }
        }
        if (setup != null && (!HordeMode.appliesTo(NeoLobby.formatOf(lobby)) || NeoNetEvent.isLimited(lobby))) {
            throw new IllegalStateException("Choose Commander or Constructed first");
        }
        STATES.remove(lobby);
        if (setup == null) {
            if (enabled(lobby)) {
                lobby.getSlot(3).setAiProfile(null);
                lobby.getSlot(3).setName(NeoLobby.freeAiName(lobby));
                lobby.getSlot(3).setDeck(null);
                for (int i = 0; i < 4; i++) {
                    lobby.getSlot(i).setTeam(i);
                    lobby.getSlot(i).setIsReady(false);
                }
            }
            if (hosting == lobby) { hosting = null; }
            lobby.setData(lobby.getData());
            return;
        }
        NeoLobby.setArchenemy(lobby, NeoLobby.Archenemy.OFF);
        NeoLobby.setPlanechase(lobby, false);
        lobby.removeVariant(forge.game.GameType.TwoHeadedGiant);
        while (lobby.getNumberOfSlots() > 4) { NeoLobby.removeSeat(lobby, lobby.getNumberOfSlots() - 1); }
        while (lobby.getNumberOfSlots() < 4) { lobby.addSlot(); }
        final LobbySlot horde = lobby.getSlot(3);
        horde.setType(LobbySlotType.AI);
        horde.setName(switch (setup.scenario()) {
            case CLASSIC -> "Classic Zombie Horde";
            case ELDRAZI -> "Eldrazi Horde";
            case ZOMBIE -> "Zombie Horde";
        });
        horde.setAiProfile(PROFILE + "pending");
        horde.setDeck(null);
        for (int i = 0; i < 4; i++) {
            lobby.getSlot(i).setTeam(i == 3 ? 1 : 0);
            lobby.getSlot(i).setIsArchenemy(false);
            lobby.getSlot(i).setIsReady(false);
        }
        STATES.put(lobby, new State(setup));
        hosting = lobby;
        sync(lobby);
    }

    private static String roster(final GameLobby lobby) {
        final StringBuilder out = new StringBuilder(NeoLobby.formatOf(lobby).name())
                .append(NeoLobby.variants(lobby));
        for (int i = 0; i < 3; i++) {
            final LobbySlot slot = lobby.getSlot(i);
            out.append('|').append(slot.getType()).append(':').append(slot.getName());
        }
        return out.toString();
    }

    /** Refresh the nonce whenever the rules, format, or authenticated seat roster change. */
    public static synchronized void sync(final GameLobby lobby) {
        final State state = STATES.get(lobby);
        if (state == null || lobby.isMatchActive() || lobby.getNumberOfSlots() != 4) { return; }
        final String roster = roster(lobby);
        if (!roster.equals(state.roster)) {
            state.roster = roster;
            final String legacy = legacyOptions(state.setup);
            final String options = legacy == null ? HordeSetupCodec.encode(state.setup) : legacy;
            state.config = PROFILE + options + ":" + UUID.randomUUID() + ":" + HordeMode.rulesVersion(state.setup.scenario());
            state.acknowledgements.clear();
            lobby.getSlot(3).setAiProfile(state.config);
            lobby.setData(lobby.getData());
        }
    }

    public static String acknowledgement(final GameLobby lobby) {
        final String profile = profile(lobby);
        return parseSetup(profile) == null ? null : ACK + profile + "]";
    }

    /** source is supplied by Forge's authenticated MessageHandler, never the packet author. */
    public static synchronized boolean receive(final GameLobby lobby, final String source, final String message) {
        if (message == null || !message.startsWith(ACK)) { return false; }
        sync(lobby);
        final State state = STATES.get(lobby);
        if (state != null && (ACK + state.config + "]").equals(message)) {
            for (int i = 0; i < 3; i++) {
                final LobbySlot slot = lobby.getSlot(i);
                if (slot.getType() == LobbySlotType.REMOTE && java.util.Objects.equals(source, slot.getName())) {
                    state.acknowledgements.put(i, state.config);
                }
            }
        }
        return true;
    }

    public static synchronized String launchProblem(final GameLobby lobby) {
        if (!enabled(lobby)) {
            return STATES.containsKey(lobby) ? "Horde mode requires a locked fourth Horde seat" : null;
        }
        sync(lobby);
        final State state = STATES.get(lobby);
        if (state == null) { return "Horde mode must be configured by this host"; }
        if (!state.config.equals(lobby.getSlot(3).getAiProfile())) { return "Horde mode configuration has changed"; }
        for (final forge.game.GameType variant : NeoLobby.variants(lobby)) {
            if (variant != forge.game.GameType.Commander && variant != forge.game.GameType.Constructed) {
                return "Horde mode provides its own team rules and cannot combine with other variants";
            }
        }
        if (NeoLobby.archenemyOf(lobby) != NeoLobby.Archenemy.OFF || NeoLobby.planechaseOn(lobby)
                || NeoNetEvent.isLimited(lobby) || !HordeMode.appliesTo(NeoLobby.formatOf(lobby))) {
            return "Horde mode requires Commander or Constructed without other variants";
        }
        for (int i = 0; i < 3; i++) {
            final LobbySlot slot = lobby.getSlot(i);
            if (slot.getType() == LobbySlotType.OPEN) { return "Horde mode requires exactly three survivors"; }
            if (slot.getType() == LobbySlotType.REMOTE && !state.config.equals(state.acknowledgements.get(i))) {
                return "Waiting for Horde rules acknowledgement from " + slot.getName();
            }
        }
        return null;
    }

    /** Legal transport scaffold only: the actual Horde deck is installed after lobby legality checks. */
    public static void prepareStart(final GameLobby lobby) {
        final String problem = launchProblem(lobby);
        if (problem != null) { throw new IllegalStateException(problem); }
        if (!enabled(lobby)) { return; }
        Deck scaffold = null;
        for (int i = 0; i < 3 && scaffold == null; i++) { scaffold = lobby.getSlot(i).getDeck(); }
        if (scaffold == null) { throw new IllegalStateException("Choose survivor decks first"); }
        lobby.getSlot(3).setDeck((Deck) scaffold.copyTo(lobby.getSlot(3).getName() + " (lobby validation)"));
    }

    static synchronized HordeMode.Setup matchSetup() {
        final GameLobby lobby = hosting;
        if (lobby == null) { return null; }
        final String problem = launchProblem(lobby);
        if (problem != null) { throw new IllegalStateException(problem); }
        return setup(lobby);
    }

    public static synchronized void clear() { STATES.clear(); hosting = null; }

    public static synchronized void clear(final GameLobby lobby) {
        STATES.remove(lobby);
        if (hosting == lobby) { hosting = null; }
    }
}
