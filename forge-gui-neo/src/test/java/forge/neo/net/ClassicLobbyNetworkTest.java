package forge.neo.net;

import static forge.neo.net.HordeLobbyNetworkTest.await;
import static forge.neo.net.HordeLobbyNetworkTest.check;

import com.google.common.eventbus.Subscribe;
import forge.ai.LobbyPlayerAi;
import forge.ai.PlayerControllerAi;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.event.GameEventBlockersDeclared;
import forge.game.event.GameEventCombatChanged;
import forge.game.event.GameEventPlayerPriority;
import forge.game.event.GameEventTurnBegan;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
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
import forge.gamemodes.net.server.ServerGameLobby;
import forge.gui.GuiBase;
import forge.gui.interfaces.IGuiGame;
import forge.interfaces.ILobbyListener;
import forge.interfaces.IUpdateable;
import forge.localinstance.properties.ForgeNetPreferences;
import forge.model.FModel;
import forge.neo.NeoBoot;
import forge.neo.horde.HordeController;
import forge.neo.horde.HordeMode;
import forge.neo.match.NeoFormat;
import forge.neo.match.NeoMatchUI;
import forge.neo.match.SafeAi;
import forge.neo.platform.NeoGuiBase;
import forge.util.Localizer;
import forge.util.ThreadUtil;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** A headless private match with one host and two actual network guest processes. */
public final class ClassicLobbyNetworkTest {
    private static final int PORT = Integer.getInteger("neo.test.classicPort", 36823);
    private static final String PREFIX = "[classic-test:";
    private static final String HORDE = "Fixture Horde";
    private static final String CLASSIC = "Classic Zombie Horde";
    private static final String GUEST_ONE = "ClassicGuest1";
    private static final String GUEST_TWO = "ClassicGuest2";
    private static final boolean CHECK_RECONNECT = Boolean.getBoolean("neo.test.classicReconnect");

    private ClassicLobbyNetworkTest() { }

    public static void main(final String[] args) {
        int code = 1;
        try {
            GuiBase.setInterface(new NeoGuiBase());
            NeoBoot.loadEngine(null);
            if (args.length == 0) { host(); } else { guest(args[0]); }
            code = 0;
        } catch (final Throwable error) {
            error.printStackTrace();
        }
        System.exit(code);
    }

