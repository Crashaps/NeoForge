package forge.neo.net;

import static forge.neo.net.HordeLobbyNetworkTest.await;
import static forge.neo.net.HordeLobbyNetworkTest.check;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.google.common.eventbus.Subscribe;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.event.GameEventCardChangeZone;
import forge.game.event.GameEventPlayerPriority;
import forge.game.event.GameEventSpellAbilityCast;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.GameLobby;
import forge.gamemodes.match.LobbySlotType;
import forge.gamemodes.net.ChatMessage;
import forge.gamemodes.net.DeltaPacket;
import forge.gamemodes.net.client.ClientGameLobby;
import forge.gamemodes.net.client.FGameClient;
import forge.gamemodes.net.event.MessageEvent;
import forge.gamemodes.net.event.UpdateLobbyPlayerEvent;
import forge.gamemodes.net.server.FServerManager;
import forge.gui.GuiBase;
import forge.interfaces.ILobbyListener;
import forge.interfaces.IUpdateable;
import forge.localinstance.properties.ForgeNetPreferences;
import forge.model.FModel;
import forge.neo.NeoBoot;
import forge.neo.horde.EldraziBalance;
import forge.neo.horde.HordeMode;
import forge.neo.match.NeoFormat;
import forge.neo.match.NeoMatchUI;
import forge.neo.match.SafeAi;
import forge.neo.platform.NeoGuiBase;

/** Drives the real host and two private-lobby clients. Only the shuffled opening is scripted. */
public final class EldraziLobbyNetworkTest {
    private static final int PORT = 36821;
    private static final String PREFIX = "[eldrazi-test:";
    private static final boolean CHECK_RECONNECT = Boolean.getBoolean("neo.test.eldraziReconnect");
    private static final String TARGET = "Grizzly Bears";
    private static final Set<String> REWARDS = Set.of("Swords to Plowshares", "Unsummon", "Lightning Bolt",
            "Giant Growth", "Pacifism", "Go for the Throat");

    private EldraziLobbyNetworkTest() { }

    public static void main(final String[] args) {
        int result = 1;
        try {
            GuiBase.setInterface(new NeoGuiBase());
            NeoBoot.loadEngine(null);
            if (args.length == 0) { host(); } else { guest(args[0]); }
            result = 0;
        } catch (final Throwable failure) {
            failure.printStackTrace();
        } finally {
            System.exit(result);
        }
    }

