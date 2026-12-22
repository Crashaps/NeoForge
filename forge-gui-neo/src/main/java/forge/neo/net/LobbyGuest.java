package forge.neo.net;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import forge.deck.Deck;
import forge.deck.CardPool;
import forge.gamemodes.net.event.DraftPickEvent;
import forge.gui.interfaces.IDraftEventHandler;
import forge.gamemodes.net.event.MessageEvent;
import forge.item.PaperCard;
import forge.model.FModel;
import forge.game.GameView;
import forge.game.player.PlayerView;
import forge.gamemodes.net.ChatMessage;
import forge.gamemodes.net.DeltaPacket;
import forge.gamemodes.net.client.ClientGameLobby;
import forge.gamemodes.net.event.UpdateLobbyPlayerEvent;
import forge.neo.match.NeoFormat;
import forge.neo.match.NeoMatchUI;
import forge.trackable.TrackableCollection;

/**
 * Un invitado automatico, para la prueba de {@link LobbyCheck}.
 *
 * <p><b>Por que vive en su propio proceso.</b> Anfitrion e invitado en la misma
 * JVM se reparten <b>un solo hilo de interfaz</b>: {@code FThreads} pregunta
 * siempre por {@code GuiBase.getInterface()}, que es un estatico global. Y hay
 * llamadas del protocolo que devuelven valor — {@code tempShowZones},
 * {@code getAbilityToPlay}, {@code assignCombatDamage}… — en las que el
 * anfitrion bloquea su hilo de interfaz esperando la respuesta del invitado
 * (lo hace el propio Forge: {@code InputSelectEntitiesFromList} envuelve la
 * llamada en {@code FThreads.invokeInEdtNowOrLater}). Con dos procesos eso son
 * milisegundos, porque el invitado contesta en SU hilo. Con uno solo, la
 * respuesta tendria que procesarse en el hilo que esta bloqueado esperandola:
 * se clava para siempre.
 *
 * <p>Es el mismo motivo por el que los tests de red de Forge tienen un
 * {@code MultiProcessGameExecutor}.
 *
 * <p>No se usa jugando: para eso esta la pantalla. Esto solo existe para poder
 * comprobar una partida entera sin dos ordenadores.
 */
public final class LobbyGuest {

    /** La linea que lee el proceso padre. Si cambia, cambiar tambien alli. */
    public static final String RESULT_PREFIX = "[invitado] RESULTADO ";

    private LobbyGuest() {
    }

    /** Cuenta lo que llega por el cable, igual que hace el anfitrion. */
    private static final class CountingUi extends NeoMatchUI {
        private final AtomicInteger deltas = new AtomicInteger();
        private final AtomicInteger views = new AtomicInteger();
        private final boolean holdCloudPrompt;
        private volatile PendingCloudPrompt heldPrompt;
        private volatile boolean promptReplayed;
        private volatile boolean releasedPrompt;
        private final CountDownLatch opened = new CountDownLatch(1);

        /**
         * El asiento propio TAL Y COMO LLEGA en {@code openView}.
         *
         * <p>Se guarda a proposito para poder comparar despues con el que hay
         * en el {@code GameView}. Son dos objetos distintos: el de aqui es una
         * copia que el cliente deja tal cual, y la sincronizacion por deltas no
         * vuelve a tocarla. Preguntarle a ESE cuantas cartas tienes devuelve
         * siempre 0, que es exactamente lo que se veia jugando.
         */
        private volatile PlayerView seatFromOpenView;

        /** Que ha llegado el aviso de "la partida se acabo". */
        private final CountDownLatch ended = new CountDownLatch(1);

        CountingUi(final boolean holdCloudPrompt) {
            super(NeoMatchUI.Mode.AUTO_PLAY, false);
            this.holdCloudPrompt = holdCloudPrompt;
            if (holdCloudPrompt) {
                setAutoPlayHold(() -> heldPrompt != null && !releasedPrompt);
            }
        }

        private record PendingCloudPrompt(int playerId, int turn, int view, String ok, String cancel) {}