    private static void host() throws Exception {
        FModel.getNetPreferences().setPref(ForgeNetPreferences.FNetPref.UPnP, "NEVER");
        FModel.getNetPreferences().setPref(ForgeNetPreferences.FNetPref.NET_PORT, Integer.toString(PORT));
        final var lobby = NeoLobby.host(() -> new Pilot(false, null, null));
        final var server = FServerManager.getInstance();
        final var live = new AtomicReference<Game>();
        final var turns = new CopyOnWriteArrayList<Integer>();
        final Set<Integer> priority = ConcurrentHashMap.newKeySet();
        final Set<Integer> attacking = ConcurrentHashMap.newKeySet();
        final Set<String> teamViews = ConcurrentHashMap.newKeySet();
        final Set<String> damageViews = ConcurrentHashMap.newKeySet();
        final Set<String> gainViews = ConcurrentHashMap.newKeySet();
        final Set<String> paymentViews = ConcurrentHashMap.newKeySet();
        final Set<String> classicOpenings = ConcurrentHashMap.newKeySet();
        final Set<String> reconnects = ConcurrentHashMap.newKeySet();
        final var crossed = new AtomicBoolean();
        final var gained = new AtomicBoolean();
        final var paid = new AtomicBoolean();
        final var successfulPayment = new AtomicBoolean();
        final var initialLife = new AtomicInteger();
        final var engineCrash = new AtomicReference<String>();
        final List<Process> guests = new ArrayList<>();
        lobby.setListener(new IUpdateable() {
            @Override public void update(final boolean full) { HordeLobby.sync(lobby); server.updateLobbyState(); }
            @Override public void update(final int index, final LobbySlotType type) { update(false); }
        });
        server.setLobbyListener(new ILobbyListener() {
            @Override public void update(final GameLobby.GameLobbyData data, final int index) { }
            @Override public ClientGameLobby getLobby() { return null; }
            @Override public void close() { }
            @Override public void message(final String source, final String text, final ChatMessage.MessageType type) {
                HordeLobby.receive(lobby, source, text);
                if ((PREFIX + "team]").equals(text)) { teamViews.add(source); }
                if ((PREFIX + "damage]").equals(text)) { damageViews.add(source); }
                if ((PREFIX + "gain]").equals(text)) { gainViews.add(source); }
                if ((PREFIX + "payment]").equals(text)) { paymentViews.add(source); }
                if ((PREFIX + "reconnected]").equals(text)) { reconnects.add(source); }
                if (text != null && text.startsWith(PREFIX + "classic-opening=") && text.endsWith("]")) {
                    classicOpenings.add(source + ":" + text.substring((PREFIX + "classic-opening=").length(), text.length() - 1));
                }
            }
        });
        try {
            NeoGuiBase.setOnEngineCrash(engineCrash::set);
            NeoLobby.setFormat(lobby, NeoFormat.COMMANDER);
            final var setup = new HordeMode.Setup(HordeMode.Health.DECK, 100);
            HordeLobby.configure(lobby, setup);
            lobby.getSlot(0).setDeck(HordeLobbyNetworkTest.legalDeck());
            for (final String guest : List.of(GUEST_ONE, GUEST_TWO)) { guests.add(spawn(guest)); }
            await(() -> lobby.getSlot(1).getDeck() != null && lobby.getSlot(2).getDeck() != null, 110);
            server.broadcast(new MessageEvent(PREFIX + "ack]"));
            await(() -> HordeLobby.launchProblem(lobby) == null, 20);
            HordeLobby.prepareStart(lobby);
            for (int i = 0; i < 3; i++) { lobby.getSlot(i).setIsReady(true); }
            NeoGuiBase.setOnMatchCreated(ignored -> {
                final var match = new NetHostedMatch() {
                    @Override public void startMatch(final GameType mode, final Set<GameType> variants,
                            final List<RegisteredPlayer> players, final Map<RegisteredPlayer, IGuiGame> guis) {
                        final List<RegisteredPlayer> seats = new ArrayList<>(HordeMode.prepare(players, setup));
                        for (int i = 0; i < 3; i++) {
                            seats.get(i).setStartingLife(60);
                            seats.get(i).addExtraCardsOnBattlefield(List.of(card("Raging Goblin"), card("Grizzly Bears")));
                        }
                        final var horde = new RegisteredPlayer(HordeLobbyNetworkTest.legalDeck());
                        horde.setTeamNumber(1);
                        horde.setStartingLife(200);
                        horde.setPlayer(fixtureHorde());
                        horde.addExtraCardsOnBattlefield(List.of(card("Lightning Elemental"), card("Goblin Chieftain")));
                        seats.set(3, horde);
                        final GameRules rules = new GameRules(mode) {
                            @Override public boolean hasSharedTeamTurns() { return true; }
                        };
                        rules.setGamesPerMatch(1);
                        startMatch(rules, variants, seats, safeGuis(guis), null);
                    }
                };
                match.setStartGameHook(() -> {
                    final Game game = match.getGame();
                    final List<Player> p = List.copyOf(game.getPlayers());
                    check("Engine has three allied survivors and one opposing Horde",
                            p.get(0).getSharedTeam().size() == 3 && p.get(3).getSharedTeam().size() == 1);
                    if (game.getPhaseHandler().getTurn() == 1) { turns.add(p.get(0).getId()); }
                    initialLife.set(p.get(0).getLife());
                    game.subscribeToEvents(new Object() {
                        @Subscribe public void turn(final GameEventTurnBegan ev) {
                            turns.add(ev.turnOwner().getId());
                        }
                        @Subscribe public void combat(final GameEventCombatChanged ev) {
                            if (game.getCombat() != null && game.getPhaseHandler().getTurn() == 1
                                    && game.getPhaseHandler().getPhase() == PhaseType.COMBAT_DECLARE_ATTACKERS) {
                                for (final Card c : game.getCombat().getAttackers()) { attacking.add(c.getController().getId()); }
                            }
                        }
                        @Subscribe public void blockers(final GameEventBlockersDeclared ev) {
                            for (final Card a : game.getCombat().getAttackers()) {
                                if (a.getName().equals("Lightning Elemental")
                                        && game.getCombat().getDefenderByAttacker(a) == p.get(0)
                                        && game.getCombat().getBlockers(a).anyMatch(b -> b.getController() != p.get(0)
                                                && !b.getController().isOpponentOf(p.get(0)))) {
                                    crossed.set(true);
                                }
                            }
                        }
                        @Subscribe public void priority(final GameEventPlayerPriority ev) {
                            if (game.getPhaseHandler().getTurn() == 1 && ev.phase() == PhaseType.MAIN1) {
                                priority.add(ev.priority().getId());
                            }
                            if (damageViews.size() == 2 && gained.compareAndSet(false, true)) {
                                p.get(2).gainLife(3, null, null);
                            }
                            if (gainViews.size() == 2 && paid.compareAndSet(false, true)) {
                                final var cause = new SpellAbility.EmptySa(p.get(1).getCreaturesInPlay().get(0), p.get(1));
                                successfulPayment.set(p.get(1).payLife(5, cause, false));
                            }
                            if (paymentViews.size() == 2 && p.get(0).getLife() == 56) {
                                p.get(0).loseLife(56, false, false, null);
                            }
                        }
                    });
                    live.set(game);
                });
                return match;
            });
            final Runnable start = lobby.startGame();
            check("Ordinary 3v1 private lobby reaches match creation", start != null);
            start.run();
            await(() -> live.get() != null, 40);
            await(() -> paymentViews.size() == 2 && live.get().isGameOver(), 100);
            final Game game = live.get();
            final List<Player> p = List.copyOf(game.getRegisteredPlayers());
            final Set<Integer> survivorIds = Set.of(p.get(0).getId(), p.get(1).getId(), p.get(2).getId());
            check("Both real guests saw the shared active team and 60 starting life", initialLife.get() == 60 && teamViews.size() == 2);
            check("Three survivors held priority in a single main phase", priority.containsAll(survivorIds));
            check("Host and both guests attacked in the same combat", attacking.equals(survivorIds));
            check("A guest blocked the Horde attack aimed at the host", crossed.get());
            check("Both guest views received shared life 58 and then 61", damageViews.size() == 2 && gainViews.size() == 2);
            check("One survivor's successful five-life payment left both guests at 56", successfulPayment.get()
                    && paymentViews.size() == 2);
            check("The Horde takes a distinct turn after the whole team", turns.size() >= 2 && turns.get(0) == p.get(0).getId()
                    && turns.get(1) == p.get(3).getId());
            check("Shared zero life defeats all survivors", p.subList(0, 3).stream().allMatch(Player::hasLost));
            await(() -> !lobby.isMatchActive() && lobby.getHostedMatch() == null, 30);
            verifyClassic(lobby, server, classicOpenings, engineCrash);
            if (CHECK_RECONNECT) {
                check("A real reconnect retained the Classic active team and shared life", reconnects.equals(Set.of(GUEST_ONE)));
            }
        } finally {
            server.broadcast(new MessageEvent(PREFIX + "stop]"));
            for (final Process guest : guests) {
                if (!guest.waitFor(10, TimeUnit.SECONDS)) { guest.destroyForcibly(); }
                check("Guest exited cleanly", guest.waitFor(10, TimeUnit.SECONDS) && guest.exitValue() == 0);
            }
            NeoGuiBase.setOnMatchCreated(null);
            NeoGuiBase.setOnEngineCrash(null);
            NeoLobby.stopHosting();
        }
    }

