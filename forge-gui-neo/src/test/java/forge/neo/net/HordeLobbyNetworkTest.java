package forge.neo.net;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import forge.deck.Deck;
import forge.gamemodes.match.GameLobby;
import forge.gamemodes.match.LobbySlotType;
import forge.gamemodes.net.ChatMessage;
import forge.gamemodes.net.event.MessageEvent;
import forge.gamemodes.net.event.UpdateLobbyPlayerEvent;
import forge.gamemodes.net.server.FServerManager;
import forge.gamemodes.net.server.ServerGameLobby;
import forge.gui.GuiBase;
import forge.interfaces.ILobbyListener;
import forge.interfaces.IUpdateable;
import forge.localinstance.properties.ForgeNetPreferences;
import forge.model.FModel;
import forge.neo.NeoBoot;
import forge.neo.horde.HordeMode;
import forge.neo.horde.HordeController;
import forge.neo.match.NeoFormat;
import forge.neo.match.NeoMatchUI;
import forge.neo.platform.NeoGuiBase;

/** Real authenticated Forge transport in separate, headless JVMs; no desktop interaction. */
public final class HordeLobbyNetworkTest {
    private static final int PORT = 36819;
    private static final String COMMAND = "[horde-test:";
    private HordeLobbyNetworkTest() { }

    public static void main(final String[] args) throws Exception {
        int result = 1;
        try {
            GuiBase.setInterface(new NeoGuiBase());
            NeoBoot.loadEngine(null);
            if (args.length > 0) { guest(args[0]); } else { host(); }
            result = 0;
        } catch (final Throwable failure) {
            failure.printStackTrace();
        } finally { System.exit(result); }
    }

