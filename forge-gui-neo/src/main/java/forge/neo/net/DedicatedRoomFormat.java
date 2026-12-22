package forge.neo.net;

import java.util.Locale;

import forge.deck.Deck;
import forge.gamemodes.match.GameLobby;
import forge.gamemodes.limited.BoosterDraft;
import forge.gamemodes.limited.LimitedPoolType;
import forge.gamemodes.limited.SealedCardPoolGenerator;
import forge.gamemodes.net.EventFormat;
import forge.gamemodes.net.server.ServerGameLobby;
import forge.neo.horde.Horde;
import forge.neo.horde.HordeBattle;
import forge.neo.match.NeoFormat;

/** Validated server rules for the modes the dedicated runner can configure. */
record DedicatedRoomFormat(Mode mode, NetHorde horde, NeoLobby.Archenemy archenemy, int archenemySeat,
                           int sealedBoosters, int draftPod, int pickSeconds, int graceSeconds) {
    enum Mode {
        COMMANDER,
        CONSTRUCTED,
        TWO_HEADED_GIANT,
        PLANECHASE,
        ARCHENEMY,
        HORDE,
        SEALED,
        DRAFT
    }

    static DedicatedRoomFormat parse(final String[] args, final String requested, final int players) {
        final String name = requested.toUpperCase(Locale.ROOT);
        final Mode mode = Mode.valueOf("STANDARD".equals(name) ? "CONSTRUCTED" : name);
        if (mode == Mode.TWO_HEADED_GIANT && players != 4) {
            throw new IllegalArgumentException("Two-Headed Giant requires four players.");
        }

        final String hordeId = option(args, "horde", "zombies");
        if (mode == Mode.HORDE && !NetHorde.RANDOM.equals(hordeId) && Horde.byId(hordeId) == null) {
            throw new IllegalArgumentException("Unsupported Horde.");
        }
        final NetHorde horde = mode == Mode.HORDE ? new NetHorde(hordeId,
                HordeBattle.Level.valueOf(option(args, "horde-level", "NORMAL").toUpperCase(Locale.ROOT)),
                HordeBattle.Size.valueOf(option(args, "horde-size", "SHORT").toUpperCase(Locale.ROOT)),
                HordeBattle.Life.valueOf(option(args, "horde-life", "FORTY").toUpperCase(Locale.ROOT))) : null;

        final NeoLobby.Archenemy archenemy = mode == Mode.ARCHENEMY
                ? NeoLobby.Archenemy.valueOf(option(args, "archenemy-mode", "ONE").toUpperCase(Locale.ROOT))
                : NeoLobby.Archenemy.OFF;
        final int seat = mode == Mode.ARCHENEMY ? Integer.parseInt(option(args, "archenemy-seat", "0")) : 0;
        if (mode == Mode.ARCHENEMY && (archenemy == NeoLobby.Archenemy.OFF || seat < 0 || seat >= players)) {
            throw new IllegalArgumentException("Archenemy requires ONE or ALL and a valid seat.");
        }
        if ((mode == Mode.SEALED || mode == Mode.DRAFT)
                && !"FULL".equalsIgnoreCase(option(args, "limited-product", "FULL"))) {
            throw new IllegalArgumentException("The headless Limited product is FULL.");
        }
        final int boosters = mode == Mode.SEALED ? bounded(args, "sealed-boosters", 6, 3, 12) : 0;
        final int pod = mode == Mode.DRAFT ? bounded(args, "draft-pod", players, players, BoosterDraft.N_PLAYERS) : players;
        final int picks = mode == Mode.DRAFT ? bounded(args, "draft-pick-seconds", 60, 15, 180) : 0;
        final int grace = mode == Mode.DRAFT ? bounded(args, "draft-grace-seconds", 120, 30, 300) : 0;
        return new DedicatedRoomFormat(mode, horde, archenemy, seat, boosters, pod, picks, grace);
    }

    void configure(final ServerGameLobby lobby) {
        NeoLobby.setFormat(lobby, matchFormat());
        switch (mode) {
            case TWO_HEADED_GIANT -> NeoLobby.setTwoHeaded(lobby, true);
            case PLANECHASE -> NeoLobby.setPlanechase(lobby, true);
            case ARCHENEMY -> {
                NeoLobby.setArchenemy(lobby, archenemy);
                NeoLobby.setArchenemySeat(lobby, archenemySeat);
            }
            case HORDE -> NeoLobby.setHorde(lobby, horde);
            case DRAFT, SEALED -> configureLimited(lobby);
            default -> { }
        }
    }

    boolean limited() {
        return mode == Mode.SEALED || mode == Mode.DRAFT;
    }

    private void configureLimited(final ServerGameLobby lobby) {
        lobby.setLimitedMode(true);
        if (mode == Mode.SEALED) {
            lobby.createEvent(EventFormat.SEALED);
            final var event = lobby.getCurrentEvent();
            event.setPoolType(LimitedPoolType.Full);
            event.setProductDescription("Full: " + sealedBoosters + " generic boosters");
            event.setSealedGenerator(new SealedCardPoolGenerator(sealedBoosters));
            event.setSealedPodSize(draftPod);
        } else {
            final BoosterDraft draft = BoosterDraft.createDraftForNetwork(LimitedPoolType.Full);
            if (draft == null) {
                throw new IllegalStateException("The Full draft product could not be loaded");
            }
            draft.setPodSize(draftPod);
            draft.setDoublePick(draft.getDefaultPicks(draftPod));
            if (!NeoNetEvent.configure(lobby, EventFormat.BOOSTER_DRAFT, LimitedPoolType.Full, draft, pickSeconds, graceSeconds)) {
                throw new IllegalStateException("The Full draft event could not be configured");
            }
        }
        lobby.selectEventForMatch(lobby.getCurrentEvent().getEventId(), true);
    }

    void prepareStart(final GameLobby lobby) {
        switch (mode) {
            case TWO_HEADED_GIANT -> NeoLobby.setTwoHeaded(lobby, true);
            case PLANECHASE -> NeoLobby.preparePlanes(lobby);
            case ARCHENEMY -> {
                NeoLobby.setArchenemySeat(lobby, archenemySeat);
                NeoLobby.prepareSchemes(lobby);
            }
            case HORDE -> NeoLobby.setHorde(lobby, horde);
            default -> { }
        }
    }

    boolean isDeckLegal(final Deck deck) {
        return deck != null && matchFormat().getGameType().getDeckFormat().getDeckConformanceProblem(deck) == null;
    }

    private NeoFormat matchFormat() {
        return limited() || mode == Mode.CONSTRUCTED ? NeoFormat.ESTANDAR : NeoFormat.COMMANDER;
    }

    private static int bounded(final String[] args, final String key, final int fallback, final int min, final int max) {
        final int value = Integer.parseInt(option(args, key, Integer.toString(fallback)));
        if (value < min || value > max) {
            throw new IllegalArgumentException(key + " must be between " + min + " and " + max);
        }
        return value;
    }

    private static String option(final String[] args, final String name, final String fallback) {
        final String prefix = "--" + name + "=";
        for (final String arg : args) {
            if (arg.startsWith(prefix)) {
                return arg.substring(prefix.length());
            }
        }
        return fallback;
    }
}