    private static void verifyClassic(final ServerGameLobby lobby, final FServerManager server,
            final Set<String> classicOpenings, final AtomicReference<String> engineCrash) throws Exception {
        final HordeMode.Setup setup = HordeMode.Setup.classic();
        HordeLobby.configure(lobby, setup);
        check("Private lobby selects Classic and requires a new acknowledgement", setup.equals(HordeLobby.setup(lobby))
                && HordeLobby.launchProblem(lobby) != null);
        final var hordeSlot = lobby.getSlot(3);
        final String profile = hordeSlot.getAiProfile();
        hordeSlot.setAiProfile(profile.substring(0, profile.lastIndexOf(':') + 1) + "old-classic-rules");
        check("Old Classic rules cannot be acknowledged", HordeLobby.acknowledgement(lobby) == null);
        hordeSlot.setAiProfile(profile);
        server.broadcast(new MessageEvent(PREFIX + "ack]"));
        await(() -> HordeLobby.launchProblem(lobby) == null, 20);

        // These games use the real Classic setup and ordinary NetHostedMatch. The hook
        // only records the opening and ends the fixture once the first wave is observed.
        final AtomicReference<ClassicOpening> current = new AtomicReference<>();
        NeoGuiBase.setOnMatchCreated(match -> {
            match.setStartGameHook(() -> {
                SafeAi.hook(match, null).run();
                final Game game = match.getGame();
                final Player horde = game.getPlayers().get(3);
                final var opening = new ClassicOpening(game, horde);
                game.subscribeToEvents(opening);
                current.set(opening);
            });
            return match;
        });
        for (final String run : List.of("Classic game", "Classic rematch")) {
            current.set(null);
            HordeLobby.prepareStart(lobby);
            for (int i = 0; i < 3; i++) { lobby.getSlot(i).setIsReady(true); }
            final Runnable start = lobby.startGame();
            check(run + " uses normal private-lobby validation", start != null);
            start.run();
            await(() -> current.get() != null, 30);
            final ClassicOpening opening = current.get();
            check(run + " starts a shared 60-life team with 75 Horde cards", opening.sharedLife && opening.library == 75);
            await(() -> opening.firstWave.get() > 0 || engineCrash.get() != null, CHECK_RECONNECT ? 110 : 80);
            check(run + " reaches the first wave without an engine crash. " + engineCrash.get(), engineCrash.get() == null);
            check(run + " skips three Horde turns and starts its first wave on turn 4",
                    opening.firstWave.get() == 4 && List.copyOf(opening.activeTeams).subList(0, 4).equals(List.of(3, 3, 3, 1)));
            final int id = opening.game.getView().getId();
            await(() -> classicOpenings.contains(GUEST_ONE + ":" + id)
                    && classicOpenings.contains(GUEST_TWO + ":" + id), 20);
            opening.finish.set(true);
            await(() -> !lobby.isMatchActive() && lobby.getHostedMatch() == null, 30);
            check(run + " sent both guest views and finished normally", opening.game.isGameOver());
        }
    }