    private static void host() throws Exception {
        FModel.getNetPreferences().setPref(ForgeNetPreferences.FNetPref.UPnP, "NEVER");
        FModel.getNetPreferences().setPref(ForgeNetPreferences.FNetPref.NET_PORT, "" + PORT);
        final ServerGameLobby lobby = NeoLobby.host(() -> new NeoMatchUI(NeoMatchUI.Mode.AUTO_PLAY, false));
        final FServerManager server = FServerManager.getInstance();
        final java.util.Set<String> sawTokens = java.util.concurrent.ConcurrentHashMap.newKeySet();
        lobby.setListener(new IUpdateable() {
            @Override public void update(final boolean full) { HordeLobby.sync(lobby); server.updateLobbyState(); }
            @Override public void update(final int index, final LobbySlotType type) { update(false); }
        });
        server.setLobbyListener(new ILobbyListener() {
            @Override public void update(final GameLobby.GameLobbyData data, final int index) { }
            @Override public void message(final String source, final String text, final ChatMessage.MessageType type) {
                HordeLobby.receive(lobby, source, text);
                if ("[horde-test-seen:token]".equals(text)) { sawTokens.add(source); }
            }
            @Override public void close() { }
            @Override public forge.gamemodes.net.client.ClientGameLobby getLobby() { return null; }
        });
        final List<Process> guests = new ArrayList<>();
        try {
            NeoLobby.setFormat(lobby, NeoFormat.COMMANDER);
            final var defaultDeck = new HordeMode.Setup(HordeMode.Health.DECK, 150);
            final var longDeck = new HordeMode.Setup(HordeMode.Health.DECK, 200);
            final var lifeSetup = new HordeMode.Setup(HordeMode.Health.LIFE, 100);
            HordeLobby.configure(lobby, defaultDeck);
            check("locked four seats", lobby.getNumberOfSlots() == 4 && lobby.getSlot(3).getType() == LobbySlotType.AI);
            check("open survivors cannot launch", HordeLobby.launchProblem(lobby) != null);
            final Deck deck = legalDeck();
            lobby.getSlot(0).setDeck(deck);
            lobby.getSlot(0).setIsReady(true);
            for (int i = 1; i <= 2; i++) { guests.add(spawn("Survivor" + i)); }
            await(() -> lobby.getSlot(1).getDeck() != null && lobby.getSlot(2).getDeck() != null, 120);
            check("three survivors plus locked Horde", lobby.getSlot(1).getType() == LobbySlotType.REMOTE
                    && lobby.getSlot(2).getType() == LobbySlotType.REMOTE && defaultDeck.equals(HordeLobby.setup(lobby)));
            check("missing capabilities reject launch", HordeLobby.launchProblem(lobby) != null);
            boolean startRejected = false;
            try {
                new NetHostedMatch().startMatch(forge.game.GameType.Constructed,
                        java.util.Set.of(forge.game.GameType.Commander), List.of(), java.util.Map.of());
            } catch (final IllegalStateException expected) { startRejected = true; }
            check("engine launch seam rejects missing capabilities", startRejected);
            final String old = HordeLobby.acknowledgement(lobby);
            HordeLobby.receive(lobby, "forged name", old);
            check("unbound author cannot acknowledge", HordeLobby.launchProblem(lobby) != null);
            lobby.applyVariant(forge.game.GameType.TwoHeadedGiant);
            check("shared-turn variant cannot launch Horde", HordeLobby.launchProblem(lobby) != null);
            lobby.removeVariant(forge.game.GameType.TwoHeadedGiant);
            for (int i = 0; i < 4; i++) { lobby.getSlot(i).setTeam(i == 3 ? 1 : 0); }
            command(server, "ack");
            await(() -> HordeLobby.launchProblem(lobby) == null, 20);
            HordeLobby.prepareStart(lobby);
            check("Commander scaffold stays legal", NeoFormat.COMMANDER.getGameType().getDeckFormat()
                    .getDeckConformanceProblem(lobby.getSlot(3).getDeck()) == null);
            check("scaffold is copied", lobby.getSlot(3).getDeck() != deck);
            check("same config supports rematch", HordeLobby.launchProblem(lobby) == null);
            final String sizeAck = HordeLobby.acknowledgement(lobby);
            final String profile = lobby.getSlot(3).getAiProfile();
            lobby.getSlot(3).setAiProfile(profile.substring(0, profile.lastIndexOf(':') + 1) + "zombie-horde-1");
            check("older Horde rules cannot be acknowledged", HordeLobby.enabled(lobby)
                    && HordeLobby.acknowledgement(lobby) == null && HordeLobby.launchProblem(lobby) != null);
            lobby.getSlot(3).setAiProfile(profile);
            HordeLobby.configure(lobby, longDeck);
            check("size-only change invalidates earlier acknowledgements", longDeck.equals(HordeLobby.setup(lobby))
                    && !sizeAck.equals(HordeLobby.acknowledgement(lobby)) && HordeLobby.launchProblem(lobby) != null);
            command(server, "ack");
            await(() -> HordeLobby.launchProblem(lobby) == null, 20);
            HordeLobby.configure(lobby, lifeSetup);
            check("health change invalidates ACK", HordeLobby.launchProblem(lobby) != null);
            command(server, "stale");
            Thread.sleep(250);
            check("stale ACK rejected", HordeLobby.launchProblem(lobby) != null);
            check("LIFE and 100 cards replicated to host", lifeSetup.equals(HordeLobby.setup(lobby)));
            command(server, "ack");
            await(() -> HordeLobby.launchProblem(lobby) == null, 20);
            check("new health config acknowledged", HordeLobby.launchProblem(lobby) == null);
            final ServerGameLobby oldLobby = new ServerGameLobby();
            HordeLobby.clear(oldLobby);
            NeoLobby.stopHosting(oldLobby);
            check("old lobby cleanup preserves newer host", NeoLobby.isHosting() && HordeLobby.launchProblem(lobby) == null);
            lobby.getSlot(3).setType(LobbySlotType.OPEN);
            check("missing locked seat fails closed", HordeLobby.launchProblem(lobby) != null);
            boolean preparationRejected = false;
            try { HordeLobby.prepareStart(lobby); }
            catch (final IllegalStateException expected) { preparationRejected = true; }
            check("preparation rejects tampered locked seat", preparationRejected);
            lobby.getSlot(3).setType(LobbySlotType.AI);
            HordeLobby.prepareStart(lobby);
            for (int i = 0; i < 3; i++) { lobby.getSlot(i).setIsReady(true); }
            final AtomicReference<forge.game.Game> live = new AtomicReference<>();
            final AtomicReference<forge.game.Game> finishRound = new AtomicReference<>();
            final java.util.concurrent.atomic.AtomicInteger firstPlayer = new java.util.concurrent.atomic.AtomicInteger(-1);
            final java.util.concurrent.atomic.AtomicInteger openingWaves = new java.util.concurrent.atomic.AtomicInteger(-1);
            final java.util.concurrent.atomic.AtomicInteger openingLibrary = new java.util.concurrent.atomic.AtomicInteger(-1);
            final java.util.concurrent.atomic.AtomicInteger firstDie = new java.util.concurrent.atomic.AtomicInteger(-1);
            NeoGuiBase.setOnMatchCreated(match -> {
                match.setStartGameHook(() -> {
                    forge.neo.match.SafeAi.hook(match, null).run();
                    final forge.game.Game game = match.getGame();
                    live.set(game);
                    final var horde = game.getPlayers().get(3);
                    openingWaves.set(((HordeController) horde.getController()).rules().waves());
                    openingLibrary.set(horde.getView().getZoneSize(forge.game.zone.ZoneType.Library));
                    game.subscribeToEvents(new Object() {
                        @com.google.common.eventbus.Subscribe public void phase(final forge.game.event.GameEventTurnPhase event) {
                            firstPlayer.compareAndSet(-1, event.playerTurn().getId());
                        }
                        @com.google.common.eventbus.Subscribe public void dice(final forge.game.event.GameEventRollDice event) {
                            firstDie.compareAndSet(-1, event.sides());
                        }
                        @com.google.common.eventbus.Subscribe public void priority(final forge.game.event.GameEventPlayerPriority event) {
                            // The fixture thread requests the end and the match thread performs it.
                            if (finishRound.compareAndSet(game, null)) { horde.concede(); }
                        }
                    });
                });
                return match;
            });
            final Runnable start = lobby.startGame();
            check("Commander GameLobby.startGame validates and launches", start != null);
            FModel.getPreferences().setPref(forge.localinstance.properties.ForgePreferences.FPref.UI_RECORD_REPLAYS, true);
            start.run();
            check("Horde network match disables unsupported recording", !FModel.getPreferences()
                    .getPrefBoolean(forge.localinstance.properties.ForgePreferences.FPref.UI_RECORD_REPLAYS));
            await(() -> live.get() != null && firstPlayer.get() >= 0, 30);
            final forge.game.Game game = live.get();
            check("engine has four seats", game.getPlayers().size() == 4);
            final forge.game.player.Player horde = game.getPlayers().get(3);
            check("custom controller installed before play", horde.getController() instanceof HordeController);
            check("three allied survivors oppose Horde", !game.getPlayers().get(0).isOpponentOf(game.getPlayers().get(1))
                    && game.getPlayers().get(0).isOpponentOf(horde));
            check("first survivor starts", firstPlayer.get() == game.getPlayers().get(0).getId());
            check("Horde has no opening hand", horde.getCardsIn(forge.game.zone.ZoneType.Hand).isEmpty());
            check("LIFE configuration starts at 200", horde.getLife() == 200);
            check("LIFE game uses 100 cards", openingLibrary.get() == 100);
            final HordeController controller = (HordeController) horde.getController();
            await(() -> controller.rules().waves() > 0 && controller.rules().entriesPlayed() > 0, 90);
            check("real turns reach first D4 wave after preparation", controller.rules().isActive() && firstDie.get() == 4);
            await(() -> sawTokens.contains("Survivor1") && sawTokens.contains("Survivor2"), 30);
            check("both remote clients receive live Horde token CardViews", sawTokens.size() == 2);
            finishRound.set(game);
            await(() -> !lobby.isMatchActive() && lobby.getHostedMatch() == null, 30);
            check("first match closes through normal lobby callback", true);
            check("same authenticated guests remain connected", lobby.getSlot(1).getType() == LobbySlotType.REMOTE
                    && lobby.getSlot(2).getType() == LobbySlotType.REMOTE);
            HordeLobby.configure(lobby, longDeck);
            check("rematch health revision requires fresh acknowledgement", HordeLobby.launchProblem(lobby) != null);
            command(server, "ack");
            await(() -> HordeLobby.launchProblem(lobby) == null, 20);
            HordeLobby.prepareStart(lobby);
            for (int i = 0; i < 3; i++) { lobby.getSlot(i).setIsReady(true); }
            sawTokens.clear();
            firstPlayer.set(-1);
            openingWaves.set(-1);
            openingLibrary.set(-1);
            firstDie.set(-1);
            live.set(null);
            final Runnable rematch = lobby.startGame();
            check("same lobby validates second Commander game", rematch != null);
            rematch.run();
            await(() -> live.get() != null && firstPlayer.get() >= 0, 30);
            final forge.game.Game second = live.get();
            final forge.game.player.Player secondHorde = second.getPlayers().get(3);
            final HordeController secondController = (HordeController) secondHorde.getController();
            check("rematch creates fresh Horde controller and zero wave state", second != game && secondController != controller
                    && openingWaves.get() == 0);
            check("rematch starts first survivor with empty Horde hand", firstPlayer.get() == second.getPlayers().get(0).getId()
                    && secondHorde.getCardsIn(forge.game.zone.ZoneType.Hand).isEmpty());
            await(() -> secondController.rules().waves() > 0 && secondController.rules().entriesPlayed() > 0, 90);
            check("rematch uses selected 200 cards and restarts at D4", openingLibrary.get() == 200 && firstDie.get() == 4);
            await(() -> sawTokens.contains("Survivor1") && sawTokens.contains("Survivor2"), 30);
            check("both retained guests receive rematch Horde tokens", sawTokens.size() == 2);
            finishRound.set(second);
            await(() -> !lobby.isMatchActive() && lobby.getHostedMatch() == null, 30);
            System.out.println("PASS HordeLobbyNetworkTest: authenticated two-process guests, stale ACK, LIFE and DECK, two real Commander games, fresh D4 openings, token and deck health deltas");
        } finally {
            command(server, "stop");
            for (final Process guest : guests) {
                if (!guest.waitFor(10, TimeUnit.SECONDS)) { guest.destroyForcibly(); }
                check("guest exited cleanly", guest.waitFor(10, TimeUnit.SECONDS) && guest.exitValue() == 0);
            }
            NeoLobby.stopHosting();
            NeoGuiBase.setOnMatchCreated(null);
        }
    }

