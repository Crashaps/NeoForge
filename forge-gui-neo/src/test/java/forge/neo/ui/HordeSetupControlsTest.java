package forge.neo.ui;

import forge.gui.GuiBase;
import forge.neo.NeoText;
import forge.neo.horde.HordeMode.Health;
import forge.neo.horde.HordeMode.Preset;
import forge.neo.horde.HordeMode.Scenario;
import forge.neo.horde.HordeMode.Setup;
import forge.neo.platform.ConsoleUiDispatcher;
import forge.neo.platform.NeoGuiBase;
import javafx.application.Platform;
import javafx.css.PseudoClass;
import javafx.event.Event;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Exercises the shared controls in an offscreen scene with NeoForge's stylesheet. */
public final class HordeSetupControlsTest {
    public static void main(final String[] args) throws Exception {
        GuiBase.setInterface(new NeoGuiBase(new ConsoleUiDispatcher()));
        Platform.startup(() -> { });
        try {
            final FutureTask<Void> check = new FutureTask<>(() -> {
                verifyControls();
                return null;
            });
            Platform.runLater(check);
            check.get(15, TimeUnit.SECONDS);
        } finally {
            Platform.exit();
        }
    }

    private static void verifyControls() {
        final List<Scenario> selectedModes = new ArrayList<>();
        final List<Setup> changes = new ArrayList<>();
        final var editor = new HordeSetupControls(true, selectedModes::add, changes::add);
        final Button neighbor = new Button("Commander");
        neighbor.getStyleClass().add("segment");
        neighbor.setMinWidth(Region.USE_PREF_SIZE);
        final var parent = new VBox(neighbor, editor);
        attach(parent, 320, 1.0);
        final Setup standard = Setup.forPreset(Scenario.ZOMBIE, Health.DECK, Preset.STANDARD);
        final Setup applied = Setup.forPreset(Scenario.ZOMBIE, Health.DECK, Preset.HARD);
        editor.refresh(standard, true, true, false);
        layout(parent);

        final Button zombie = button(editor, "horde.title");
        final Button classic = button(editor, "horde.classic");
        final Button hard = button(editor, "horde.settings.hard");
        final PseudoClass selected = PseudoClass.getPseudoClass("selected");
        require(classic.getBackground().getFills().equals(neighbor.getBackground().getFills())
                && classic.getBorder().getStrokes().equals(neighbor.getBorder().getStrokes())
                && classic.getTextFill().equals(neighbor.getTextFill())
                && classic.getPadding().equals(neighbor.getPadding()), "unselected Horde controls use neighboring styling");
        neighbor.pseudoClassStateChanged(selected, true);
        layout(parent);
        require(zombie.getBackground().getFills().equals(neighbor.getBackground().getFills())
                && zombie.getTextFill().equals(neighbor.getTextFill()), "selected mode uses neighboring styling");
        require(hard.getMinWidth() == Region.USE_PREF_SIZE && hard.isFocusTraversable(),
                "presets keep their label width and accept keyboard focus");

        key(hard, KeyEvent.KEY_PRESSED);
        key(hard, KeyEvent.KEY_RELEASED);
        require(changes.isEmpty() && button(editor, "horde.settings.apply").getParent().getParent().isVisible(),
                "keyboard opens preset preview without changing the setup");
        require(findLabel(editor, "horde.settings.preview", "horde.cardCount", applied.deckSize()),
                "preset preview includes effective deck size");
        button(editor, "horde.settings.apply").fire();
        require(changes.equals(List.of(applied)), "applying a preset submits the complete setup once");
        editor.refresh(applied, true, true, false);
        require(hard.getPseudoClassStates().contains(selected), "applied preset is selected");

        final Button advanced = button(editor, "horde.settings.options");
        advanced.fire();
        layout(parent);
        final ComboBox<?> removal = choice(editor, "horde.settings.removal");
        removal.getSelectionModel().select(1);
        final Setup custom = applied.withRemovalPercent(15);
        require(changes.equals(List.of(applied, custom)), "editing one field submits one independent update");
        editor.refresh(custom, true, true, false);
        require(findLabel(editor, "horde.settings.summary", "horde.settings.custom"),
                "edited setup is identified as Custom");
        attachAtScale(parent, 1.35);
        for (final Button button : List.of(zombie, classic, hard, advanced)) {
            require(button.getWidth() >= button.prefWidth(-1) && button.getLayoutX() + button.getWidth() <= 321,
                    "selector retains its full label at narrow width and larger scale: " + button.getText());
        }

        classic.fire();
        require(selectedModes.equals(List.of(Scenario.CLASSIC)), "mode buttons select the appropriate scenario");
        editor.refresh(Setup.classic(), true, true, false);
        layout(parent);
        require(choice(editor, "horde.classic.sharedLife").getItems().size() == 3,
                "Classic shows its shared life controls");
        require(editor.lookupAll(".caption").stream().filter(Label.class::isInstance).map(Label.class::cast)
                .noneMatch(l -> l.getText().equals(NeoText.get("horde.settings.removal"))),
                "Classic omits Zombie Apocalypse options");
        editor.refresh(Setup.eldrazi(), false, false, false);
        neighbor.setDisable(true);
        layout(parent);
        require(button(editor, "horde.eldrazi").isDisabled() && hard.isDisabled()
                && choice(editor, "horde.settings.breach").isDisabled(), "active lobby match disables all editing");
        require(button(editor, "horde.eldrazi").getOpacity() == neighbor.getOpacity(),
                "disabled Horde button has the neighboring disabled style");

        final var guest = new HordeSetupControls(false, selectedModes::add, changes::add);
        attach(new VBox(guest), 320, 1.0);
        guest.refresh(custom, false, false, false);
        layout((VBox) guest.getParent());
        require(guest.lookupAll(".button").isEmpty() && guest.lookupAll(".combo-box").isEmpty()
                && findLabel(guest, "horde.settings.summary", "horde.settings.custom"),
                "guests get the effective rules in a read-only summary");
        System.out.println("PASS Horde preset preview, independent edits, offscreen CSS, keyboard and guest view");
    }

