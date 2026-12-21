package forge.neo.horde;

/** Stable Horde options shared by saved preferences and lobby announcements. */
public final class HordeSetupCodec {
    private static final String VERSION = "options1";

    private HordeSetupCodec() { }

    public static String encode(final HordeMode.Setup setup) {
        return String.join(":", VERSION, setup.scenario().name(), setup.health().name(),
                Integer.toString(setup.deckSize()), Integer.toString(setup.preparationRounds()),
                setup.haste().name(), setup.blocking().name(), setup.ramp().name(),
                Integer.toString(setup.removalPercent()), Integer.toString(setup.sharedLife()),
                Integer.toString(setup.openingThreats()), Integer.toString(setup.breachWave()));
    }

    public static HordeMode.Setup decode(final String encoded) {
        if (encoded == null) { return null; }
        final String[] fields = encoded.split(":", -1);
        if (fields.length != 12 || !VERSION.equals(fields[0])) { return null; }
        try {
            final var setup = new HordeMode.Setup(HordeMode.Health.valueOf(fields[2]), Integer.parseInt(fields[3]),
                    HordeMode.Scenario.valueOf(fields[1]), Integer.parseInt(fields[4]), HordeMode.Haste.valueOf(fields[5]),
                    HordeMode.Blocking.valueOf(fields[6]), HordeMode.Ramp.valueOf(fields[7]), Integer.parseInt(fields[8]),
                    Integer.parseInt(fields[9]), Integer.parseInt(fields[10]), Integer.parseInt(fields[11]));
            return encode(setup).equals(encoded) ? setup : null;
        } catch (final IllegalArgumentException e) {
            return null;
        }
    }
}
