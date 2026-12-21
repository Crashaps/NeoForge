package forge.neo.ui;

import forge.neo.NeoText;
import forge.neo.horde.HordeMode;
import forge.neo.horde.HordeMode.Blocking;
import forge.neo.horde.HordeMode.Haste;
import forge.neo.horde.HordeMode.Health;
import forge.neo.horde.HordeMode.Preset;
import forge.neo.horde.HordeMode.Ramp;
import forge.neo.horde.HordeMode.Scenario;
import forge.neo.horde.HordeMode.Setup;
import javafx.css.PseudoClass;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.util.StringConverter;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/** Shared controls for the local setup and for the host of a private lobby. */
final class HordeSetupControls extends VBox {
    private static final PseudoClass SELECTED = PseudoClass.getPseudoClass("selected");
    private static final List<Preset> PRESETS = List.of(Preset.STANDARD, Preset.HARD, Preset.EXPERT);

    private final boolean editor;
    private final Consumer<Setup> changeSetup;
    private final Button off = segment(NeoText.get("horde.off"));
    private final EnumMap<Scenario, Button> modes = new EnumMap<>(Scenario.class);
    private final EnumMap<Preset, Button> presets = new EnumMap<>(Preset.class);
    private final Label summary = note();
    private final Label previewText = note();
    private final FlowPane options = row();
    private final VBox preview = new VBox(4);
    private final VBox edit = new VBox(4);
    private final Button advanced = segment(NeoText.get("horde.settings.options"));
    private final List<Consumer<Setup>> refreshChoices = new ArrayList<>();
    private Setup current;
    private Setup pendingPreset;
    private Scenario optionsScenario;
    private boolean updatingChoices;

    HordeSetupControls(final boolean editor, final Consumer<Scenario> changeMode, final Consumer<Setup> changeSetup) {
        super(4);
        this.editor = editor;
        this.changeSetup = changeSetup;
        setAlignment(Pos.TOP_LEFT);
        setMinWidth(0);
        final Label title = caption("horde.mode");
        if (!editor) {
            getChildren().addAll(title, summary);
            return;
        }

        final FlowPane modeRow = row();
        off.setOnAction(e -> changeMode.accept(null));
        modeRow.getChildren().add(off);
        for (final Scenario scenario : List.of(Scenario.ZOMBIE, Scenario.CLASSIC, Scenario.ELDRAZI)) {
            final Button button = segment(modeTitle(scenario));
            button.setTooltip(new Tooltip(NeoText.get(switch (scenario) {
                case ZOMBIE -> "horde.settings.help.zombie";
                case CLASSIC -> "horde.settings.help.classic";
                case ELDRAZI -> "horde.settings.help.eldrazi";
            })));
            button.setOnAction(e -> changeMode.accept(scenario));
            modes.put(scenario, button);
            modeRow.getChildren().add(button);
        }

        final FlowPane presetRow = row();
        for (final Preset preset : PRESETS) {
            final Button button = segment(presetTitle(preset));
            button.setOnAction(e -> showPreview(Setup.forPreset(current.scenario(), current.health(), preset)));
            presets.put(preset, button);
            presetRow.getChildren().add(button);
        }
        final Button apply = new Button(NeoText.get("horde.settings.apply"));
        apply.getStyleClass().add("btn-primary");
        apply.setMinWidth(Region.USE_PREF_SIZE);
        apply.setOnAction(e -> {
            final Setup chosen = pendingPreset;
            hidePreview();
            if (chosen != null && !chosen.equals(current)) { changeSetup.accept(chosen); }
        });
        final Button cancel = segment(NeoText.get("common.cancel"));
        cancel.setOnAction(e -> hidePreview());
        final FlowPane previewActions = row();
        previewActions.getChildren().addAll(apply, cancel);
        preview.getChildren().addAll(previewText, previewActions);
        hidePreview();

        present(options, false);
        advanced.setOnAction(e -> {
            final boolean expanded = !options.isVisible();
            present(options, expanded);
            advanced.pseudoClassStateChanged(SELECTED, expanded);
            advanced.setAccessibleHelp(NeoText.get(expanded
                    ? "horde.settings.collapse" : "horde.settings.expand"));
        });
        advanced.setAccessibleHelp(NeoText.get("horde.settings.expand"));
        edit.getChildren().addAll(presetRow, preview, advanced, options);
        getChildren().addAll(title, modeRow, summary, edit);
    }