        @Override
        public void updateButtons(final PlayerView owner, final String okLabel, final String cancelLabel,
                                  final boolean okEnabled, final boolean cancelEnabled, final boolean focusOk) {
            final GameView game = getGameView();
            final PlayerView mine = seatFromOpenView;
            if (holdCloudPrompt && !releasedPrompt && okEnabled && owner != null && mine != null
                    && owner.getId() == mine.getId() && game != null && game.getTurn() >= 2
                    && !game.isGameOver()) {
                final PendingCloudPrompt prompt = heldPrompt;
                if (prompt == null) {
                    heldPrompt = new PendingCloudPrompt(owner.getId(), game.getTurn(), views.get(),
                            okLabel, cancelLabel);
                } else if (views.get() > prompt.view() && game.getTurn() == prompt.turn()
                        && java.util.Objects.equals(okLabel, prompt.ok())
                        && java.util.Objects.equals(cancelLabel, prompt.cancel())) {
                    promptReplayed = true;
                }
            }
            super.updateButtons(owner, okLabel, cancelLabel, okEnabled, cancelEnabled, focusOk);
        }

        /** Lo mas grande que se ha visto el propio mazo, vivo y en crudo. */
        private final AtomicInteger maxLive = new AtomicInteger();
        private final AtomicInteger maxRaw = new AtomicInteger();

        /**
         * Cuantas veces un delta trae como NUEVA la cara de una carta que ya
         * existe: {@code NetworkGuiGame.applyDelta} la VACIA
         * ({@code csv.getProps().clear()}) y la rellena despues. Lo que se
         * pinte entre medias sale sin nombre ni imagen.
         */
        private final AtomicInteger csvClears = new AtomicInteger();
        /** El paquete con mas objetos "nuevos", y en que fase llego. */
        private final AtomicInteger maxNew = new AtomicInteger();
        private volatile String maxNewWhen = "-";
        /** Jugadores que llegan como "nuevos" ya existiendo: el anfitrion los ha reemplazado. */
        private final AtomicInteger replacedPlayers = new AtomicInteger();

        private void countCsvClears(final DeltaPacket packet) {
            final forge.game.GameView gv = getGameView();
            if (gv == null || gv.getTracker() == null || packet == null) {
                return;
            }
            final int news = packet.getNewObjects().size();
            if (news > maxNew.get()) {
                maxNew.set(news);
                maxNewWhen = gv.getTurn() + "/" + gv.getPhase();
            }
            for (final Integer key : packet.getNewObjects().keySet()) {
                if (DeltaPacket.getTypeFromDeltaKey(key) == DeltaPacket.getTypeFromDeltaKey(
                        DeltaPacket.makeDeltaKey(gv.getPlayers().iterator().next()))
                        && gv.getTracker().getObj(forge.trackable.TrackableTypes.PlayerViewType,
                                DeltaPacket.getIdFromDeltaKey(key)) != null) {
                    replacedPlayers.incrementAndGet();
                }
            }
            for (final Integer key : packet.getNewObjects().keySet()) {
                if (DeltaPacket.getTypeFromDeltaKey(key) != DeltaPacket.TYPE_CSV) {
                    continue;
                }
                final int encoded = DeltaPacket.getIdFromDeltaKey(key);
                final forge.game.card.CardView parent = gv.getTracker().getObj(
                        forge.trackable.TrackableTypes.CardViewType, encoded / 16);
                if (parent != null && parent.getCurrentState() != null
                        && parent.getCurrentState().getState().ordinal() == encoded % 16) {
                    csvClears.incrementAndGet();
                }
            }
        }

        @Override
        public void applyDelta(final DeltaPacket packet) {
            deltas.incrementAndGet();
            countCsvClears(packet);
            super.applyDelta(packet);
            // Se mide AQUI, con la partida en marcha, y no al final: cuando un
            // jugador pierde se lleva sus cartas fuera de la partida (CR
            // 800.4a), asi que al terminar su biblioteca esta a 0 con razon y
            // la medida no diria nada.
            sample(maxLive, liveSeat());
            sample(maxRaw, seatFromOpenView);
            sampleBlank();
        }

        /**
         * CARTAS EN GRIS (Discord, 11-11-2026): el invitado ve permanentes sin
         * arte ni nombre al declarar ataques, y el anfitrion los ve bien. Se
         * cuentan aqui, tras cada delta: una carta de la mesa que no esta boca
         * abajo y cuya cara no trae nombre o imagen es lo que se pinta como un
         * marco vacio. Y aparte, las boca abajo, por si es el dorso.
         */
        private final AtomicInteger maxBlank = new AtomicInteger();
        private final AtomicInteger maxFaceDown = new AtomicInteger();
        private final java.util.Set<String> blankSeen =
                java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

