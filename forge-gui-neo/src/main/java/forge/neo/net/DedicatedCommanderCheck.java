package forge.neo.net;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.GameType;
import forge.gamemodes.match.LobbySlot;
import forge.gamemodes.match.LobbySlotType;
import forge.gamemodes.net.server.FServerManager;
import forge.gamemodes.net.server.ServerGameLobby;
import forge.interfaces.IUpdateable;
import forge.item.PaperCard;
import forge.localinstance.properties.ForgeNetPreferences.FNetPref;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.neo.match.NeoFormat;
import forge.neo.platform.NeoGuiBase;

/** Tests a Commander room with zero local players and separate client JVMs. */
public final class DedicatedCommanderCheck {
    private static final int READY_SECONDS = 90;
    private static final int GAME_SECONDS = 120;
    private static final String STOCK_DECK = "Adaptive Enchantment [C18] [2018]";

    private DedicatedCommanderCheck() {
    }

    /** Enforce isolation before NeoMain reads or writes the normal player profile. */
    public static void validateSandbox(final String[] args) {
        require(Arrays.asList(args).contains("--loopback-sandbox"),
                "Use --loopback-sandbox only with a loopback-only Forge listener or isolated network.");
        final Path profile = pathOption(args, "--profile");
        require(profile.equals(Path.of(System.getProperty("user.home")).toAbsolutePath().normalize()),
                "Set -Duser.home to the dedicated test profile.");
        if (File.separatorChar == '\\') {
            require(isInsideProfile(System.getenv("APPDATA"), profile)
                            && isInsideProfile(System.getenv("LOCALAPPDATA"), profile),
                    "Set APPDATA and LOCALAPPDATA inside the dedicated test profile.");
        }
        final Path assets = assetsDirectory();
        require(Files.isDirectory(assets.resolve("res"))
                        && !Files.exists(assets.resolve("forge.profile.properties"))
                        && System.getProperty("neo.dataDir") == null,
                "Use a staging assets directory with res/, no forge.profile.properties, and no neo.dataDir.");
    }