    void refresh(final Setup setup, final boolean maySelectMode, final boolean mayTurnOff, final boolean incompatible) {
        if (!Objects.equals(current, setup) || !maySelectMode) { hidePreview(); }
        current = setup;
        final String text = setup == null ? incompatible ? NeoText.get("horde.lobby.update") : ""
                : NeoText.get("horde.settings.summary", modeTitle(setup.scenario()), describe(setup));
        summary.setText(text);
        present(summary, !text.isEmpty());
        present(this, editor || !text.isEmpty());
        if (!editor) { return; }

        off.setDisable(!mayTurnOff);
        off.pseudoClassStateChanged(SELECTED, setup == null && !incompatible);
        for (final var entry : modes.entrySet()) {
            entry.getValue().setDisable(!maySelectMode);
            entry.getValue().pseudoClassStateChanged(SELECTED, setup != null && entry.getKey() == setup.scenario());
        }
        present(edit, setup != null);
        edit.setDisable(setup == null || !maySelectMode);
        if (setup == null) { return; }

        for (final var entry : presets.entrySet()) {
            entry.getValue().pseudoClassStateChanged(SELECTED, entry.getKey() == setup.preset());
        }
        if (optionsScenario != setup.scenario()) {
            optionsScenario = setup.scenario();
            buildOptions();
        }
        updatingChoices = true;
        try {
            for (final var update : refreshChoices) { update.accept(setup); }
        } finally {
            updatingChoices = false;
        }
    }

    private void showPreview(final Setup candidate) {
        pendingPreset = candidate;
        previewText.setText(NeoText.get("horde.settings.preview", describe(candidate)));
        present(preview, true);
    }

    private void hidePreview() {
        pendingPreset = null;
        present(preview, false);
    }

    private void buildOptions() {
        options.getChildren().clear();
        refreshChoices.clear();
        if (optionsScenario == Scenario.ZOMBIE) {
            addChoice("home.horde.health", List.of(Health.values()), HordeSetupControls::healthTitle,
                    Setup::health, Setup::withHealth);
        }
        addChoice("horde.deckSize", HordeMode.deckSizes(optionsScenario), Object::toString,
                Setup::deckSize, Setup::withDeckSize);
        addChoice("horde.settings.preparation", List.of(0, 1, 2, 3), Object::toString,
                Setup::preparationRounds, Setup::withPreparationRounds);
        addChoice("horde.settings.haste", List.of(Haste.values()), HordeSetupControls::hasteTitle,
                Setup::haste, Setup::withHaste);
        addChoice("horde.settings.blocking", List.of(Blocking.values()), HordeSetupControls::blockingTitle,
                Setup::blocking, Setup::withBlocking);
        switch (optionsScenario) {
            case ZOMBIE -> {
                addChoice("horde.settings.ramp", List.of(Ramp.values()), HordeSetupControls::rampTitle,
                        Setup::ramp, Setup::withRamp);
                addChoice("horde.settings.removal", List.of(10, 15, 20), HordeSetupControls::percent,
                        Setup::removalPercent, Setup::withRemovalPercent);
            }
            case CLASSIC -> addChoice("horde.classic.sharedLife", List.of(60, 50, 40), Object::toString,
                    Setup::sharedLife, Setup::withSharedLife);
            case ELDRAZI -> {
                addChoice("horde.settings.openingThreats", List.of(1, 2), Object::toString,
                        Setup::openingThreats, Setup::withOpeningThreats);
                addChoice("horde.settings.breach", List.of(0, 2, 1), HordeSetupControls::breachTitle,
                        Setup::breachWave, Setup::withBreachWave);
            }
        }
    }

    private <T> void addChoice(final String key, final List<T> values, final Function<T, String> title,
                               final Function<Setup, T> read, final BiFunction<Setup, T, Setup> change) {
        final ComboBox<T> box = new ComboBox<>();
        box.getItems().setAll(values);
        box.getStyleClass().add("team-combo");
        box.setMinWidth(Region.USE_PREF_SIZE);
        box.setConverter(new StringConverter<>() {
            @Override public String toString(final T value) { return value == null ? "" : title.apply(value); }
            @Override public T fromString(final String value) { return null; }
        });
        box.valueProperty().addListener((property, before, value) -> {
            if (!updatingChoices && value != null && current != null && !Objects.equals(read.apply(current), value)) {
                changeSetup.accept(change.apply(current, value));
            }
        });
        final Label label = caption(key);
        label.setLabelFor(box);
        label.setWrapText(true);
        label.setMaxWidth(UiScale.px(240));
        options.getChildren().add(new VBox(3, label, box));
        refreshChoices.add(setup -> box.setValue(read.apply(setup)));
    }