    public static final class ClassicOpening {
        private final Game game;
        private final Player horde;
        private final boolean sharedLife;
        private final int library;
        private final List<Integer> activeTeams = new CopyOnWriteArrayList<>();
        private final AtomicInteger firstWave = new AtomicInteger();
        private final AtomicBoolean finish = new AtomicBoolean();

        private ClassicOpening(final Game game, final Player horde) {
            this.game = game;
            this.horde = horde;
            sharedLife = game.getRules().hasSharedTeamTurns() && horde.getSharedTeam().size() == 1
                    && game.getPlayers().stream().filter(p -> p != horde)
                            .allMatch(p -> p.getSharedTeam().size() == 3 && p.getLife() == 60);
            library = horde.getCardsIn(ZoneType.Library).size();
            if (game.getPhaseHandler().getTurn() == 1) { activeTeams.add(game.getPhaseHandler().getActivePlayers().size()); }
        }

        @Subscribe public void turn(final GameEventTurnBegan event) {
            activeTeams.add(game.getPhaseHandler().getActivePlayers().size());
        }

        @Subscribe public void priority(final GameEventPlayerPriority event) {
            if (horde.getController() instanceof HordeController controller && controller.rules().waves() > 0
                    && game.getPhaseHandler().getPlayerTurn() == horde) {
                firstWave.compareAndSet(0, game.getPhaseHandler().getTurn());
            }
            if (finish.get()) { horde.concede(); }
        }
    }

    private static LobbyPlayerAi fixtureHorde() {
        return new LobbyPlayerAi(HORDE, Set.of()) {
            @Override public Player createIngamePlayer(final Game game, final int id) {
                final Player player = new Player(getName(), game, id);
                player.setFirstController(new PlayerControllerAi(game, player, this) {
                    @Override public List<SpellAbility> chooseSpellAbilityToPlay() { return null; }
                    @Override public boolean mulliganKeepHand(final Player p, final int count) { return true; }
                    @Override public void declareBlockers(final Player defender, final Combat combat) { }
                    @Override public void declareAttackers(final Player attacker, final Combat combat) {
                        for (final Card c : attacker.getCreaturesInPlay()) {
                            final Player target = game.getPlayers().get(c.getName().equals("Lightning Elemental") ? 0 : 1);
                            if (CombatUtil.canAttack(c, target)) { combat.addAttacker(c, target); }
                        }
                    }
                });
                return player;
            }
        };
    }

    private static forge.item.PaperCard card(final String name) {
        return FModel.getMagicDb().getCommonCards().getCard(name);
    }

