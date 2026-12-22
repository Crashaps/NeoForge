package forge.neo.net;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import forge.game.GameView;
import forge.gamemodes.match.HostedMatch;
import forge.gamemodes.match.LobbySlot;
import forge.gamemodes.match.LobbySlotType;
import forge.gamemodes.net.EventPhase;
import forge.gamemodes.net.event.MessageEvent;
import forge.gamemodes.net.server.FServerManager;
import forge.gamemodes.net.server.ServerGameLobby;
import forge.interfaces.IUpdateable;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.neo.NeoVersion;
import forge.neo.platform.NeoGuiBase;

/** Headless room controlled exclusively over its supervisor's process pipes. */
public final class DedicatedRoom {
    private static final int MAX_COMMAND = 4_096;
    private static final int RESPONSE_HISTORY = 512;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9._:-]{1,80}");
    private static final Pattern MEMBER_IDENTIFIER = Pattern.compile("[A-Za-z0-9_-]{1,80}");

    private record Config(String room, long generation, int players, InetSocketAddress bind, Path keyStore,
                          DedicatedRoomFormat format, boolean spectators) {
        static Config parse(final String[] args) throws IOException {
            validateProfile(args);
            final String room = required(args, "room");
            if (!IDENTIFIER.matcher(room).matches()) {
                throw new IllegalArgumentException("Invalid room identifier.");
            }
            final int players = Integer.parseInt(required(args, "players"));
            final int port = Integer.parseInt(required(args, "port"));
            final long generation = Long.parseLong(required(args, "generation"));
            if (players < 2 || players > 4 || port < 1 || port > 65_535 || generation < 1) {
                throw new IllegalArgumentException("Provide 2–4 players, a TCP port and a positive generation.");
            }
            final DedicatedRoomFormat format = DedicatedRoomFormat.parse(args, required(args, "format"), players);
            final boolean spectators = flag(args, "spectators");
            final InetAddress address = InetAddress.getByName(required(args, "bind"));
            if (!address.isLoopbackAddress() && !address.isSiteLocalAddress()) {
                throw new IllegalArgumentException("Bind the room to a private or loopback address.");
            }
            return new Config(room, generation, players, new InetSocketAddress(address, port),
                    Path.of(required(args, "tls-keystore")), format, spectators);
        }
    }

    private record Request(String id, String op, String memberId) {
    }

    private record Completed(Request request, JsonObject response) {
    }

    private final Config config;
    private final PrintStream output;
    private final FServerManager server;
    private final CloudRoomAdmission admission;
    private final ServerGameLobby lobby;
    private final Map<String, Completed> completed = new LinkedHashMap<>();
    private boolean startPrepared = true;
    private int matchNumber;
    private boolean locked;
    private boolean limitedRosterFixed;
    private volatile JsonObject lastResult;
    private boolean closing;

    private DedicatedRoom(final Config config, final PrintStream output, final CloudRoomAdmission admission) {
        this.config = config;
        this.output = output;
        this.admission = admission;
        server = FServerManager.getInstance();
        lobby = new ServerGameLobby();
        final LobbySlot first = lobby.getSlot(0);
        first.setType(LobbySlotType.OPEN);
        first.setName(null);
        first.setIsReady(false);
        while (lobby.getNumberOfSlots() < config.players()) {
            lobby.addSlot();
        }
        config.format().configure(lobby);
        server.setLobby(lobby);
        lobby.setListener(new IUpdateable() {
            @Override
            public void update(final boolean fullUpdate) {
                server.updateLobbyState();
            }

            @Override
            public void update(final int index, final LobbySlotType type) {
                // Full lobby updates also carry the slot state.
            }
        });
    }

    /** Run before NeoForge can initialize its default player profile. */
    public static void validateProfile(final String[] args) {
        final Path profile = Path.of(required(args, "profile")).toAbsolutePath().normalize();
        final String assetsProperty = System.getProperty("forge.assetsDir");
        if (!Boolean.getBoolean("java.awt.headless") || assetsProperty == null
                || System.getProperty("neo.dataDir") != null
                || !profile.equals(Path.of(System.getProperty("user.home")).toAbsolutePath().normalize())) {
            throw new IllegalArgumentException("Use headless Java, explicit staged assets and an isolated user.home.");
        }
        if (File.separatorChar == '\\' && (!withinProfile("APPDATA", profile) || !withinProfile("LOCALAPPDATA", profile))) {
            throw new IllegalArgumentException("Set APPDATA and LOCALAPPDATA inside the isolated profile.");
        }
        final Path assets = Path.of(assetsProperty).toAbsolutePath().normalize();
        if (!Files.isDirectory(assets.resolve("res")) || Files.exists(assets.resolve("forge.profile.properties"))) {
            throw new IllegalArgumentException("Use staged assets containing res/ without a shared profile file.");
        }
    }

    public static void run(final String[] args, final PrintStream output) {
        try {
            final Config config = Config.parse(args);
            final FServerManager server = FServerManager.getInstance();
            new DedicatedRoom(config, output, new CloudRoomAdmission(loadTls(config.keyStore()),
                    member -> server.dedicatedAdmissionError(member) == null)).serve();
        } catch (final IOException | GeneralSecurityException e) {
            throw new IllegalStateException("Cannot run the dedicated room", e);
        }
    }

    private void serve() throws IOException {
        FModel.getPreferences().setPref(FPref.ENFORCE_DECK_LEGALITY, true);
        NeoGuiBase.setGuiGameFactory(() -> {
            throw new IllegalStateException("A dedicated room cannot request a local player interface.");
        });
        NeoLobby.markHosting();
        try {
            server.setDedicatedAnnouncement(new MessageEvent(NetHorde.DEDICATED_SOURCE,
                    NetHorde.message(config.format().horde())), NetHorde::isMessage);
            server.startDedicatedServer(config.bind(), admission::install);
            final JsonObject ready = new JsonObject();
            ready.addProperty("event", "ready");
            ready.addProperty("room", config.room());
            ready.addProperty("generation", config.generation());
            ready.addProperty("port", config.bind().getPort());
            ready.addProperty("players", config.players());
            ready.addProperty("format", config.format().mode().name());
            ready.addProperty("spectators", config.spectators());
            write(ready);
            final BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String line;
            while (!closing && (line = readCommand(input)) != null) {
                write(handle(line));
            }
        } finally {
            try {
                if (config.format().limited()) {
                    synchronized (lobby) {
                        lobby.clearCurrentEvent();
                    }
                }
            } finally {
                NeoLobby.stopHosting();
                NeoGuiBase.setGuiGameFactory(null);
            }
        }
    }

    private JsonObject handle(final String line) {
        final Request request;
        try {
            final JsonObject command = JsonParser.parseString(line).getAsJsonObject();
            request = new Request(string(command, "id"), string(command, "op"), string(command, "memberId"));
        } catch (final IllegalStateException | JsonParseException e) {
            return error("", "INVALID_COMMAND");
        }
        if (!IDENTIFIER.matcher(request.id()).matches()) {
            return error("", "INVALID_ID");
        }
        final Completed cached = completed.get(request.id());
        if (cached != null) {
            return cached.request().equals(request) ? cached.response() : error(request.id(), "ID_REUSED");
        }

        final JsonObject response = switch (request.op()) {
            case "status" -> success(request.id(), status());
            case "grant" -> grant(request);
            case "start" -> start(request.id());
            case "lock" -> lock(request.id(), true);
            case "unlock" -> lock(request.id(), false);
            case "kick", "revoke" -> changeAccess(request, false);
            case "restore" -> changeAccess(request, true);
            case "reserve" -> reservation(request, true);
            case "unreserve" -> reservation(request, false);
            case "mute" -> mute(request, true);
            case "unmute" -> mute(request, false);
            case "rematch" -> rematch(request.id());
            case "reset_event" -> resetEvent(request.id());
            case "watch" -> watch(request.id());
            case "close_idle" -> closeIdle(request.id());
            case "close" -> {
                closing = true;
                yield success(request.id(), new JsonObject());
            }
            default -> error(request.id(), "UNKNOWN_OPERATION");
        };
        if (completed.size() == RESPONSE_HISTORY) {
            completed.remove(completed.keySet().iterator().next());
        }
        completed.put(request.id(), new Completed(request, response));
        return response;
    }

    private JsonObject grant(final Request request) {
        if (!MEMBER_IDENTIFIER.matcher(request.memberId()).matches()) {
            return error(request.id(), "INVALID_MEMBER");
        }
        synchronized (lobby) {
            final String refused = server.dedicatedAdmissionError(request.memberId());
            if (refused != null) {
                return error(request.id(), refused);
            }
            final JsonObject grant = new JsonObject();
            try {
                grant.addProperty("ticket", admission.grant(request.memberId()));
            } catch (final IllegalStateException e) {
                return error(request.id(), "ADMISSION_UNAVAILABLE");
            }
            return success(request.id(), grant);
        }
    }

    private JsonObject status() {
        synchronized (lobby) {
            final JsonObject result = new JsonObject();
            result.addProperty("state", roomState());
            result.addProperty("format", config.format().mode().name());
            result.addProperty("build", NeoVersion.neoVersion());
            result.addProperty("locked", locked || limitedRosterFixed);
            result.addProperty("reservationCount", server.dedicatedReservationCount());
            result.addProperty("spectators", config.spectators());
            result.addProperty("matchNumber", matchNumber);
            if (config.format().limited()) {
                result.addProperty("limitedPhase", limitedPhase());
            }
            final JsonObject outcome = lastResult;
            if (outcome != null) {
                result.add("lastResult", outcome);
            }
            final JsonArray seats = new JsonArray();
            for (int index = 0; index < config.players(); index++) {
                final LobbySlot slot = lobby.getSlot(index);
                final JsonObject seat = new JsonObject();
                seat.addProperty("index", index);
                seat.addProperty("occupied", slot.getType() == LobbySlotType.REMOTE);
                seat.addProperty("connected", server.isDedicatedSeatConnected(index));
                final String member = server.getDedicatedSeatMember(index);
                seat.addProperty("memberId", member);
                seat.addProperty("muted", server.isDedicatedMemberMuted(member));
                seat.addProperty("ready", slot.isReady());
                seat.addProperty("name", slot.getName());
                seat.addProperty("team", slot.getTeam());
                final var deck = slot.getDeck();
                seat.addProperty("hasDeck", deck != null);
                seat.addProperty("deckLegal", deckLegal(index, slot));
                seats.add(seat);
            }
            result.add("seats", seats);
            return result;
        }
    }

    private String roomState() {
        return lobby.isMatchActive() ? "IN_MATCH" : startPrepared ? "LOBBY" : "FINISHED";
    }

    private String limitedPhase() {
        final var event = lobby.getCurrentEvent();
        if (event.getPhase() == EventPhase.LOBBY_GATHER) {
            return "GATHERING";
        }
        for (int index = 0; index < config.players(); index++) {
            if (!server.hasDedicatedEventPool(index, event.getEventId())) {
                return config.format().mode() == DedicatedRoomFormat.Mode.DRAFT ? "DRAFTING" : "DEALING";
            }
        }
        return "BUILDING";
    }

    private boolean deckLegal(final int index, final LobbySlot slot) {
        return config.format().limited()
                ? server.isDedicatedEventDeckLegal(index, lobby.getCurrentEvent().getEventId(), slot.getDeck())
                : config.format().isDeckLegal(slot.getDeck());
    }

    private JsonObject watch(final String id) {
        if (!config.spectators()) {
            return error(id, "SPECTATORS_DISABLED");
        }
        synchronized (lobby) {
            final JsonObject view = new JsonObject();
            view.addProperty("state", roomState());
            view.addProperty("format", config.format().mode().name());
            view.addProperty("build", NeoVersion.neoVersion());
            view.addProperty("matchNumber", matchNumber);
            final HostedMatch match = lobby.getHostedMatch();
            try {
                view.add("view", DedicatedSpectatorView.project(match == null ? null : match.getGameView()));
            } catch (final ConcurrentModificationException e) {
                return error(id, "WATCH_RETRY");
            }
            return success(id, view);
        }
    }

    private JsonObject start(final String id) {
        synchronized (lobby) {
            if (!startPrepared || lobby.isMatchActive()) {
                return error(id, "ALREADY_STARTED");
            }
            final String phase = config.format().limited() ? limitedPhase() : null;
            if ("GATHERING".equals(phase)) {
                return dealLimited(id);
            }
            if (phase != null && !"BUILDING".equals(phase)) {
                return error(id, "POOLS_NOT_READY");
            }
            for (int index = 0; index < config.players(); index++) {
                final LobbySlot slot = lobby.getSlot(index);
                if (slot.getType() != LobbySlotType.REMOTE || !server.isDedicatedSeatConnected(index)
                        || !slot.isReady() || slot.getDeck() == null) {
                    return error(id, "SEATS_NOT_READY");
                }
                if (!deckLegal(index, slot)) {
                    return error(id, "ILLEGAL_DECK");
                }
            }
            final int next = matchNumber + 1;
            try {
                config.format().prepareStart(lobby);
                final Runnable launch = lobby.startGame();
                if (launch == null) {
                    return error(id, "START_REFUSED");
                }
                NeoGuiBase.setOnMatchCreated(match -> {
                    match.setEndGameHook(() -> recordResult(match, next));
                    return match;
                });
                launch.run();
                matchNumber = next;
                startPrepared = false;
                return success(id, status());
            } catch (final RuntimeException | LinkageError e) {
                System.err.println("[room] Match could not start: " + e);
                if (lobby.isMatchActive()) {
                    closing = true;
                }
                return error(id, "START_FAILED");
            } finally {
                NeoGuiBase.setOnMatchCreated(null);
            }
        }
    }

    private JsonObject dealLimited(final String id) {
        for (int index = 0; index < config.players(); index++) {
            if (!server.isDedicatedSeatConnected(index) || !lobby.getSlot(index).isReady()) {
                return error(id, "SEATS_NOT_READY");
            }
        }
        try {
            final String failure = NeoNetEvent.start(lobby);
            if (failure != null) {
                resetLimitedLobby();
                return error(id, "EVENT_START_FAILED");
            }
            limitedRosterFixed = true;
            server.setDedicatedLocked(true);
            NeoLobby.clearDecksAndReady(lobby);
            server.updateLobbyState();
            return success(id, status());
        } catch (final RuntimeException | LinkageError e) {
            System.err.println("[room] Limited event could not start: " + e);
            resetLimitedLobby();
            return error(id, "EVENT_START_FAILED");
        }
    }

    private JsonObject resetEvent(final String id) {
        synchronized (lobby) {
            if (!config.format().limited() || lobby.isMatchActive()) {
                return error(id, "EVENT_RESET_UNAVAILABLE");
            }
            resetLimitedLobby();
            startPrepared = true;
            return success(id, status());
        }
    }

    private void resetLimitedLobby() {
        lobby.clearCurrentEvent();
        server.clearDedicatedEventPools();
        limitedRosterFixed = false;
        server.setDedicatedLocked(locked);
        NeoLobby.clearDecksAndReady(lobby);
        config.format().configure(lobby);
        server.updateLobbyState();
    }

    private JsonObject lock(final String id, final boolean value) {
        synchronized (lobby) {
            if (!value && limitedRosterFixed) {
                return error(id, "EVENT_ROSTER_FIXED");
            }
            server.setDedicatedLocked(value);
            locked = value;
            return success(id, status());
        }
    }

    private JsonObject changeAccess(final Request request, final boolean restore) {
        if (!MEMBER_IDENTIFIER.matcher(request.memberId()).matches()) {
            return error(request.id(), "INVALID_MEMBER");
        }
        synchronized (lobby) {
            if (restore) {
                server.restoreDedicatedMember(request.memberId());
            } else {
                try {
                    server.revokeDedicatedMember(request.memberId());
                } catch (final IllegalStateException e) {
                    return error(request.id(), "ACCESS_UPDATE_FAILED");
                }
                admission.revoke(request.memberId());
            }
            return success(request.id(), status());
        }
    }

    private JsonObject mute(final Request request, final boolean add) {
        if (!MEMBER_IDENTIFIER.matcher(request.memberId()).matches()) {
            return error(request.id(), "INVALID_MEMBER");
        }
        synchronized (lobby) {
            try {
                server.setDedicatedMemberMuted(request.memberId(), add);
                return success(request.id(), status());
            } catch (final IllegalStateException e) {
                return error(request.id(), "ACCESS_UPDATE_FAILED");
            }
        }
    }

    private JsonObject reservation(final Request request, final boolean reserve) {
        if (!MEMBER_IDENTIFIER.matcher(request.memberId()).matches()) {
            return error(request.id(), "INVALID_MEMBER");
        }
        synchronized (lobby) {
            if (reserve) {
                if (limitedRosterFixed) {
                    return error(request.id(), "RESERVATION_UNAVAILABLE");
                }
                final String refused = server.reserveDedicatedSeat(request.memberId());
                if (refused != null) {
                    return error(request.id(), refused);
                }
            } else {
                server.releaseDedicatedReservation(request.memberId());
            }
            return success(request.id(), status());
        }
    }

    private JsonObject rematch(final String id) {
        synchronized (lobby) {
            if (startPrepared || lobby.isMatchActive()) {
                return error(id, "REMATCH_UNAVAILABLE");
            }
            for (int index = 0; index < config.players(); index++) {
                lobby.getSlot(index).setIsReady(false);
            }
            startPrepared = true;
            server.updateLobbyState();
            return success(id, status());
        }
    }

    private JsonObject closeIdle(final String id) {
        synchronized (lobby) {
            if (!startPrepared || limitedRosterFixed || lobby.isMatchActive()
                    || !NeoLobby.activeSlots(lobby).isEmpty() || server.dedicatedReservationCount() > 0) {
                return error(id, "ROOM_NOT_IDLE");
            }
            server.setDedicatedLocked(true);
            closing = true;
            return success(id, new JsonObject());
        }
    }

    private void recordResult(final HostedMatch match, final int number) {
        final GameView game = match.getGameView();
        if (game == null || !game.isGameOver()) {
            return;
        }
        final JsonObject result = new JsonObject();
        result.addProperty("room", config.room());
        result.addProperty("generation", config.generation());
        result.addProperty("matchNumber", number);
        result.addProperty("format", config.format().mode().name());
        result.addProperty("endedAt", Instant.now().toString());
        result.addProperty("winner", game.getWinningPlayerName());
        result.addProperty("turns", game.getTurn());
        lastResult = result;
    }

    private void write(final JsonObject record) throws IOException {
        output.writeBytes(("ROOM " + record + "\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
        if (output.checkError()) {
            throw new IOException("Room control output closed.");
        }
    }

    private static JsonObject error(final String id, final String code) {
        final JsonObject response = response(id, false);
        response.addProperty("error", code);
        return response;
    }

    private static JsonObject success(final String id, final JsonObject result) {
        final JsonObject response = response(id, true);
        response.add("result", result);
        return response;
    }

    private static JsonObject response(final String id, final boolean ok) {
        final JsonObject response = new JsonObject();
        response.addProperty("id", id);
        response.addProperty("ok", ok);
        return response;
    }

    private static String string(final JsonObject object, final String key) {
        final JsonElement element = object.get(key);
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()
                ? element.getAsString() : "";
    }

    private static String readCommand(final BufferedReader input) throws IOException {
        final StringBuilder line = new StringBuilder();
        int value;
        while ((value = input.read()) != -1 && value != '\n') {
            if (line.length() >= MAX_COMMAND) {
                throw new IOException("Control record too long.");
            }
            line.append((char) value);
        }
        return value == -1 && line.isEmpty() ? null : line.toString();
    }

    private static boolean withinProfile(final String envName, final Path profile) {
        final String value = System.getenv(envName);
        return value != null && !value.isBlank() && Path.of(value).toAbsolutePath().normalize().startsWith(profile);
    }

    private static String required(final String[] args, final String key) {
        final String prefix = "--" + key + "=";
        for (final String arg : args) {
            if (arg.startsWith(prefix) && !arg.substring(prefix.length()).isBlank()) {
                return arg.substring(prefix.length());
            }
        }
        throw new IllegalArgumentException("Missing argument --" + key);
    }

    private static boolean flag(final String[] args, final String key) {
        final String prefix = "--" + key + "=";
        for (final String arg : args) {
            if (arg.startsWith(prefix)) {
                final String value = arg.substring(prefix.length());
                if (!"true".equals(value) && !"false".equals(value)) {
                    throw new IllegalArgumentException("Expected true or false for --" + key);
                }
                return Boolean.parseBoolean(value);
            }
        }
        return false;
    }

    private static SSLContext loadTls(final Path path) throws IOException, GeneralSecurityException {
        final String secret = System.getenv("NEO_ROOM_TLS_PASSWORD");
        if (secret == null || secret.isEmpty()) {
            throw new IllegalArgumentException("Set NEO_ROOM_TLS_PASSWORD for the PKCS12 key store.");
        }
        final char[] password = secret.toCharArray();
        try {
            final KeyStore keyStore = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(path)) {
                keyStore.load(input, password);
            }
            boolean hasCertificateKey = false;
            for (final String alias : Collections.list(keyStore.aliases())) {
                if (keyStore.isKeyEntry(alias) && keyStore.getCertificate(alias) != null) {
                    hasCertificateKey = true;
                    break;
                }
            }
            if (!hasCertificateKey) {
                throw new IllegalArgumentException("The PKCS12 key store requires a TLS certificate and private key.");
            }
            final KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(keyStore, password);
            final SSLContext context = SSLContext.getInstance("TLS");
            context.init(keyManagers.getKeyManagers(), null, null);
            return context;
        } finally {
            Arrays.fill(password, '\0');
        }
    }
}