    static String modeTitle(final Scenario scenario) {
        return NeoText.get(switch (scenario) {
            case ZOMBIE -> "horde.title";
            case CLASSIC -> "horde.classic";
            case ELDRAZI -> "horde.eldrazi";
        });
    }

    static String presetTitle(final Preset preset) {
        return NeoText.get(switch (preset) {
            case STANDARD -> "horde.settings.standard";
            case HARD -> "horde.settings.hard";
            case EXPERT -> "horde.settings.expert";
            case CUSTOM -> "horde.settings.custom";
        });
    }

    static String describe(final Setup setup) {
        final List<String> values = new ArrayList<>();
        values.add(presetTitle(setup.preset()));
        values.add(NeoText.get("horde.cardCount", setup.deckSize()));
        values.add(NeoText.get(setup.scenario() == Scenario.CLASSIC
                ? "horde.settings.sharedPrepCount" : "horde.settings.prepCount", setup.preparationRounds()));
        values.add(setting("horde.settings.haste", setup.haste() == Haste.DEFAULT
                ? NeoText.get(setup.scenario() == Scenario.CLASSIC
                    ? "horde.settings.haste.zombies" : "horde.settings.haste.off")
                : hasteTitle(setup.haste())));
        values.add(setting("horde.settings.blocking", setup.blocking() == Blocking.DEFAULT
                ? NeoText.get(setup.scenario() == Scenario.CLASSIC
                    ? "horde.settings.blocking.noZombie" : "horde.settings.blocking.allow")
                : blockingTitle(setup.blocking())));
        switch (setup.scenario()) {
            case ZOMBIE -> {
                values.add(healthTitle(setup.health()));
                values.add(rampTitle(setup.ramp()));
                values.add(setting("horde.settings.removal", percent(setup.removalPercent())));
            }
            case CLASSIC -> values.add(NeoText.get("horde.classic.sharedLifeCount", setup.sharedLife()));
            case ELDRAZI -> {
                values.add(setting("horde.settings.openingThreats", Integer.toString(setup.openingThreats())));
                values.add(setting("horde.settings.breach", breachTitle(setup.breachWave())));
            }
        }
        return String.join(" · ", values);
    }

    private static String setting(final String key, final String value) {
        return NeoText.get("horde.settings.value", NeoText.get(key), value);
    }

    private static String healthTitle(final Health health) {
        return NeoText.get(health == Health.DECK ? "horde.health.deck" : "horde.health.life");
    }

    private static String hasteTitle(final Haste haste) {
        return NeoText.get(switch (haste) {
            case DEFAULT -> "horde.settings.default";
            case GRANTED -> "horde.settings.haste.granted";
            case OFF -> "horde.settings.haste.off";
        });
    }

    private static String blockingTitle(final Blocking blocking) {
        return NeoText.get(switch (blocking) {
            case DEFAULT -> "horde.settings.default";
            case ALLOW -> "horde.settings.blocking.allow";
            case DISALLOW -> "horde.settings.blocking.disallow";
        });
    }

    private static String rampTitle(final Ramp ramp) {
        return NeoText.get(switch (ramp) {
            case CURRENT -> "horde.settings.ramp.current";
            case FAST -> "horde.settings.ramp.fast";
            case D20 -> "horde.settings.ramp.d20";
        });
    }

    private static String breachTitle(final int wave) {
        return wave == 0 ? NeoText.get("horde.off") : NeoText.get("horde.settings.wave", wave);
    }

    private static String percent(final int value) {
        return NeoText.get("horde.settings.percent", value);
    }

    private static Button segment(final String text) {
        final Button button = new Button(text);
        button.getStyleClass().add("segment");
        button.setMinWidth(Region.USE_PREF_SIZE);
        return button;
    }

    private static Label caption(final String key) {
        final Label label = new Label(NeoText.get(key));
        label.getStyleClass().add("caption");
        return label;
    }

    private static Label note() {
        final Label label = new Label();
        label.getStyleClass().add("mode-tile-note");
        label.setWrapText(true);
        label.setMaxWidth(UiScale.px(435));
        label.setMinHeight(Region.USE_PREF_SIZE);
        return label;
    }

    private static FlowPane row() {
        final FlowPane row = new FlowPane(6, 4);
        row.setMinWidth(0);
        row.setPrefWrapLength(UiScale.px(350));
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    private static void present(final Region region, final boolean visible) {
        region.setVisible(visible);
        region.setManaged(visible);
    }
}