    private static void attach(final VBox parent, final int width, final double scale) {
        final Scene scene = new Scene(parent, width, 860);
        scene.getStylesheets().add(HordeSetupControlsTest.class.getResource("/forge/neo/neo.css").toExternalForm());
        attachAtScale(parent, scale);
    }

    private static void attachAtScale(final VBox parent, final double scale) {
        UiScale.setOverride(scale);
        parent.setStyle(UiScale.rootStyle(1080));
        parent.resize(parent.getScene().getWidth(), 860);
        layout(parent);
    }

    private static void layout(final VBox parent) {
        parent.applyCss();
        parent.layout();
    }

    private static Button button(final Region root, final String key) {
        return root.lookupAll(".button").stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(button -> button.getText().equals(NeoText.get(key))).findFirst().orElseThrow();
    }

    private static ComboBox<?> choice(final Region root, final String key) {
        return root.lookupAll(".caption").stream().filter(Label.class::isInstance).map(Label.class::cast)
                .filter(label -> label.getText().equals(NeoText.get(key))).map(Label::getLabelFor)
                .filter(ComboBox.class::isInstance).map(node -> (ComboBox<?>) node).findFirst().orElseThrow();
    }

    private static boolean findLabel(final Region root, final String format, final String key, final Object... args) {
        final String prefix = NeoText.get(format).split("\\{")[0].strip();
        final String text = NeoText.get(key, args);
        return root.lookupAll(".label").stream().filter(Label.class::isInstance).map(Label.class::cast)
                .anyMatch(label -> label.getText().startsWith(prefix) && label.getText().contains(text));
    }

    private static void key(final Button button, final javafx.event.EventType<KeyEvent> type) {
        Event.fireEvent(button, new KeyEvent(type, " ", " ", KeyCode.SPACE, false, false, false, false));
    }

    private static void require(final boolean condition, final String message) {
        if (!condition) { throw new AssertionError(message); }
    }
}