    private static void host() throws Exception {
        FModel.getNetPreferences().setPref(ForgeNetPreferences.FNetPref.UPnP, "NEVER");
        FModel.getNetPreferences().setPref(ForgeNetPreferences.FNetPref.NET_PORT, Integer.toString(PORT));
        final var lobby = NeoLobby.host(() -> new NeoMatchUI(NeoMatchUI.Mode.AUTO_PLAY, false));
        final var server = FServerManager.getInstance();
        final Map<String, Integer> drafted = new ConcurrentHashMap<>();
        final Map<String, String> offers = new ConcurrentHashMap<>();
        final Map<Integer, String> castBy = new ConcurrentHashMap<>();
        final Set<String> statuses = ConcurrentHashMap.newKeySet();
        final Set<String> noOtherGrants = ConcurrentHashMap.newKeySet();
        final Set<String> cancellations = ConcurrentHashMap.newKeySet();
        final Set<String> reconnects = ConcurrentHashMap.newKeySet();
        final AtomicReference<Game> live = new AtomicReference<>();
        final AtomicInteger boss = new AtomicInteger(-1);
        final AtomicInteger bossCast = new AtomicInteger(-1);
        final AtomicBoolean removedBoss = new AtomicBoolean();
        final AtomicBoolean finishRound = new AtomicBoolean();
        final AtomicInteger starts = new AtomicInteger();
        final AtomicReference<HordeMode.EldraziStatus> rematchStatus = new AtomicReference<>();
        final AtomicInteger rematchLibrary = new AtomicInteger();
        final AtomicInteger initialLibrary = new AtomicInteger();
        final List<Process> guests = new ArrayList<>();
        lobby.setListener(new IUpdateable() {
            @Override public void update(final boolean full) { HordeLobby.sync(lobby); server.updateLobbyState(); }
            @Override public void update(final int index, final LobbySlotType type) { update(false); }
        });
        server.setLobbyListener(new ILobbyListener() {
            @Override public void update(final GameLobby.GameLobbyData data, final int index) { }
            @Override public void message(final String source, final String text, final ChatMessage.MessageType type) {
                HordeLobby.receive(lobby, source, text);
                if (text == null || !text.startsWith(PREFIX) || !text.endsWith("]")) { return; }
                final String report = text.substring(PREFIX.length(), text.length() - 1);
                if (report.startsWith("draft=")) {
                    final String[] values = report.substring("draft=".length()).split(";", 2);
                    drafted.put(source, Integer.parseInt(values[0]));
                    offers.put(source, values[1]);
                }
                if ("public-status".equals(report)) { statuses.add(source); }
                if ("private-grant".equals(report)) { noOtherGrants.add(source); }
                if ("cancelled".equals(report)) { cancellations.add(source); }
                if ("reconnected".equals(report)) { reconnects.add(source); }
            }
            @Override public void close() { }
            @Override public ClientGameLobby getLobby() { return null; }
        });
        try {
            NeoLobby.setFormat(lobby, NeoFormat.COMMANDER);
            final var setup = HordeMode.Setup.eldrazi();
            HordeLobby.configure(lobby, setup);
            lobby.getSlot(0).setDeck(HordeLobbyNetworkTest.legalDeck());
            for (final String name : List.of("EldraziGuest1", "EldraziGuest2")) {
                guests.add(spawn(name));
            }
            await(() -> lobby.getSlot(1).getDeck() != null && lobby.getSlot(2).getDeck() != null, 120);
            check("Eldrazi selection leaves three survivor seats and a locked AI", setup.equals(HordeLobby.setup(lobby))
                    && lobby.getNumberOfSlots() == 4 && lobby.getSlot(3).getType() == LobbySlotType.AI);
            check("Eldrazi lobby rejects launch before guest acknowledgement", HordeLobby.launchProblem(lobby) != null);
            final String profile = lobby.getSlot(3).getAiProfile();
            lobby.getSlot(3).setAiProfile(profile.substring(0, profile.lastIndexOf(':') + 1) + "older-eldrazi-rules");
            check("Outdated Eldrazi rules are not acknowledged", HordeLobby.acknowledgement(lobby) == null);
            lobby.getSlot(3).setAiProfile(profile);
            server.broadcast(new MessageEvent(PREFIX + "ack]"));
            await(() -> HordeLobby.launchProblem(lobby) == null, 20);
            HordeLobby.prepareStart(lobby);
            for (int i = 0; i < 3; i++) { lobby.getSlot(i).setIsReady(true); }
            NeoGuiBase.setOnMatchCreated(match -> {
                match.setStartGameHook(() -> {
                    SafeAi.hook(match, null).run();
                    final Game game = match.getGame();
                    final Player horde = game.getPlayers().get(3);
                    if (starts.incrementAndGet() > 1) {
                        rematchLibrary.set(horde.getCardsIn(ZoneType.Library).size());
                        game.subscribeToEvents(new Object() {
                            @Subscribe public void priority(final GameEventPlayerPriority event) {
                                final var status = HordeMode.eldraziStatus(horde.getView());
                                if (status != null && status.breachRemaining() != 0) {
                                    rematchStatus.compareAndSet(null, status);
                                    horde.concede();
                                }
                            }
                        });
                        return;
                    }
                    final List<Card> library = new ArrayList<>(horde.getCardsIn(ZoneType.Library));
                    initialLibrary.set(library.size());
                    final Card breach = library.stream().filter(c -> c.getName().equals("Eldrazi Breach"))
                            .findFirst().orElseThrow();
                    library.remove(breach);
                    library.add(0, breach);
                    horde.getZone(ZoneType.Library).setCards(library);
                    // Persistent legal targets for independent later-turn casts.
                    for (final Player p : game.getPlayers()) {
                        if (p == horde) { continue; }
                        for (int i = 0; i < 3; i++) {
                            final Card bear = Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard(TARGET), p);
                            game.getAction().moveToPlay(bear, null, AbilityKey.newMap());
                        }
                    }
                    game.subscribeToEvents(new Object() {
                        @Subscribe public void cast(final GameEventSpellAbilityCast event) {
                            final var item = event.si();
                            if (!event.sa().isSpell()) { return; }
                            final int id = item.getSourceCard().getId();
                            final String name = item.getActivatingPlayer().getName();
                            castBy.put(id, name);
                            if (name.equals("Eldrazi Horde")) { bossCast.compareAndSet(-1, id); }
                        }
                        @Subscribe public void moved(final GameEventCardChangeZone event) {
                            if (event.card().getId() == bossCast.get() && event.to() != null
                                    && event.to().zoneType() == ZoneType.Battlefield) {
                                boss.compareAndSet(-1, event.card().getId());
                            }
                        }
                        @Subscribe public void priority(final GameEventPlayerPriority event) {
                            if (finishRound.get()) {
                                horde.concede();
                                return;
                            }
                            if (boss.get() < 0 || !game.getStack().isEmpty() || !removedBoss.compareAndSet(false, true)) { return; }
                            final Card marked = game.findById(boss.get());
                            if (marked == null || !marked.isInPlay()) {
                                throw new AssertionError("Breach boss must be a real card before it is removed");
                            }
                            game.getAction().moveTo(horde.getZone(ZoneType.Exile), marked, null);
                        }
                    });
                    live.set(game);
                });
                return match;
            });
            final Runnable start = lobby.startGame();
            check("Eldrazi Commander match passed normal lobby validation", start != null);
            start.run();
            await(() -> live.get() != null && boss.get() >= 0, 120);
            check("Eldrazi game has the intended 60-card main deck", initialLibrary.get() == 60);
            check("Breach puts a genuine boss spell on the stack before it enters", bossCast.get() == boss.get());
            await(() -> drafted.size() == 2 && noOtherGrants.size() == 2 && cancellations.size() == 2
                    && drafted.entrySet().stream().allMatch(pick -> pick.getKey().equals(castBy.get(pick.getValue()))), 100);
            check("Both guests saw the same public three-card offer and received distinct rewards",
                    Set.copyOf(drafted.values()).size() == 2 && Set.copyOf(offers.values()).size() == 1
                            && offers.values().iterator().next().split(",").length == 3);
            check("Only each assigned guest received a playable exile grant", noOtherGrants.size() == 2);
            check("Both remote clients cancelled and subsequently cast their own Balance reward", cancellations.size() == 2);
            if (CHECK_RECONNECT) {
                check("A disconnected guest recovered the same lone reward and public counts before casting",
                        reconnects.equals(Set.of("EldraziGuest1")));
            }
            await(() -> statuses.size() == 2, 20);
            check("Both guests received public Breach and Balance counts", statuses.size() == 2);
            finishRound.set(true);
            await(() -> !lobby.isMatchActive() && lobby.getHostedMatch() == null, 30);
            check("Both authenticated guests stay in their private lobby", lobby.getSlot(1).getType() == LobbySlotType.REMOTE
                    && lobby.getSlot(2).getType() == LobbySlotType.REMOTE);
            HordeLobby.prepareStart(lobby);
            for (int i = 0; i < 3; i++) { lobby.getSlot(i).setIsReady(true); }
            final Runnable rematch = lobby.startGame();
            check("The same private lobby can start an Eldrazi rematch", rematch != null);
            rematch.run();
            await(() -> rematchStatus.get() != null && !lobby.isMatchActive() && lobby.getHostedMatch() == null, 90);
            final var fresh = rematchStatus.get();
            check("Eldrazi rematch rebuilds main, Breach and Balance piles", rematchLibrary.get() == 60
                    && fresh.breaches() == 0 && fresh.breachRemaining() == 3 && fresh.balanceRemaining() == 12);
            System.out.println("PASS real private Eldrazi match and delayed Balance casts through two remote controllers");
        } finally {
            server.broadcast(new MessageEvent(PREFIX + "stop]"));
            for (final Process guest : guests) {
                if (!guest.waitFor(10, TimeUnit.SECONDS)) { guest.destroyForcibly(); }
                check("Guest exited cleanly", guest.waitFor(10, TimeUnit.SECONDS) && guest.exitValue() == 0);
            }
            NeoGuiBase.setOnMatchCreated(null);
            NeoLobby.stopHosting();
        }
    }

    private static Process spawn(final String name) throws Exception {
        final Path profile = Path.of("eldrazi-profile-" + name).toAbsolutePath();
        final ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(),
                "-Xmx1g", "--add-opens=java.base/java.util=ALL-UNNAMED", "-Djava.awt.headless=true",
                "-Dneo.test.eldraziReconnect=" + CHECK_RECONNECT,
                "-Duser.home=" + profile, "-Dforge.assetsDir=" + System.getProperty("forge.assetsDir"),
                "-cp", System.getProperty("java.class.path"), EldraziLobbyNetworkTest.class.getName(), name);
        builder.redirectErrorStream(true).redirectOutput(Path.of(name + ".log").toFile());
        return builder.start();
    }

    private static void guest(final String name) throws Exception {
        final AtomicReference<NeoLobby.Guest> connection = new AtomicReference<>();
        final AtomicReference<String> latestAck = new AtomicReference<>();
        final AtomicBoolean sentDeck = new AtomicBoolean();
        final AtomicBoolean stop = new AtomicBoolean();
        final Deck deck = HordeLobbyNetworkTest.legalDeck();
        final GuestPilot ui = new GuestPilot(connection, CHECK_RECONNECT && "EldraziGuest1".equals(name));
        final NeoLobby.Guest guest = NeoLobby.join("127.0.0.1", PORT, name, ui, state -> {
            final NeoLobby.Guest active = connection.get();
            if (active != null && sentDeck.compareAndSet(false, true)) {
                for (final UpdateLobbyPlayerEvent event : NeoLobby.deckEvents(deck)) { active.send(event); }
                active.send(UpdateLobbyPlayerEvent.isReadyUpdate(true));
            }
            latestAck.set(HordeLobby.acknowledgement(state));
        }, message -> {
            final NeoLobby.Guest active = connection.get();
            if (active == null) { return; }
            if ((PREFIX + "stop]").equals(message.getMessage())) { stop.set(true); }
            if ((PREFIX + "ack]").equals(message.getMessage()) && latestAck.get() != null) {
                active.getClient().send(new MessageEvent(latestAck.get()));
            }
        }, () -> stop.set(true));
        connection.set(guest);
        guest.send(UpdateLobbyPlayerEvent.isReadyUpdate(false));
        await(stop::get, 300);
        guest.close();
    }

    private static final class GuestPilot extends NeoMatchUI {
        private final AtomicReference<NeoLobby.Guest> connection;
        private final AtomicInteger castStep = new AtomicInteger();
        private final boolean reconnect;
        private final AtomicBoolean disconnectStarted = new AtomicBoolean();
        private volatile int picked = -1;
        private volatile int draftTurn;
        private volatile boolean sawDisconnect;
        private volatile boolean resumed;
        private HordeMode.EldraziStatus beforeDisconnect;
        private boolean reportedStatus;

        GuestPilot(final AtomicReference<NeoLobby.Guest> connection, final boolean reconnect) {
            super(Mode.AUTO_PLAY, false);
            this.connection = connection;
            this.reconnect = reconnect;
        }

        private void report(final String message) {
            connection.get().getClient().send(new MessageEvent(PREFIX + message + "]"));
        }

        @Override public void onReconnectStateChanged(final FGameClient.ReconnectState state,
                final int attemptIndex, final int nextDelaySeconds) {
            super.onReconnectStateChanged(state, attemptIndex, nextDelaySeconds);
            if (state == FGameClient.ReconnectState.RECONNECTING) { sawDisconnect = true; }
            if (sawDisconnect && state == FGameClient.ReconnectState.CONNECTED) { resumed = true; }
        }

        private HordeMode.EldraziStatus hordeStatus() {
            for (final PlayerView player : getGameView().getPlayers()) {
                if ("Eldrazi Horde".equals(player.getName())) { return HordeMode.eldraziStatus(player); }
            }
            return null;
        }

        @Override public void applyDelta(final DeltaPacket packet) {
            super.applyDelta(packet);
            if (connection.get() == null || getGameView() == null) { return; }
            final PlayerView me = localPlayerView();
            for (final PlayerView player : getGameView().getPlayers()) {
                if (!"Eldrazi Horde".equals(player.getName())) { continue; }
                if (picked < 0 && me != null) {
                    final var publicOffer = new java.util.TreeSet<Integer>();
                    for (final CardView visible : player.getCards(ZoneType.Exile)) {
                        if (REWARDS.contains(visible.getName()) && !visible.isFaceDown()) { publicOffer.add(visible.getId()); }
                    }
                    for (final CardView reward : player.getCards(ZoneType.Exile)) {
                        if (EldraziBalance.isRewardFor(reward, me)) {
                            picked = reward.getId();
                            draftTurn = getGameView().getTurn();
                            report("draft=" + picked + ";" + publicOffer.stream().map(String::valueOf)
                                    .collect(java.util.stream.Collectors.joining(",")));
                            break;
                        }
                    }
                }
                final var status = HordeMode.eldraziStatus(player);
                if (!reportedStatus && status != null && status.breaches() >= 1 && status.breachRemaining() <= 2
                        && status.balanceRemaining() <= 9) {
                    reportedStatus = true;
                    report("public-status");
                }
            }
        }

        @Override public void updateButtons(final PlayerView owner, final String okLabel, final String cancelLabel,
                final boolean okEnabled, final boolean cancelEnabled, final boolean focusOk) {
            final PlayerView player = localPlayerView();
            if (picked >= 0 && player != null && owner != null && owner.getId() == player.getId()
                    && getGameView() != null && getGameView().getTurn() > draftTurn
                    && getGameView().getPhase() == PhaseType.MAIN1 && getGameView().getPlayerTurn() != null
                    && getGameView().getPlayerTurn().getId() == player.getId()) {
                if (cancelEnabled && !okEnabled && castStep.compareAndSet(1, 2)) {
                    forge.util.ThreadUtil.delay(150, () -> {
                        getGameController().selectButtonCancel();
                        report("cancelled");
                    });
                    return;
                }
                if (cancelEnabled && !okEnabled && castStep.compareAndSet(3, 4)) {
                    for (final CardView card : player.getCards(ZoneType.Battlefield)) {
                        if (TARGET.equals(card.getName())) {
                            selectSoon(card);
                            return;
                        }
                    }
                    throw new AssertionError("Missing legal creature target for Balance reward " + picked);
                }
                if (okEnabled && player.getFlashback() != null) {
                    for (final CardView card : player.getFlashback()) {
                        if (card.getId() != picked || card.getZone() != ZoneType.Exile) { continue; }
                        if (reconnect && castStep.get() == 0 && !resumed) {
                            if (disconnectStarted.compareAndSet(false, true)) {
                                beforeDisconnect = hordeStatus();
                                connection.get().getClient().simulateDisconnect(FGameClient.DisconnectMode.OUTBOUND);
                            }
                            return;
                        }
                        if (castStep.compareAndSet(0, 1)) {
                            // Commander is also in this view. Only the chosen reward should be in exile.
                            check("Guest sees only their own Balance grant in playable exile",
                                    EldraziBalance.isRewardFor(card, player)
                                    && player.getFlashback().stream().filter(c -> c.getZone() == ZoneType.Exile).count() == 1);
                            report("private-grant");
                            if (reconnect) {
                                check("Reconnected view preserves public Eldrazi pile counts",
                                        beforeDisconnect != null && beforeDisconnect.equals(hordeStatus()));
                                report("reconnected");
                            }
                            selectSoon(card);
                            return;
                        }
                        if (castStep.compareAndSet(2, 3)) {
                            selectSoon(card);
                            return;
                        }
                    }
                }
            }
            super.updateButtons(owner, okLabel, cancelLabel, okEnabled, cancelEnabled, focusOk);
        }

        private void selectSoon(final CardView card) {
            forge.util.ThreadUtil.delay(150, () -> getGameController().selectCard(card, null, null));
        }
    }
}
