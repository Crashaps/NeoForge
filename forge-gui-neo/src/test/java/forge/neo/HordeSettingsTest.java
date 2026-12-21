package forge.neo;

import java.nio.file.Files;
import java.nio.file.Path;

import forge.neo.horde.HordeMode;
import forge.neo.horde.HordeSetupCodec;

/** Exercises the real preferences file using a separate profile. */
public final class HordeSettingsTest {
    private HordeSettingsTest() { }

    public static void main(final String[] args) throws Exception {
        final Path directory = Files.createTempDirectory("neo-horde-settings-");
        final Path preferences = directory.resolve("neo.properties");
        final String previous = System.getProperty("neo.settingsFile");
        System.setProperty("neo.settingsFile", preferences.toString());
        try {
            Files.writeString(preferences, """
                    horde.enabled=true
                    horde.health=LIFE
                    horde.deckSize.LIFE=200
                    horde.deckSize.DECK=100
                    """);
            NeoSettings.reload();
            final var zombie = new HordeMode.Setup(HordeMode.Health.LIFE, 200);
            require(NeoSettings.hordeSetup().equals(zombie), "legacy enabled profile keeps Zombie, health and size");
            require(NeoSettings.hordeSetup(HordeMode.Scenario.CLASSIC).equals(HordeMode.Setup.classic()),
                    "new Classic setup uses Standard");
            require(NeoSettings.hordeSetup(HordeMode.Scenario.ELDRAZI).equals(HordeMode.Setup.eldrazi()),
                    "new Eldrazi setup uses Standard");

            final var lifeSetup = zombie.withPreparationRounds(1).withRamp(HordeMode.Ramp.FAST)
                    .withHaste(HordeMode.Haste.GRANTED).withBlocking(HordeMode.Blocking.DISALLOW).withRemovalPercent(15);
            NeoSettings.setHordeSetup(lifeSetup);
            NeoSettings.selectZombieHordeHealth(HordeMode.Health.DECK);
            final var deckSetup = lifeSetup.withHealth(HordeMode.Health.DECK).withDeckSize(100);
            require(NeoSettings.hordeSetup().equals(deckSetup),
                    "switching to deck health restores its legacy size and preserves difficulty options");
            NeoSettings.selectZombieHordeHealth(HordeMode.Health.LIFE);
            require(NeoSettings.hordeSetup().equals(lifeSetup), "switching back restores the 200-card life deck");

            NeoSettings.selectZombieHordeHealth(HordeMode.Health.DECK);
            final var customZombie = deckSetup.withDeckSize(150);
            NeoSettings.setHordeSetup(customZombie);
            final var customClassic = HordeMode.Setup.classic().withSharedLife(40).withDeckSize(100);
            final var customEldrazi = HordeMode.Setup.eldrazi().withOpeningThreats(2).withBreachWave(2);
            NeoSettings.setHordeSetup(customClassic);
            NeoSettings.setHordeSetup(customEldrazi);
            require(NeoSettings.hordeScenario() == HordeMode.Scenario.ZOMBIE, "saving choices does not change the active mode");
            NeoSettings.setHordeScenario(HordeMode.Scenario.CLASSIC);
            NeoSettings.save();
            NeoSettings.reload();

            require(NeoSettings.hordeSetup().equals(customClassic), "Classic settings survive reloading preferences");
            require(NeoSettings.hordeSetup(HordeMode.Scenario.ZOMBIE).equals(customZombie),
                    "Zombie choices survive switching modes and reloading");
            NeoSettings.selectZombieHordeHealth(HordeMode.Health.LIFE);
            require(NeoSettings.hordeSetup(HordeMode.Scenario.ZOMBIE).equals(lifeSetup),
                    "Life size survives saving a different size for Deck health");
            NeoSettings.selectZombieHordeHealth(HordeMode.Health.DECK);
            require(NeoSettings.hordeSetup(HordeMode.Scenario.ZOMBIE).equals(customZombie),
                    "the latest Deck size takes priority over the legacy migration value");
            require("100".equals(NeoSettings.get("horde.deckSize.DECK", null))
                    && "200".equals(NeoSettings.get("horde.deckSize.LIFE", null))
                    && "LIFE".equals(NeoSettings.get("horde.health", null)), "legacy preferences remain intact");
            require(NeoSettings.hordeSetup(HordeMode.Scenario.ELDRAZI).equals(customEldrazi),
                    "Eldrazi choices survive reloading preferences independently");
            NeoSettings.setHordeScenario(null);
            NeoSettings.setHordeScenario(HordeMode.Scenario.ELDRAZI);
            require(NeoSettings.hordeSetup().equals(customEldrazi), "turning Horde off preserves each mode's setup");

            NeoSettings.set("horde.setup.ELDRAZI", "invalid");
            require(NeoSettings.hordeSetup().equals(HordeMode.Setup.eldrazi()), "invalid values fall back to Standard");
            require(NeoSettings.hordeSetup(HordeMode.Scenario.CLASSIC).equals(customClassic),
                    "invalid values do not affect other mode settings");

            checkFirstSwitch(preferences);
            System.out.println("PASS Horde preferences migrate legacy values and restore each mode's choices");
        } finally {
            if (previous == null) { System.clearProperty("neo.settingsFile"); }
            else { System.setProperty("neo.settingsFile", previous); }
            Files.deleteIfExists(preferences);
            Files.deleteIfExists(directory);
        }
    }

    private static void checkFirstSwitch(final Path preferences) throws Exception {
        final var firstDeck = new HordeMode.Setup(HordeMode.Health.DECK, 200);
        Files.writeString(preferences, "horde.enabled=true\nhorde.setup.ZOMBIE="
                + HordeSetupCodec.encode(firstDeck) + "\n");
        NeoSettings.reload();
        final var firstLife = firstDeck.withHealth(HordeMode.Health.LIFE);
        NeoSettings.selectZombieHordeHealth(HordeMode.Health.LIFE);
        require(NeoSettings.hordeSetup().equals(firstLife),
                "the first switch to a health model with no saved size carries the current size");
        final var smallerLife = firstLife.withDeckSize(100);
        NeoSettings.setHordeSetup(smallerLife);
        NeoSettings.selectZombieHordeHealth(HordeMode.Health.DECK);
        require(NeoSettings.hordeSetup().equals(firstDeck),
                "switching away from a setup with no per-health history remembers its size");

        NeoSettings.setHordeSetup(firstLife);
        require(NeoSettings.hordeSetup().equals(firstLife),
                "saving a complete setup honors the explicit size even when only health differs");
    }

    private static void require(final boolean condition, final String description) {
        if (!condition) { throw new AssertionError(description); }
    }
}
