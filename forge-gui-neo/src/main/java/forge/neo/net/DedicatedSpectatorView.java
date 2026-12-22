package forge.neo.net;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import forge.game.GameView;
import forge.game.card.CardView;
import forge.game.player.PlayerView;
import forge.game.zone.ZoneType;

/** An explicit projection of public game information for browser spectators. */
final class DedicatedSpectatorView {
    private static final int MAX_LISTED_PERMANENTS = 32;
    private static final int MAX_NAME_CODE_POINTS = 64;

    private DedicatedSpectatorView() {}

    static JsonObject project(final GameView view) {
        final JsonObject board = new JsonObject();
        board.addProperty("started", view != null);
        final JsonArray players = new JsonArray();
        board.add("players", players);
        if (view == null) {
            return board;
        }
        board.addProperty("turn", view.getTurn());
        if (view.getPhase() != null) {
            board.addProperty("phase", view.getPhase().name());
        }
        board.addProperty("finished", view.isGameOver());
        board.addProperty("stackCount", view.getStack() == null ? 0 : view.getStack().size());
        if (view.getPlayers() != null) {
            for (final PlayerView player : view.getPlayers()) {
                players.add(playerBoard(player));
            }
        }
        return board;
    }

    private static JsonObject playerBoard(final PlayerView player) {
        final JsonObject result = new JsonObject();
        result.addProperty("name", boundedName(player.getName()));
        result.addProperty("life", player.getLife());
        result.addProperty("handCount", player.getZoneSize(ZoneType.Hand));
        result.addProperty("libraryCount", player.getZoneSize(ZoneType.Library));
        result.addProperty("graveyardCount", player.getZoneSize(ZoneType.Graveyard));
        result.addProperty("battlefieldCount", player.getZoneSize(ZoneType.Battlefield));
        final JsonArray listed = new JsonArray();
        result.add("battlefield", listed);
        if (player.getBattlefield() != null) {
            for (final CardView permanent : player.getBattlefield()) {
                if (listed.size() == MAX_LISTED_PERMANENTS) {
                    break;
                }
                final boolean wasFaceDown = permanent.isFaceDown();
                final CardView.CardStateView state = wasFaceDown ? null : permanent.getCurrentState();
                final boolean faceDown = wasFaceDown || permanent.isFaceDown();
                final JsonObject card = new JsonObject();
                card.addProperty("faceDown", faceDown);
                if (!faceDown && state != null) {
                    card.addProperty("name", boundedName(state.getName()));
                }
                listed.add(card);
            }
        }
        return result;
    }

    private static String boundedName(final String value) {
        if (value == null) {
            return "";
        }
        final int count = Math.min(MAX_NAME_CODE_POINTS, value.codePointCount(0, value.length()));
        return value.substring(0, value.offsetByCodePoints(0, count));
    }
}