    private static Process spawn(final String name) throws Exception {
        final ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(),
                "-Xmx1g", "--add-opens=java.base/java.util=ALL-UNNAMED", "-Djava.awt.headless=true",
                "-Dneo.test.classicReconnect=" + CHECK_RECONNECT,
                "-Dneo.test.classicPort=" + PORT,
                "-Duser.home=" + Path.of("classic-profile-" + name).toAbsolutePath(),
                "-Dforge.assetsDir=" + System.getProperty("forge.assetsDir"),
                "-cp", System.getProperty("java.class.path"), ClassicLobbyNetworkTest.class.getName(), name);
        return builder.redirectErrorStream(true).redirectOutput(Path.of(name + ".log").toFile()).start();
    }

    private static void guest(final String name) throws Exception {
        final var connection = new AtomicReference<NeoLobby.Guest>();
        final var latestAck = new AtomicReference<String>();
        final var deckSent = new AtomicBoolean();
        final var stop = new AtomicBoolean();
        final var ui = new Pilot(GUEST_TWO.equals(name), report -> {
            final var g = connection.get();
            if (g != null) { g.getClient().send(new MessageEvent(PREFIX + report + "]")); }
        }, CHECK_RECONNECT && GUEST_ONE.equals(name)
                ? () -> connection.get().getClient().simulateDisconnect(FGameClient.DisconnectMode.OUTBOUND) : null);
        final Deck deck = HordeLobbyNetworkTest.legalDeck();
        final NeoLobby.Guest guest = NeoLobby.join("127.0.0.1", PORT, name, ui, state -> {
            final var g = connection.get();
            if (g != null && deckSent.compareAndSet(false, true)) {
                for (final UpdateLobbyPlayerEvent event : NeoLobby.deckEvents(deck)) { g.send(event); }
                g.send(UpdateLobbyPlayerEvent.isReadyUpdate(true));
            }
            latestAck.set(HordeLobby.acknowledgement(state));
        }, message -> {
            final var g = connection.get();
            if (g == null) { return; }
            if ((PREFIX + "stop]").equals(message.getMessage())) { stop.set(true); }
            if ((PREFIX + "ack]").equals(message.getMessage()) && latestAck.get() != null) {
                g.getClient().send(new MessageEvent(latestAck.get()));
            }
        }, () -> stop.set(true));
        connection.set(guest);
        guest.send(UpdateLobbyPlayerEvent.isReadyUpdate(false));
        await(stop::get, 240);
        guest.close();
    }

    private static final class Pilot extends NeoMatchUI {
        private final boolean blocksAcrossSeats;
        private final java.util.function.Consumer<String> reports;
        private final Runnable disconnect;
        private final Set<String> sent = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean scripted = new AtomicBoolean();
        private final AtomicBoolean attacked = new AtomicBoolean();
        private final AtomicBoolean blocked = new AtomicBoolean();
        private final AtomicInteger interruptedGame = new AtomicInteger(-1);
        private volatile boolean disconnected;
        private volatile boolean resumed;

        Pilot(final boolean blocksAcrossSeats, final java.util.function.Consumer<String> reports, final Runnable disconnect) {
            super(Mode.AUTO_PLAY, false);
            this.blocksAcrossSeats = blocksAcrossSeats;
            this.reports = reports;
            this.disconnect = disconnect;
            setAutoPlayHold(scripted::get);
        }

        @Override public void onReconnectStateChanged(final FGameClient.ReconnectState state,
                final int attemptIndex, final int nextDelaySeconds) {
            super.onReconnectStateChanged(state, attemptIndex, nextDelaySeconds);
            if (state == FGameClient.ReconnectState.RECONNECTING) { disconnected = true; }
            if (disconnected && state == FGameClient.ReconnectState.CONNECTED) { resumed = true; }
        }

        @Override public void applyDelta(final DeltaPacket packet) {
            super.applyDelta(packet);
            if (reports == null || getGameView() == null || localPlayerView() == null) { return; }
            final PlayerView me = localPlayerView();
            final var p = getGameView().getPlayers();
            if (p.size() != 4) { return; }
            final var allies = p.stream().filter(me::sharesTeamWith).toList();
            if (allies.size() != 3 || getGameView().getPlayerTurn() == null) { return; }
            final var horde = p.stream().filter(v -> !me.sharesTeamWith(v)).findFirst().orElseThrow();
            if (CLASSIC.equals(horde.getName())) {
                if (getGameView().getTurn() == 1 && me.sharesTeamWith(getGameView().getPlayerTurn())
                        && horde.getZoneSize(ZoneType.Library) == 75
                        && allies.stream().allMatch(v -> v.getLife() == 60)) {
                    report("classic-opening=" + getGameView().getId());
                }
                return;
            }
            if (!HORDE.equals(horde.getName())) { return; }
            if (getGameView().getTurn() == 1 && me.sharesTeamWith(getGameView().getPlayerTurn())
                    && allies.stream().allMatch(v -> v.getLife() == 60)) { report("team"); }
            if (allies.stream().allMatch(v -> v.getLife() == 58)) { report("damage"); }
            if (allies.stream().allMatch(v -> v.getLife() == 61)) { report("gain"); }
            if (allies.stream().allMatch(v -> v.getLife() == 56)) { report("payment"); }
        }

        @Override public void updateButtons(final PlayerView owner, final String okLabel, final String cancelLabel,
                final boolean ok, final boolean cancel, final boolean focus) {
            if (disconnect != null && ownPrompt(owner) && ok && getGameView().getTurn() == 1
                    && getGameView().getPhase() == PhaseType.MAIN1
                    && getGameView().getPlayers().anyMatch(v -> CLASSIC.equals(v.getName()))) {
                final int gameId = getGameView().getId();
                if (interruptedGame.compareAndSet(-1, gameId)) {
                    scripted.set(true);
                    disconnect.run();
                    return;
                }
                if (gameId == interruptedGame.get()) {
                    if (!resumed) { return; }
                    final List<PlayerView> allies = getGameView().getPlayers().stream().filter(owner::sharesTeamWith).toList();
                    if (allies.size() == 3 && owner.sharesTeamWith(getGameView().getPlayerTurn())
                            && allies.stream().allMatch(v -> v.getLife() == 60)) {
                        report("reconnected");
                        scripted.set(false);
                    }
                }
            }
            if (ownPrompt(owner) && getGameView().getPlayers().anyMatch(v -> HORDE.equals(v.getName()))
                    && getGameView().getTurn() == 1
                    && getGameView().getPhase() == PhaseType.COMBAT_DECLARE_ATTACKERS && ok && cancel
                    && attacked.compareAndSet(false, true)) {
                final CardView goblin = find(owner, "Raging Goblin");
                act(goblin);
                return;
            }
            if (blocksAcrossSeats && ownPrompt(owner) && ok && getGameView().getTurn() == 2
                    && getGameView().getPhase() == PhaseType.COMBAT_DECLARE_BLOCKERS && !blocked.get()) {
                scripted.set(true);
            }
            if (ownPrompt(owner) && ok && getGameView().getPlayers().anyMatch(v -> CLASSIC.equals(v.getName()))) {
                // The real-mode opening only needs passes at enabled inputs. Drive that explicitly
                // so the headless pilot's pending prompts from the previous game cannot delay it.
                ThreadUtil.delay(160, () -> getGameController().selectButtonOk());
                return;
            }
            super.updateButtons(owner, okLabel, cancelLabel, ok, cancel, focus);
        }

        @Override public void showPromptMessage(final PlayerView owner, final String message, final CardView card) {
            super.showPromptMessage(owner, message, card);
            if (blocksAcrossSeats && ownPrompt(owner) && getGameView().getTurn() == 2
                    && getGameView().getPhase() == PhaseType.COMBAT_DECLARE_BLOCKERS
                    && message.startsWith(Localizer.getInstance().getMessage("lblSelectBlocker"))
                    && blocked.compareAndSet(false, true)) {
                final var horde = getGameView().getPlayers().stream().filter(p -> HORDE.equals(p.getName())).findFirst().orElseThrow();
                act(find(horde, "Lightning Elemental"), find(owner, "Grizzly Bears"));
            }
        }

        private boolean ownPrompt(final PlayerView owner) {
            return owner != null && getGameView() != null && localPlayerView() != null
                    && localPlayerView().getId() == owner.getId();
        }

        private void act(final CardView... cards) {
            scripted.set(true);
            for (int i = 0; i < cards.length; i++) {
                final CardView card = cards[i];
                ThreadUtil.delay(180 * (i + 1), () -> getGameController().selectCard(card, null, null));
            }
            ThreadUtil.delay(220 * (cards.length + 1), () -> {
                scripted.set(false);
                getGameController().selectButtonOk();
            });
        }

        private void report(final String report) {
            if (sent.add(report)) { reports.accept(report); }
        }

        private static CardView find(final PlayerView player, final String name) {
            return player.getCards(ZoneType.Battlefield).stream().filter(c -> c.getName().equals(name)).findFirst().orElseThrow();
        }
    }
}