    private static Process spawn(final String name) throws Exception {
        final Path profile = Path.of("net-profile-" + name).toAbsolutePath();
        final ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(),
                "-Xmx1g", "--add-opens=java.base/java.util=ALL-UNNAMED", "-Djava.awt.headless=true", "-Duser.home=" + profile,
                "-Dforge.assetsDir=" + System.getProperty("forge.assetsDir"), "-cp", System.getProperty("java.class.path"),
                HordeLobbyNetworkTest.class.getName(), name);
        builder.redirectErrorStream(true).redirectOutput(Path.of("horde-" + name + ".log").toFile());
        return builder.start();
    }

    private static void guest(final String name) throws Exception {
        final AtomicReference<NeoLobby.Guest> connection = new AtomicReference<>();
        final AtomicReference<String> lastAck = new AtomicReference<>();
        final AtomicReference<String> staleAck = new AtomicReference<>();
        final java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean sentDeck = new java.util.concurrent.atomic.AtomicBoolean();
        final Deck deck = legalDeck();
        final java.util.concurrent.atomic.AtomicBoolean tokenReported = new java.util.concurrent.atomic.AtomicBoolean();
        final NeoMatchUI ui = new NeoMatchUI(NeoMatchUI.Mode.AUTO_PLAY, false) {
            @Override public void openView(final forge.trackable.TrackableCollection<forge.game.player.PlayerView> players) {
                tokenReported.set(false);
                super.openView(players);
            }
            @Override public void applyDelta(final forge.gamemodes.net.DeltaPacket packet) {
                super.applyDelta(packet);
                if (getGameView() == null || connection.get() == null || tokenReported.get()) { return; }
                for (final forge.game.player.PlayerView player : getGameView().getPlayers()) {
                    if (!"Zombie Horde".equals(player.getName())) { continue; }
                    for (final forge.game.card.CardView card : player.getCards(forge.game.zone.ZoneType.Battlefield)) {
                        final var setup = HordeLobby.setup(connection.get().getLobby());
                        final int count = player.getZoneSize(forge.game.zone.ZoneType.Library);
                        final boolean synchronizedHealth = setup != null && count > 0 && count < setup.deckSize()
                                && HordeMode.usesDeckHealth(player) == (setup.health() == HordeMode.Health.DECK);
                        if (card.isToken() && synchronizedHealth && tokenReported.compareAndSet(false, true)) {
                            connection.get().getClient().send(new MessageEvent("[horde-test-seen:token]"));
                        }
                    }
                }
            }
        };
        final NeoLobby.Guest guest = NeoLobby.join("127.0.0.1", PORT, name,
                ui, state -> {
                    final NeoLobby.Guest c = connection.get();
                    if (c != null && sentDeck.compareAndSet(false, true)) {
                        for (final UpdateLobbyPlayerEvent event : NeoLobby.deckEvents(deck)) { c.send(event); }
                        c.send(UpdateLobbyPlayerEvent.isReadyUpdate(true));
                    }
                    final String ack = HordeLobby.acknowledgement(state);
                    if (ack != null) {
                        staleAck.compareAndSet(null, ack);
                        lastAck.set(ack);
                    }
                }, message -> {
                    final NeoLobby.Guest c = connection.get();
                    if (c == null) { return; }
                    final String text = message.getMessage();
                    if ((COMMAND + "stop]").equals(text)) { stop.set(true); }
                    if ((COMMAND + "ack]").equals(text) && lastAck.get() != null) {
                        // Deliberately forged packet source: server must replace it with the authenticated username.
                        c.getClient().send(new MessageEvent("forged name", lastAck.get()));
                    }
                    if ((COMMAND + "stale]").equals(text) && staleAck.get() != null) {
                        c.getClient().send(new MessageEvent("forged name", staleAck.get()));
                    }
                }, () -> stop.set(true));
        connection.set(guest);
        // Login can complete before join returns; force a state delivery after publishing the connection.
        guest.send(UpdateLobbyPlayerEvent.isReadyUpdate(false));
        await(stop::get, 300);
        guest.close();
    }

    static Deck legalDeck() {
        final Deck deck = new Deck("Headless Commander fixture");
        deck.getOrCreate(forge.deck.DeckSection.Main).add(FModel.getMagicDb().getCommonCards().getCard("Plains"), 99);
        deck.getOrCreate(forge.deck.DeckSection.Commander).add(FModel.getMagicDb().getCommonCards().getCard("Isamaru, Hound of Konda"), 1);
        check("Commander fixture is legal", NeoFormat.COMMANDER.getGameType().getDeckFormat().getDeckConformanceProblem(deck) == null);
        return deck;
    }
    private static void command(final FServerManager server, final String command) {
        server.broadcast(new MessageEvent(COMMAND + command + "]"));
    }
    static void await(final BooleanSupplier condition, final int seconds) throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) { Thread.sleep(25); }
        check("condition within " + seconds + " seconds", condition.getAsBoolean());
    }
    static void check(final String claim, final boolean value) {
        if (!value) { throw new AssertionError(claim); }
        System.out.println("PASS " + claim);
    }
}