        private void sampleBlank() {
            final forge.game.GameView gv = getGameView();
            if (gv == null || gv.getPlayers() == null) {
                return;
            }
            int blank = 0;
            int down = 0;
            for (final PlayerView p : gv.getPlayers()) {
                final Iterable<forge.game.card.CardView> field = p.getBattlefield();
                if (field == null) {
                    continue;
                }
                for (final forge.game.card.CardView cv : field) {
                    if (cv == null) {
                        continue;
                    }
                    final forge.game.card.CardView.CardStateView st = cv.getCurrentState();
                    if (cv.isFaceDown()) {
                        down++;
                        if (blankSeen.size() < 12) {
                            blankSeen.add("abajo:" + cv.getId() + "/" + cv.getName());
                        }
                        continue;
                    }
                    final boolean noName = st == null || st.getName() == null || st.getName().isEmpty();
                    // La imagen VISTA DESDE EL INVITADO: sin decir quien mira,
                    // getImageKey nunca la esconde y la sonda no veia nada.
                    final PlayerView me = liveSeat();
                    final String key = st == null ? null
                            : st.getImageKey(me == null ? null : java.util.List.of(me));
                    final boolean noImage = key == null || key.isEmpty()
                            || key.equals(forge.ImageKeys.getTokenKey(forge.ImageKeys.HIDDEN_CARD));
                    final boolean wrongZone = cv.getZone() != forge.game.zone.ZoneType.Battlefield;
                    if (noName || noImage || wrongZone) {
                        blank++;
                        if (blankSeen.size() < 12) {
                            blankSeen.add(cv.getId() + "/" + cv.getName() + "/"
                                    + (st == null ? "sinCara" : st.getState() + (noName ? ",sinNombre" : "")
                                    + (noImage ? ",sinImagen" : "")
                                    + (wrongZone ? ",zona=" + cv.getZone() : ""))
                                    + (cv.isAttacking() ? ",ataca" : ""));
                        }
                    }
                }
            }
            maxBlank.accumulateAndGet(blank, Math::max);
            maxFaceDown.accumulateAndGet(down, Math::max);
        }

        private static void sample(final AtomicInteger best, final PlayerView p) {
            if (p == null) {
                return;
            }
            final int n = p.getZoneSize(forge.game.zone.ZoneType.Library);
            best.accumulateAndGet(n, Math::max);
        }

        @Override
        public void openView(final TrackableCollection<PlayerView> myPlayers) {
            if (myPlayers != null && !myPlayers.isEmpty()) {
                seatFromOpenView = myPlayers.iterator().next();
            }
            opened.countDown();
            super.openView(myPlayers);
            views.incrementAndGet();
        }

        @Override
        public void afterGameEnd() {
            ended.countDown();
            super.afterGameEnd();
        }

        /** El mismo jugador, buscado en el GameView: el que SI recibe deltas. */
        PlayerView liveSeat() {
            final PlayerView mine = seatFromOpenView;
            if (mine == null || getGameView() == null || getGameView().getPlayers() == null) {
                return mine;
            }
            for (final PlayerView p : getGameView().getPlayers()) {
                if (p != null && p.getId() == mine.getId()) {
                    return p;
                }
            }
            return mine;
        }
    }