    public static void run(final String[] args) {
        final int port = Integer.parseInt(option(args, "--port", "36799"));
        final int players = Integer.parseInt(option(args, "--players", "2"));
        final String stockApp = option(args, "--stock-app", null);
        require(port > 0 && port <= 65_535, "Choose a valid TCP port.");
        require(players == 2 || players == 4, "Choose --players=2 or --players=4.");
        final List<Process> clients = new ArrayList<>();
        try {
            final Path logs = Files.createTempDirectory(pathOption(args, "--profile"), "commander-");
            System.out.println("[dedicatedcheck] Guest logs: " + logs);
            final Path stockJars = stockApp == null ? null : Path.of(stockApp).toRealPath();
            if (stockJars != null) {
                require(Files.isRegularFile(stockJars.resolve("neo.jar")), "Stock app directory is missing neo.jar.");
                System.out.println("[dedicatedcheck] Stock guest JAR directory: " + stockJars);
            }

            final FServerManager server = FServerManager.getInstance();
            final ServerGameLobby lobby = openLobby(server, players);
            final List<CountDownLatch> ready = watchReady(server, lobby);
            FModel.getPreferences().setPref(FPref.ENFORCE_DECK_LEGALITY, true);
            FModel.getNetPreferences().setPref(FNetPref.UPnP, "NEVER");
            NeoLobby.setFormat(lobby, NeoFormat.COMMANDER);
            NeoGuiBase.setGuiGameFactory(() -> {
                throw new IllegalStateException("All-remote room requested a local player interface.");
            });
            NeoLobby.markHosting();
            server.startServer(port);
            require(NeoLobby.isHosting(), "Server did not start on port " + port);

            for (int seat = 0; seat < players; seat++) {
                clients.add(startGuest(logs, port, seat, stockJars));
                awaitReady(ready.get(seat), clients.get(seat), seat);
            }
            for (int seat = 0; seat < players; seat++) {
                final LobbySlot slot = lobby.getSlot(seat);
                require(clients.get(seat).isAlive() && slot.getType() == LobbySlotType.REMOTE
                                && name(seat).equals(slot.getName()) && slot.isReady() && slot.getDeck() != null,
                        "Remote seat " + seat + " is not occupied and ready.");
                final String problem = GameType.Commander.getDeckFormat().getDeckConformanceProblem(slot.getDeck());
                require(problem == null, "Illegal Commander deck at seat " + seat + ": " + problem);
                System.out.println("[dedicatedcheck] Remote seat " + seat + " ready with a legal Commander deck");
            }
            require(lobby.findFirstUnreadySlot() == null, "At least one player is unready");

            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(GAME_SECONDS + 35L);
            final FutureTask<Void> start = new FutureTask<>(() -> {
                final Runnable launch = lobby.startGame();
                require(launch != null, "Server refused to start the Commander game");
                launch.run();
                return null;
            });
            final Thread starter = new Thread(start, "dedicated-commander-start");
            starter.setDaemon(true);
            starter.start();
            start.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);

            if (stockJars != null) {
                for (int seat = 0; seat < players; seat++) {
                    final Path log = guestLog(logs, seat);
                    requireStockMatchView(clients.get(seat), log, deadline);
                    System.out.println("[dedicatedcheck] Stock guest in seat " + seat + " opened the match");
                }
                System.out.println("PASS stock NeoForge: " + players + " remote seats ready and in the match");
                return;
            }

            for (int seat = 0; seat < players; seat++) {
                final Process client = clients.get(seat);
                final Path log = guestLog(logs, seat);
                require(client.waitFor(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS),
                        "Guest " + seat + " did not finish. See " + log);
                require(client.exitValue() == 0, "Guest " + seat + " exited with " + client.exitValue() + ". See " + log);
                checkResult(log, seat, players);
            }
            System.out.println("PASS dedicated Commander: " + players + " remote players completed a game");
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Dedicated Commander check interrupted", e);
        } catch (final Exception e) {
            throw new IllegalStateException("Dedicated Commander check failed", e);
        } finally {
            clients.stream().filter(Process::isAlive).forEach(Process::destroyForcibly);
            NeoLobby.stopHosting();
            NeoGuiBase.setGuiGameFactory(null);
        }
    }

    private static ServerGameLobby openLobby(final FServerManager server, final int players) {
        final ServerGameLobby lobby = new ServerGameLobby();
        // Forge's regular constructor reserves seat zero for a local host.
        final LobbySlot first = lobby.getSlot(0);
        first.setType(LobbySlotType.OPEN);
        first.setName(null);
        first.setIsReady(false);
        while (lobby.getNumberOfSlots() < players) {
            lobby.addSlot();
        }
        server.setLobby(lobby);
        return lobby;
    }

    private static List<CountDownLatch> watchReady(final FServerManager server, final ServerGameLobby lobby) {
        final List<CountDownLatch> seats = new ArrayList<>();
        for (int i = 0; i < lobby.getNumberOfSlots(); i++) {
            seats.add(new CountDownLatch(1));
        }
        lobby.setListener(new IUpdateable() {
            @Override
            public void update(final boolean fullUpdate) {
                server.updateLobbyState();
                for (int i = 0; i < seats.size(); i++) {
                    final LobbySlot slot = lobby.getSlot(i);
                    if (slot.getType() == LobbySlotType.REMOTE && slot.isReady() && slot.getDeck() != null) {
                        seats.get(i).countDown();
                    }
                }
            }

            @Override
            public void update(final int index, final LobbySlotType type) {
                // The full lobby broadcast follows via update(boolean).
            }
        });
        return seats;
    }

    private static void awaitReady(final CountDownLatch ready, final Process client, final int seat)
            throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(READY_SECONDS);
        while (!ready.await(200, TimeUnit.MILLISECONDS)) {
            require(client.isAlive(), "Guest " + seat + " exited before sending READY");
            require(System.nanoTime() < deadline, "Guest " + seat + " did not send READY");
        }
    }

    private static Process startGuest(final Path logs, final int port, final int seat, final Path stockJars)
            throws IOException {
        final Path home = Files.createDirectory(logs.resolve("guest-" + seat));
        final String launcher = File.separatorChar == '\\' ? "javaw.exe" : "java";
        final String java = Path.of(System.getProperty("java.home"), "bin", launcher).toString();
        final String classPath = stockJars == null ? System.getProperty("java.class.path")
                : stockJars + File.separator + "*";
        final String deckArg = stockJars == null ? "--commander-fixture-seat=" + seat : "--deck=" + STOCK_DECK;
        final ProcessBuilder guest = new ProcessBuilder(java, "-Xmx2g", "-Djava.awt.headless=true",
                "-Dfile.encoding=UTF-8", "-Duser.home=" + home,
                "-Dforge.assetsDir=" + assetsDirectory() + File.separator,
                "--add-opens", "java.base/java.util=ALL-UNNAMED",
                "--add-opens", "java.base/java.lang=ALL-UNNAMED",
                "-cp", classPath, "forge.neo.NeoMain", "lobbyguest",
                "--port=" + port, "--format=COMMANDER", "--name=" + name(seat),
                "--wait=" + GAME_SECONDS, deckArg);
        guest.environment().put("APPDATA", home.resolve("appdata").toString());
        guest.environment().put("LOCALAPPDATA", home.resolve("localappdata").toString());
        guest.environment().put("USERPROFILE", home.toString());
        return guest.redirectErrorStream(true).redirectOutput(guestLog(logs, seat).toFile()).start();
    }

    private static void requireStockMatchView(final Process client, final Path log, final long deadline)
            throws IOException, InterruptedException {
        while (System.nanoTime() < deadline && client.isAlive()) {
            try (Stream<String> lines = Files.lines(log)) {
                if (lines.anyMatch("[invitado] partida abierta"::equals)) {
                    return;
                }
            }
            Thread.sleep(200);
        }
        throw new IllegalStateException("Stock guest did not open the match. See " + log);
    }

    private static void checkResult(final Path log, final int seat, final int players) throws IOException {
        final String result;
        try (Stream<String> lines = Files.lines(log)) {
            result = lines.filter(line -> line.startsWith(LobbyGuest.RESULT_PREFIX))
                    .map(line -> line.substring(LobbyGuest.RESULT_PREFIX.length()))
                    .findFirst().orElseThrow(() -> new IllegalStateException("No result in " + log));
        }
        System.out.println("[dedicatedcheck] Seat " + seat + ": " + result);
        require(field(result, "ok").equals("true") && field(result, "fin").equals("true")
                        && field(result, "fixtureSeat").equals(Integer.toString(seat))
                        && field(result, "players").equals(Integer.toString(players))
                        && field(result, "miNombre").equals(name(seat))
                        && field(result, "conceded").equals(Boolean.toString(seat > 0))
                        && numberField(result, "turnos") >= 3 && numberField(result, "deltas") > 0
                        && numberField(result, "decisiones") > 0,
                "Incomplete game for guest " + seat + ". See " + log);
    }

    static Deck fixtureDeck(final int seat) {
        final var cards = FModel.getMagicDb().getCommonCards();
        final PaperCard commander = cards.getCard("Isamaru, Hound of Konda");
        final PaperCard land = cards.getCard("Plains");
        require(commander != null && land != null, "Commander fixture cards are missing.");
        final Deck deck = new Deck(name(seat));
        deck.getOrCreate(DeckSection.Commander).add(commander);
        deck.getMain().add(land, 99);
        return deck;
    }

    private static Path guestLog(final Path logs, final int seat) {
        return logs.resolve("guest-" + seat + ".log");
    }

    private static String name(final int seat) {
        return "Remote" + seat;
    }

    private static int numberField(final String result, final String key) {
        final String value = field(result, key);
        return value.isEmpty() ? -1 : Integer.parseInt(value);
    }

    private static String field(final String result, final String key) {
        final Matcher matcher = Pattern.compile("(?:^|\\s)" + key + "=(\\S+)").matcher(result);
        return matcher.find() ? matcher.group(1) : "";
    }

    private static boolean isInsideProfile(final String value, final Path profile) {
        return value != null && Path.of(value).toAbsolutePath().normalize().startsWith(profile);
    }

    private static Path assetsDirectory() {
        return Path.of(System.getProperty("forge.assetsDir", "../forge-gui/"))
                .toAbsolutePath().normalize();
    }

    private static Path pathOption(final String[] args, final String key) {
        final String value = option(args, key, null);
        require(value != null && !value.isBlank(), "Required option: " + key);
        return Path.of(value).toAbsolutePath().normalize();
    }

    private static String option(final String[] args, final String key, final String fallback) {
        for (final String arg : args) {
            if (arg.startsWith(key + "=")) {
                return arg.substring(key.length() + 1);
            }
        }
        return fallback;
    }

    private static void require(final boolean condition, final String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