    /**
     * Se conecta, se sienta con su mazo y juega hasta que acabe.
     *
     * @param args {@code --port=N --deck=nombre --name=texto --wait=segundos
     *             --format=COMMANDER}
     */
    public static void run(final String[] args) {
        final int port = intArg(args, "--port", 36799);
        final String deckName = arg(args, "--deck", null);
        final String name = arg(args, "--name", "Invitado");
        final int waitSecs = intArg(args, "--wait", 300);
        final NeoFormat format = formatArg(args);
        final int fixtureSeat = intArg(args, "--commander-fixture-seat", -1);
        final boolean cloud = Arrays.asList(args).contains("--cloud-fixture");
        final boolean chatFixture = cloud && Arrays.asList(args).contains("--cloud-chat-fixture");
        final boolean completeVariant = cloud && Arrays.asList(args).contains("--cloud-complete-variant");
        final String cloudFormat = arg(args, "--cloud-room-format", "COMMANDER");
        final int expectedCloudPlayers = intArg(args, "--cloud-room-players", 2);
        final boolean limited = cloud && ("SEALED".equals(cloudFormat) || "DRAFT".equals(cloudFormat));
        final boolean cloudFullMatch = cloud && ("COMMANDER".equals(cloudFormat) || limited);
        final BufferedReader control = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));

        // En Momir y MoJhoSto no hay mazo que mandar: lo monta el motor. Pedir
        // uno aqui abortaria la prueba por "sin-mazo" en el unico modo en el
        // que no tener mazo es lo correcto.
        final boolean needsDeck = NeoLobby.needsDeck(format);
        final Deck deck = limited ? null : fixtureSeat >= 0
                ? fixtureDeck(fixtureSeat, cloud && "CONSTRUCTED".equals(cloudFormat))
                : needsDeck ? findDeck(format, deckName) : null;
        if (!limited && needsDeck && deck == null) {
            System.out.println("[invitado] no encuentro el mazo: " + deckName);
            System.out.println(RESULT_PREFIX + "ok=false deltas=0 decisiones=0 motivo=sin-mazo");
            return;
        }
        System.out.printf(Locale.ROOT, "[invitado] %s juega a %s con %s%n",
                name, format, deck == null ? "el mazo que monte el juego" : deck.getName());

        // Marca deliberada para la prueba del anfitrion: el invitado pone el
        // auto-pase en TRUE y el anfitrion lo pone en FALSE. Luego se le
        // pregunta al anfitrion que valor usa para este jugador; si dice true,
        // es que seedYieldStateOnHost hizo su trabajo. Solo en memoria.
        forge.model.FModel.getPreferences().setPref(
                forge.localinstance.properties.ForgePreferences.FPref.YIELD_AUTO_PASS_NO_ACTIONS,
                true);

        final CountingUi gui = new CountingUi(cloudFullMatch && fixtureSeat == 1);
        final CountDownLatch lobbyKnown = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);

        NeoLobby.Guest guest = null;
        boolean ok = false;
        boolean conceded = false;
        boolean dropped = false;
        boolean resumed = false;
        boolean formatObserved = false;
        int players = 0;
        String why = "";
        try {
            final ClientGameLobby[] known = new ClientGameLobby[1];
            final String host = fixtureSeat < 0 ? "localhost" : "127.0.0.1";
            final Consumer<ClientGameLobby> onLobby = l -> {
                known[0] = l;
                lobbyKnown.countDown();
            };
            final Consumer<ChatMessage> onChat = m -> {
                if (chatFixture && fixtureSeat == 1 && ("cloud-fixture-muted".equals(m.getMessage())
                        || "cloud-fixture-unmuted".equals(m.getMessage()))) {
                    System.out.println("CLOUD_CHAT_RECEIVED " + m.getMessage());
                }
                if (NeoLobby.readHordeMessage(known[0], m, false, cloud)) {
                    final NetHorde h = NeoLobby.hordeOf(known[0]);
                    hordeRoom = h == null ? "-" : h.horde;
                }
            };
            guest = cloud
                    ? NeoLobby.joinCloud(host, port, name, gui, onLobby, onChat, closed::countDown, testTickets(control))
                    : NeoLobby.join(host, port, name, gui, onLobby, onChat, closed::countDown);

            if (!lobbyKnown.await(30, TimeUnit.SECONDS)) {
                why = "no-entro-al-lobby";
                return;
            }
            if (fixtureSeat >= 0 && (!known[0].mayEdit(fixtureSeat)
                    || NeoLobby.formatOf(known[0]) != (cloud ? format : NeoFormat.COMMANDER)
                    || ("TWO_HEADED_GIANT".equals(cloudFormat) && !NeoLobby.twoHeadedOn(known[0]))
                    || ("PLANECHASE".equals(cloudFormat) && !NeoLobby.planechaseOn(known[0]))
                    || ("ARCHENEMY".equals(cloudFormat) && NeoLobby.archenemyOf(known[0]) == NeoLobby.Archenemy.OFF))) {
                why = "incorrect-fixture-seat-or-format";
                return;
            }
            System.out.println("[invitado] dentro del lobby");

            // Su mazo y su "listo" viajan al anfitrion. Es exactamente lo que
            // hara la pantalla cuando la haya.
            if (limited) {
                new LimitedFixture(fixtureSeat, "DRAFT".equals(cloudFormat), control).build(guest, known[0]);
            } else {
                if (deck != null) {
                    NeoLobby.deckEvents(deck).forEach(guest::send);
                }

                guest.send(UpdateLobbyPlayerEvent.isReadyUpdate(true));
            }
            System.out.println("[invitado] mazo enviado y listo");
            if (chatFixture && fixtureSeat == 0) {
                sendChatFixture(guest, control, name, false);
                sendChatFixture(guest, control, name, true);
            }

            if (!gui.opened.await(waitSecs, TimeUnit.SECONDS)) {
                why = "la-partida-no-empezo";
                return;
            }
            System.out.println("[invitado] partida abierta");

            // A partir de aqui juega NeoMatchUI en automatico. Se acaba cuando
            // el anfitrion cierra la conexion o la partida termina.
            final long deadline = System.currentTimeMillis() + waitSecs * 1000L;
            while (System.currentTimeMillis() < deadline) {
                sampleTeam(gui);
                final GameView game = gui.getGameView();
                if (game != null) {
                    if (game.getPlayers() != null) {
                        players = Math.max(players, game.getPlayers().size());
                    }
                    if (cloud && !cloudFullMatch && !formatObserved
                            && players == expectedCloudPlayers + ("HORDE".equals(cloudFormat) ? 1 : 0)
                            && (!"HORDE".equals(cloudFormat) || ("zombies".equals(hordeRoom) && hordeSeen == 1))
                            && (!"TWO_HEADED_GIANT".equals(cloudFormat) || teammates == 1)) {
                        formatObserved = true;
                        System.out.println("CLOUD_FORMAT_READY " + cloudFormat);
                    }
                    if (game.isGameOver()) {
                        ok = true;
                        break;
                    }
                    final CountingUi.PendingCloudPrompt prompt = gui.heldPrompt;
                    if (prompt != null && !dropped) {
                        dropped = true;
                        System.out.println("CLOUD_DROPPED_PROMPT turn=" + prompt.turn());
                        guest.disconnectTransportForTest();
                    }
                    if (dropped && gui.promptReplayed && !gui.releasedPrompt && gui.liveSeat() != null
                            && gui.liveSeat().getId() == prompt.playerId() && known[0].mayEdit(fixtureSeat)) {
                        gui.releasedPrompt = true;
                        gui.nudgeAutoPlay();
                    }
                    if (gui.releasedPrompt && !resumed && game.getTurn() > prompt.turn()) {
                        resumed = true;
                        System.out.printf(Locale.ROOT, "CLOUD_RESUMED seat=%d playerId=%d turn=%d%n",
                                fixtureSeat, prompt.playerId(), game.getTurn());
                    }
                    final boolean exitsVariant = completeVariant && formatObserved
                            && (fixtureSeat > 0 || "HORDE".equals(cloudFormat));
                    final boolean exitsStandardFixture = fixtureSeat > 0
                            && (!cloud || (cloudFullMatch && (fixtureSeat != 1 || resumed)));
                    if (!conceded && game.getTurn() >= 3 + fixtureSeat && (exitsVariant || exitsStandardFixture)) {
                        // End the fixture through an ordinary remote player action after real turns.
                        gui.getGameController().concede();
                        conceded = true;
                    }
                }
                if (closed.await(200, TimeUnit.MILLISECONDS)) {
                    // El anfitrion ha cerrado. Si la partida habia terminado es
                    // lo normal; si no, es que algo se corto.
                    ok = gui.getGameView() != null && gui.getGameView().isGameOver();
                    why = ok ? "" : "conexion-cerrada-antes-de-acabar";
                    break;
                }
            }
            if (!ok && why.isEmpty()) {
                why = "plazo-agotado";
            }
            // El aviso que cierra la mesa llega DESPUES de que la partida se
            // marque terminada, y por el cable. Sin esperarlo aqui, el
            // resultado se manda antes de tiempo y la comprobacion sale unas
            // veces bien y otras mal segun quien corra mas.
            if (ok && !gui.ended.await(30, TimeUnit.SECONDS)) {
                System.out.println("[invitado] la partida acabo pero afterGameEnd no llego");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            why = "interrumpido";
        } catch (final Exception e) {
            why = "excepcion:" + e;
            e.printStackTrace();
        } finally {
            final int turns = gui.getGameView() == null ? 0 : gui.getGameView().getTurn();

            // Lo que veria el invitado en SU barra de jugador.
            //
            // Se apuntan los dos numeros, el vivo y el crudo, y eso es el
            // meollo de la comprobacion: si el vivo es > 0 y el crudo es 0, se
            // ha reproducido el fallo Y se ha demostrado que el arreglo hace
            // algo. Con un solo numero la prueba pasaria igual estando rota.
            final PlayerView live = gui.liveSeat();
            final String fixtureResult = fixtureSeat < 0 ? ""
                    : " fixtureSeat=" + fixtureSeat + " players=" + players + " conceded=" + conceded;
            System.out.printf(Locale.ROOT,
                    "%sok=%s deltas=%d decisiones=%d turnos=%d miMazo=%d miMazoCrudo=%d"
                            + " miNombre=%s rivalNombre=%s fin=%s finishGame=%s registro=%d"
                            + " grises=%d bocaAbajo=%d carasVaciadas=%d maxNuevos=%d(%s) jugadoresReemplazados=%d"
                            + " companyeros=%d turnosDeEquipo=%d vidaDistinta=%d vidaEquipo=%d"
                            + " hordaSala=%s hordaVista=%d%s motivo=%s%n",
                    RESULT_PREFIX, ok, gui.deltas.get(), gui.getDecisionCount(), turns,
                    gui.maxLive.get(), gui.maxRaw.get(),
                    forge.neo.match.PlayerName.of(live),
                    forge.neo.match.PlayerName.of(otherThan(gui, live)),
                    gui.ended.getCount() == 0,
                    gui.finishGameCalled(),
                    gui.getGameView() == null || gui.getGameView().getGameLog() == null ? -1
                            : gui.getGameView().getGameLog().getAllEntries().size(),
                    gui.maxBlank.get(), gui.maxFaceDown.get(),
                    gui.csvClears.get(), gui.maxNew.get(), gui.maxNewWhen, gui.replacedPlayers.get(),
                    teammates, teamTurns, lifeMismatch, teamLife, hordeRoom, hordeSeen, fixtureResult,
                    why.isEmpty() ? "-" : why);
            if (!gui.blankSeen.isEmpty()) {
                System.out.println("[invitado] cartas en gris: " + gui.blankSeen);
            }
            System.out.flush();
            if (guest != null) {
                guest.close();
            }
        }
    }

    private static void sendChatFixture(final NeoLobby.Guest guest, final BufferedReader control,
                                        final String username, final boolean ready) throws IOException {
        final String stage = ready ? "unmuted" : "muted";
        if (!("chat-" + stage).equals(control.readLine())) {
            throw new IllegalStateException("Unexpected chat fixture control response.");
        }
        guest.getClient().send(new MessageEvent(username, "cloud-fixture-" + stage));
        guest.send(UpdateLobbyPlayerEvent.isReadyUpdate(ready));
    }

    private static Deck fixtureDeck(final int seat, final boolean constructed) {
        if (!constructed) {
            return DedicatedCommanderCheck.fixtureDeck(seat);
        }
        final Deck deck = new Deck("Constructed fixture " + seat);
        final PaperCard plains = FModel.getMagicDb().getCommonCards().getCard("Plains");
        if (plains == null) {
            throw new IllegalStateException("The Constructed fixture needs Plains.");
        }
        deck.getMain().add(plains, 60);
        return deck;
    }

    private static final class LimitedFixture implements IDraftEventHandler {
        private final int seat;
        private final boolean draft;
        private final BufferedReader control;
        private final LinkedBlockingQueue<Pack> packs = new LinkedBlockingQueue<>();
        private final AtomicReference<Deck> pool = new AtomicReference<>();
        private final AtomicInteger poolsReceived = new AtomicInteger();
        private final AtomicInteger autoPicks = new AtomicInteger();
        private volatile int draftSeat = -1;

        private record Pack(int seat, List<PaperCard> cards, int pack, int pick, int seconds) {}

        LimitedFixture(final int seat, final boolean draft, final BufferedReader control) {
            this.seat = seat;
            this.draft = draft;
            this.control = control;
        }

        void build(final NeoLobby.Guest guest, final ClientGameLobby lobby) throws InterruptedException, IOException {
            guest.getClient().setDraftHandler(this);
            guest.send(UpdateLobbyPlayerEvent.isReadyUpdate(true));
            System.out.println("CLOUD_LIMITED_GATHERING");
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            int manualPicks = 0;
            boolean waitedForTimer = false;
            boolean draftResumed = false;
            Pack interruptedPack = null;
            while (pool.get() == null && System.nanoTime() < deadline) {
                final Pack pack = packs.poll(200, TimeUnit.MILLISECONDS);
                if (pack == null) {
                    continue;
                }
                if (draftSeat < 0) {
                    draftSeat = pack.seat();
                }
                if (!draft || draftSeat < 0 || draftSeat > 1 || pack.seat() != draftSeat
                        || pack.cards().isEmpty() || pack.seconds() != 15) {
                    throw new IllegalStateException("Unexpected draft pack for guest " + seat + ": draftSeat="
                            + pack.seat() + ", cards=" + pack.cards().size() + ", timer=" + pack.seconds());
                }
                if (seat == 1 && !draftResumed) {
                    if (interruptedPack == null) {
                        interruptedPack = pack;
                        guest.disconnectTransportForTest();
                        continue;
                    }
                    if (!pack.equals(interruptedPack) || !lobby.mayEdit(seat)) {
                        throw new IllegalStateException("Draft reconnect did not retain the pending private pack and seat.");
                    }
                    draftResumed = true;
                    System.out.printf(Locale.ROOT, "CLOUD_DRAFT_RESUMED seat=%d pack=%d pick=%d cards=%d%n",
                            pack.seat(), pack.pack(), pack.pick(), pack.cards().size());
                }
                if (seat == 1 && !waitedForTimer) {
                    waitedForTimer = true;
                    continue;
                }
                guest.getClient().send(new DraftPickEvent(draftSeat, pack.cards().get(0)));
                manualPicks++;
            }
            final Deck ownPool = pool.get();
            if (ownPool == null || poolsReceived.get() != 1 || (draft && manualPicks == 0)
                    || (draft && seat == 1 && (!draftResumed || autoPicks.get() == 0))) {
                throw new IllegalStateException("Missing private pool, draft picks, or server timer pick.");
            }

            final CardPool cards = ownPool.getAllCardsInASinglePool();
            final List<String> contents = new java.util.ArrayList<>();
            for (final var entry : cards) {
                contents.add(entry.getKey().toString() + ":" + entry.getValue());
            }
            contents.sort(String::compareTo);
            System.out.printf(Locale.ROOT, "CLOUD_LIMITED_POOL cards=%d distinct=%d picks=%d timer=%d seat=%d%n",
                    cards.countAll(), contents.hashCode(), manualPicks, autoPicks.get(), draftSeat);

            final Deck valid = limitedDeck(cards, false);
            if (seat == 0) {
                submit(guest, limitedDeck(cards, true));
                System.out.println("CLOUD_LIMITED_OUT_OF_POOL");
                expectInput("legal");
            }
            submit(guest, valid);
            System.out.println("CLOUD_LIMITED_READY");
            expectInput("verify-private");
            for (int index = 0; index < lobby.getNumberOfSlots(); index++) {
                if (index != seat && lobby.getSlot(index).getDeck() != null) {
                    throw new IllegalStateException("Another player's deck was visible to this guest.");
                }
            }
            if (poolsReceived.get() != 1) {
                throw new IllegalStateException("More than one private pool was sent to this guest.");
            }
            System.out.println("CLOUD_LIMITED_PRIVATE");
        }

        private static void submit(final NeoLobby.Guest guest, final Deck deck) {
            NeoLobby.deckEvents(deck).forEach(guest::send);
            guest.send(UpdateLobbyPlayerEvent.isReadyUpdate(true));
        }

        private void expectInput(final String expected) throws IOException {
            if (!expected.equals(control.readLine())) {
                throw new IllegalStateException("Unexpected limited fixture control response.");
            }
        }

        private static Deck limitedDeck(final CardPool pool, final boolean outside) {
            final var database = FModel.getMagicDb().getCommonCards();
            final PaperCard plains = database.getCard("Plains");
            PaperCard spell = null;
            if (outside) {
                for (final String name : List.of("Sun Titan", "Serra Angel", "Swords to Plowshares")) {
                    final PaperCard candidate = database.getCard(name);
                    if (candidate != null && !pool.contains(candidate)) {
                        spell = candidate;
                        break;
                    }
                }
            } else {
                for (final var entry : pool) {
                    if (!entry.getKey().getRules().getType().isBasicLand()) {
                        spell = entry.getKey();
                        break;
                    }
                }
            }
            if (plains == null || spell == null) {
                throw new IllegalStateException("Could not construct a 40-card limited fixture deck.");
            }
            final Deck deck = new Deck(outside ? "Out-of-pool fixture" : "In-pool fixture");
            deck.getMain().add(plains, 39);
            deck.getMain().add(spell, 1);
            return deck;
        }

        @Override
        public void draftPackArrived(final int index, final List<PaperCard> cards,
                                     final int pack, final int pick, final int seconds) {
            packs.add(new Pack(index, cards, pack, pick, seconds));
        }

        @Override
        public void draftSeatPicked(final int index, final int[] depths) {}

        @Override
        public void draftAutoPicked(final int index, final PaperCard card, final int pack, final int pick) {
            if (index == draftSeat) {
                autoPicks.incrementAndGet();
            }
        }

        @Override
        public void receiveEventPool(final String eventId, final Deck deck) {
            poolsReceived.incrementAndGet();
            pool.compareAndSet(null, deck);
        }
    }

    private static Supplier<String> testTickets(final BufferedReader input) {
        final String ticket = System.getenv("NEO_CLOUD_TEST_TICKET");
        if (ticket == null || ticket.isBlank()) {
            throw new IllegalStateException("Cloud fixture needs its initial ticket.");
        }
        final AtomicReference<String> initial = new AtomicReference<>(ticket);
        return () -> {
            final String first = initial.getAndSet(null);
            if (first != null) {
                return first;
            }
            System.out.println("CLOUD_REQUEST_TICKET");
            try {
                final String next = input.readLine();
                if (next == null || next.isBlank()) {
                    throw new IllegalStateException("Cloud fixture did not receive a reconnect ticket.");
                }
                return next;
            } catch (final IOException e) {
                throw new UncheckedIOException("Cloud fixture could not read a reconnect ticket.", e);
            }
        };
    }

    // Two-Headed Giant visto desde el invitado (05-12-2026): lo que su mesa
    // necesita para saber que el turno de su companyero es el suyo
    // (NeoMatchUI.isMyTurn mira sharesTeamWith, que viaja por el cable).
    private static int teammates;
    private static int teamTurns;
    private static int lifeMismatch;
    private static int teamLife = -1;
    /** La Horda de la sala que le ha dicho el anfitrion, y cuantas Hordas ve en su mesa. */
    private static volatile String hordeRoom = "-";
    private static int hordeSeen;

    private static void sampleTeam(final CountingUi gui) {
        final forge.game.GameView gv = gui.getGameView();
        final PlayerView me = gui.liveSeat();
        if (gv == null || me == null || gv.getPlayers() == null || gv.isGameOver()) {
            return;
        }
        int mates = 0;
        for (final PlayerView p : gv.getPlayers()) {
            if (p != null && p.getId() != me.getId() && me.sharesTeamWith(p)) {
                mates++;
                if (p.getLife() != me.getLife()) {
                    lifeMismatch++;
                }
                if (teamLife < 0) {
                    teamLife = me.getLife();
                }
            }
        }
        teammates = Math.max(teammates, mates);
        int hordes = 0;
        for (final PlayerView p : gv.getPlayers()) {
            if (forge.neo.horde.HordeFace.isHorde(p)) {
                hordes++;
            }
        }
        hordeSeen = Math.max(hordeSeen, hordes);
        final PlayerView turn = gv.getPlayerTurn();
        if (turn != null && turn.getId() != me.getId() && me.sharesTeamWith(turn)) {
            teamTurns++;
        }
    }

    /** Cualquier otro jugador de la mesa, para comparar los nombres. */
    private static PlayerView otherThan(final CountingUi gui, final PlayerView me) {
        if (gui.getGameView() == null || gui.getGameView().getPlayers() == null) {
            return null;
        }
        for (final PlayerView p : gui.getGameView().getPlayers()) {
            if (p != null && (me == null || p.getId() != me.getId())) {
                return p;
            }
        }
        return null;
    }

    /** El modo del {@code --format=X}, o Commander. Igual que el del anfitrion. */
    private static NeoFormat formatArg(final String[] args) {
        final String wanted = arg(args, "--format", null);
        if (wanted != null && !wanted.isBlank()) {
            for (final NeoFormat f : NeoLobby.FORMATS) {
                if (f.name().equalsIgnoreCase(wanted.trim())) {
                    return f;
                }
            }
        }
        return NeoFormat.COMMANDER;
    }

    /** Por nombre exacto; si no, el primero que haya. */
    private static Deck findDeck(final NeoFormat format, final String name) {
        final List<Deck> decks = format.decks();
        if (decks.isEmpty()) {
            return null;
        }
        if (name == null) {
            return decks.get(0);
        }
        for (final Deck d : decks) {
            if (name.equals(d.getName())) {
                return d;
            }
        }
        return null;
    }

    private static String arg(final String[] args, final String key, final String fallback) {
        for (final String a : args) {
            if (a.startsWith(key + "=")) {
                return a.substring(key.length() + 1);
            }
        }
        return fallback;
    }

    private static int intArg(final String[] args, final String key, final int fallback) {
        final String v = arg(args, key, null);
        if (v == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (final NumberFormatException e) {
            return fallback;
        }
    }
}
