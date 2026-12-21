package forge.neo.horde;

import forge.ai.simulation.GameCopier;
import forge.game.Game;
import forge.game.GameEntityCounterTable;
import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.keyword.Keyword;
import forge.game.phase.PhaseType;
import forge.game.replacement.ReplacementResult;
import forge.game.replacement.ReplacementType;
import forge.game.zone.ZoneType;
import forge.item.PaperCard;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Focused tests for effective rules behind presets and individual edits. */
final class HordeDifficultyTest {
    private static final String SCION = "Horde Eldrazi Scion";
    private static final String SPAWN = "Horde Eldrazi Spawn";
    private static final String BREACH = EldraziDecks.BREACH_MARKER;

    private HordeDifficultyTest() { }

    static void zombie() {
        presets();
        invalidValues();
        zombieComposition();
        separatePreparation(HordeMode.Setup.forPreset(
                HordeMode.Scenario.ZOMBIE, HordeMode.Health.DECK, HordeMode.Preset.STANDARD));
        diceRamp(HordeMode.Ramp.FAST, 8, 12, 20, 20);
        diceRamp(HordeMode.Ramp.D20, 20, 20);
        final var setup = new HordeMode.Setup(HordeMode.Health.DECK, 150);
        checkCombatOptions(setup, "Shambling Ghast", false, true);
        checkCombatOptions(setup.withHaste(HordeMode.Haste.GRANTED)
                .withBlocking(HordeMode.Blocking.DISALLOW), "Shambling Ghast", true, false);
        final var hasty = new HordeGameFixture(setup.withPreparationRounds(0).withHaste(HordeMode.Haste.GRANTED));
        hasty.horde.getZone(ZoneType.Library).setCards(List.of());
        hasty.add("Horde Zombie 1/1", 3, ZoneType.Library);
        hasty.add("Horde Zombie 1/1", 3, ZoneType.Library);
        hasty.activeMain(4);
        playEntry(hasty);
        final Card token = hasty.horde.getCreaturesInPlay().get(0);
        require(token.isToken() && CombatUtil.canAttack(token, hasty.player(0)),
                "a token created on the very first configured wave can attack immediately with granted haste");
        preparationAttacks(setup);
        copiedZombieWave(setup);
    }

    static void classic() {
        final var standard = HordeMode.Setup.classic();
        final var expanded = standard.withDeckSize(100);
        final var counts = quantities(expanded);
        require(HordeMode.deck(standard).getMain().countAll() == 75, "Classic Standard has 75 cards");
        require(HordeMode.deck(expanded).getMain().countAll() == 100
                && counts.get(ClassicHordeDeck.ZOMBIE) == 55 && counts.get(ClassicHordeDeck.GIANT) == 5,
                "expanded Classic contains the full 60-token, 40-spell pool");

        final var firstTurn = new HordeGameFixture(standard.withPreparationRounds(0));
        firstTurn.activeMain(2);
        require(!skipsTurn(firstTurn) && firstTurn.rules.nextAction() != null,
                "zero preparation allows Classic to play on its first scheduled turn");

        final var custom = new HordeGameFixture(expanded.withPreparationRounds(2).withSharedLife(50));
        require(custom.player(0).getSharedTeam().size() == 3 && custom.player(2).getLife() == 50,
                "the selected starting life belongs to a shared three-player pool");
        custom.player(1).loseLife(7, false, false, null);
        require(custom.player(0).getLife() == 43 && custom.player(1).getLife() == 43 && custom.player(2).getLife() == 43,
                "life loss from one survivor applies once to the configured shared pool");
        cleanup(custom, 0, 1);
        cleanup(custom, 1, 1);
        require(!custom.rules.isActive() && skipsTurn(custom), "one shared turn cannot count twice");
        final HordeRules coldCopy = copiedRules(custom);
        require(!coldCopy.isActive(), "a Classic copy made during preparation retains the unfinished count");
        cleanup(custom, 0, 2);
        custom.activeMain(3);
        require(!skipsTurn(custom) && custom.rules.nextAction() != null,
                "exactly two shared turns end the customized grace period");
        require(copiedRules(custom).isActive() && !coldCopy.isActive(),
                "separate Classic copies carry their respective preparation progress");
        checkCombatOptions(standard, "Shambling Ghast", true, false);
        checkCombatOptions(standard.withHaste(HordeMode.Haste.OFF)
                .withBlocking(HordeMode.Blocking.ALLOW), "Shambling Ghast", false, true);
        copiedClassicWave(standard);
        System.out.println("PASS Classic difficulty deck size, shared life, preparation and combat options");
    }

    static void eldrazi() {
        final var standard = HordeMode.Setup.eldrazi();
        final var base = quantities(standard);
        require(base.get(SCION) == 28 && base.get(SPAWN) == 8 && base.get(BREACH) == 3,
                "Standard Eldrazi retains the original main deck");
        for (int size : HordeMode.deckSizes(HordeMode.Scenario.ELDRAZI)) {
            final var setup = standard.withDeckSize(size);
            final var counts = quantities(setup);
            require(HordeMode.deck(setup).getMain().countAll() == size && counts.get(BREACH) == 3,
                    "every Eldrazi size has the exact count and three Breach markers");
            if (size > 60) {
                require(counts.get(SCION) > 28 && counts.get(SPAWN) > 8
                        && size - counts.get(SCION) - counts.get(SPAWN) - counts.get(BREACH) > 21,
                        "larger Eldrazi decks expand tokens and regular threats");
                final var fixture = new HordeGameFixture(setup);
                require(HordeMode.eldraziStatus(fixture.horde.getView())
                        .equals(new HordeMode.EldraziStatus(0, 3, 12)), "main deck size cannot expand the side piles");
            }
        }
        separatePreparation(standard);
        checkCombatOptions(standard, "Culling Drone", false, true);
        checkCombatOptions(standard.withHaste(HordeMode.Haste.GRANTED)
                .withBlocking(HordeMode.Blocking.DISALLOW), "Culling Drone", true, false);
        openingAllowance();
        prioritizedBreachAndReward();
        earlierBreachStaysOpened();
        milledPrioritizedBreach();
        preparationAttacks(standard);
        copiedEldraziWave(standard);
        System.out.println("PASS Eldrazi difficulty deck sizes, combat options, opening cap, Breach priority and rewards");
    }

    private static void presets() {
        for (var scenario : HordeMode.Scenario.values()) {
            final var standard = HordeMode.Setup.forPreset(scenario, HordeMode.Health.DECK, HordeMode.Preset.STANDARD);
            final var hard = HordeMode.Setup.forPreset(scenario, HordeMode.Health.DECK, HordeMode.Preset.HARD);
            final var expert = HordeMode.Setup.forPreset(scenario, HordeMode.Health.DECK, HordeMode.Preset.EXPERT);
            require(standard.preset() == HordeMode.Preset.STANDARD && standard.preparationRounds() == 3
                    && hard.preset() == HordeMode.Preset.HARD && expert.preset() == HordeMode.Preset.EXPERT,
                    "each scenario recognizes its three preset recipes");
            switch (scenario) {
                case ZOMBIE -> require(hard.preparationRounds() == 2 && hard.haste() == HordeMode.Haste.GRANTED
                        && hard.ramp() == HordeMode.Ramp.CURRENT && expert.preparationRounds() == 1
                        && expert.haste() == HordeMode.Haste.GRANTED && expert.ramp() == HordeMode.Ramp.FAST
                        && expert.deckSize() == 200, "Zombie presets apply the intended rules");
                case CLASSIC -> require(hard.preparationRounds() == 2 && hard.deckSize() == 75
                        && expert.preparationRounds() == 1 && expert.deckSize() == 100
                        && expert.sharedLife() == 60, "Classic presets apply the intended rules");
                case ELDRAZI -> require(hard.breachWave() == 2 && hard.openingThreats() == 2
                        && expert.preparationRounds() == 2 && expert.breachWave() == 1
                        && expert.openingThreats() == 2 && expert.deckSize() == 60,
                        "Eldrazi presets apply the intended rules");
            }
            final var custom = hard.withBlocking(HordeMode.Blocking.DISALLOW);
            require(custom.preset() == HordeMode.Preset.CUSTOM
                    && custom.withBlocking(hard.blocking()).equals(hard)
                    && hard.blocking() == HordeMode.Blocking.DEFAULT, "an edit affects one value and derives Custom");
        }
        final var legacy = new HordeMode.Setup(HordeMode.Health.LIFE, 200);
        require(legacy.preset() == HordeMode.Preset.CUSTOM && legacy.preparationRounds() == 3
                && legacy.ramp() == HordeMode.Ramp.CURRENT && legacy.removalPercent() == 10,
                "previous non-default deck sizes keep historical rules");
        final var zombieHard = HordeMode.Setup.forPreset(HordeMode.Scenario.ZOMBIE, HordeMode.Health.LIFE,
                HordeMode.Preset.HARD);
        final var switched = zombieHard.withDeckSize(150).withHealth(HordeMode.Health.DECK);
        require(zombieHard.health() == HordeMode.Health.LIFE && zombieHard.deckSize() == 100
                && switched.deckSize() == 150 && switched.preparationRounds() == 2
                && switched.ramp() == HordeMode.Ramp.CURRENT && switched.haste() == HordeMode.Haste.GRANTED,
                "presets keep the chosen health model, and a health change keeps unrelated choices");
    }

    private static void invalidValues() {
        final var zombie = new HordeMode.Setup(HordeMode.Health.DECK, 150);
        final var classic = HordeMode.Setup.classic();
        final var eldrazi = HordeMode.Setup.eldrazi();
        rejected(() -> zombie.withPreparationRounds(-1), "negative preparation");
        rejected(() -> classic.withPreparationRounds(4), "preparation above three");
        rejected(() -> zombie.withRemovalPercent(12), "unknown removal option");
        rejected(() -> classic.withSharedLife(30), "unknown team life option");
        rejected(() -> eldrazi.withDeckSize(61), "unknown deck-size option");
        rejected(() -> eldrazi.withOpeningThreats(3), "too many opening threats");
        rejected(() -> eldrazi.withBreachWave(3), "unsupported priority wave");
    }

    private static void rejected(final Runnable configure, final String option) {
        try {
            configure.run();
            throw new AssertionError("Accepted " + option);
        } catch (IllegalArgumentException expected) {
            // Setup rejects unsupported values before reaching either match path.
        }
    }

    private static void zombieComposition() {
        for (int size : HordeMode.DECK_SIZES) {
            for (int percentage : List.of(10, 15, 20)) {
                final var counts = quantities(new HordeMode.Setup(HordeMode.Health.DECK, size)
                        .withRemovalPercent(percentage));
                final int expectedRemoval = (size * percentage + 50) / 100;
                require(counts.remove("Horde Zombie 1/1") == size - expectedRemoval - size / 10
                        && counts.remove("Horde Zombie 5/5") == size * 8 / 100
                        && counts.remove("Horde Zombie 10/10") == size * 2 / 100,
                        "increasing removal replaces only 1/1 slots for size " + size);
                require(counts.size() == 5 && counts.values().stream().mapToInt(Integer::intValue).sum() == expectedRemoval
                        && counts.values().stream().allMatch(n -> n >= expectedRemoval / 5 && n <= (expectedRemoval + 4) / 5),
                        "removal is rounded and divided across the five cards at " + percentage + "%");
            }
        }
    }

    private static Map<String, Integer> quantities(final HordeMode.Setup setup) {
        return HordeMode.deck(setup).getMain().toFlatList().stream()
                .collect(Collectors.groupingBy(PaperCard::getName, Collectors.summingInt(card -> 1)));
    }

    private static void separatePreparation(final HordeMode.Setup setup) {
        final var firstTurn = new HordeGameFixture(setup.withPreparationRounds(0));
        firstTurn.activeMain(4);
        require(!firstTurn.game.getRules().hasSharedTeamTurns() && firstTurn.rules.nextAction() != null,
                "zero preparation allows the first scheduled separate Horde turn");
        final var oneRound = new HordeGameFixture(setup.withPreparationRounds(1));
        cleanup(oneRound, 0, 1);
        cleanup(oneRound, 1, 2);
        oneRound.activeMain(3);
        require(oneRound.rules.nextAction() == null, "every separate survivor needs their own preparation turn");
        final HordeRules coldCopy = copiedRules(oneRound);
        require(!coldCopy.isActive(), "a copy made during preparation cannot play an early wave");
        cleanup(oneRound, 2, 3);
        oneRound.activeMain(4);
        require(oneRound.rules.nextAction() != null, "one completed round unlocks the next wave");
        require(copiedRules(oneRound).isActive() && !coldCopy.isActive(),
                "copies carry the preparation state of their own starting position");
    }

    private static HordeRules copiedRules(final HordeGameFixture fixture) {
        return copiedController(copyGame(fixture)).rules();
    }

    private static Game copyGame(final HordeGameFixture fixture) {
        return new GameCopier(fixture.game).makeCopy(null, fixture.player(2));
    }

    private static HordeController copiedController(final Game copy) {
        return (HordeController) copy.getPlayer(HordeMode.HORDE_SEAT).getController();
    }

    private static void preparationAttacks(final HordeMode.Setup setup) {
        final var f = new HordeGameFixture(setup);
        final Card optional = f.add("Grizzly Bears", 3, ZoneType.Battlefield);
        optional.setSickness(false);
        f.activeMain(4);
        f.game.getAction().checkStaticAbilities();
        require(!f.rules.isActive() && CombatUtil.canAttack(optional, f.player(0)),
                "the Horde is preparing with an attack-capable creature");
        final var controller = (HordeController) f.horde.getController();
        final var optionalCombat = new Combat(f.horde);
        controller.declareAttackers(f.horde, optionalCombat);
        require(optionalCombat.getAttackers().isEmpty() && CombatUtil.validateAttackers(optionalCombat),
                "preparation skips a legal optional attack");

        final Card mandatory = f.add("Juggernaut", 3, ZoneType.Battlefield);
        mandatory.setSickness(false);
        f.game.getAction().checkStaticAbilities();
        final var mandatoryCombat = new Combat(f.horde);
        require(!CombatUtil.validateAttackers(mandatoryCombat), "Juggernaut makes the empty attack illegal");
        controller.declareAttackers(f.horde, mandatoryCombat);
        require(mandatoryCombat.getAttackers().size() == 1 && mandatoryCombat.isAttacking(mandatory)
                && CombatUtil.validateAttackers(mandatoryCombat),
                "preparing " + setup.scenario() + " declares its one mandatory attacker legally");
        final var phase = f.game.getPhaseHandler();
        require(phase.devAdvanceToPhase(PhaseType.COMBAT_DECLARE_BLOCKERS)
                && phase.getPhase() == PhaseType.COMBAT_DECLARE_BLOCKERS,
                "Forge advances from the legal declaration to blockers during preparation");
    }

    private static void copiedZombieWave(final HordeMode.Setup setup) {
        final var f = new HordeGameFixture(setup.withPreparationRounds(1));
        f.preparationRounds(1);
        f.activeMain(4);
        require(f.rules.nextAction() != null && f.rules.lastDieSides() == 4, "the live first wave rolls d4");
        for (int entry = 0; entry < f.rules.lastRoll(); entry++) {
            playEntry(f);
            EldraziEngineTest.settleStack(f);
        }
        require(f.rules.remaining() == 0, "Zombie Apocalypse finishes its first live wave");
        f.activeMain(8);
        final Game copy = copyGame(f);
        requireNoCopiedWave(copy, setup.scenario());
        final var copiedHorde = copy.getPlayer(f.horde.getId());
        final int liveSize = f.horde.getCardsIn(ZoneType.Library).size();
        final int copiedSize = copiedHorde.getCardsIn(ZoneType.Library).size();
        final var source = copy.getPlayer(0).getCardsIn(ZoneType.Library).get(0);
        copiedHorde.addDamageAfterPrevention(1, source, null, false, new GameEntityCounterTable());
        require(copiedHorde.getCardsIn(ZoneType.Library).size() == copiedSize - 1
                && f.horde.getCardsIn(ZoneType.Library).size() == liveSize,
                "deck-health milling still applies to the copy without changing the live library");
        require(f.rules.nextAction() != null && f.rules.waves() == 2 && f.rules.lastDieSides() == 6,
                "the live second wave continues with d6");
    }

    private static void copiedClassicWave(final HordeMode.Setup setup) {
        final var f = new HordeGameFixture(setup.withPreparationRounds(1));
        f.horde.getZone(ZoneType.Library).setCards(List.of());
        f.add("Walking Corpse", 3, ZoneType.Library);
        f.add("Shambling Ghast", 3, ZoneType.Library);
        cleanup(f, 0, 1);
        f.activeMain(2);
        playEntry(f);
        playEntry(f);
        EldraziEngineTest.settleStack(f);
        require(f.rules.waves() == 1 && f.rules.remaining() == 0, "Classic finishes its first live wave");
        f.activeMain(4);
        requireNoCopiedWave(copyGame(f), setup.scenario());
        playEntry(f);
        require(f.rules.waves() == 2, "Classic still reveals a second live wave");
    }

    private static void copiedEldraziWave(final HordeMode.Setup setup) {
        final var f = eldraziFixture(setup, BREACH, "Culling Drone", SCION, BREACH);
        EldraziEngineTest.takeEntry(f);
        final int bossId = f.game.getStack().peekAbility().getHostCard().getId();
        EldraziEngineTest.settleStack(f);
        final var status = HordeMode.eldraziStatus(f.horde.getView());
        require(status.breaches() == 1 && status.balanceRemaining() == 12, "the live Breach leaves the first boss in play");
        f.activeMain(8);
        final Game copy = copyGame(f);
        final var copiedHorde = copy.getPlayer(f.horde.getId());
        final var copiedStatus = HordeMode.eldraziStatus(copiedHorde.getView());
        requireNoCopiedWave(copy, setup.scenario());
        require(copy.getPhaseHandler().devAdvanceToPhase(PhaseType.COMBAT_BEGIN)
                && copiedStatus.equals(HordeMode.eldraziStatus(copiedHorde.getView())),
                "copied phase progression does not reinitialize the Eldrazi side-pile counts");

        final Card boss = f.horde.getCreaturesInPlay().stream().filter(card -> card.getId() == bossId)
                .findFirst().orElseThrow();
        f.game.getAction().moveToGraveyard(boss, null);
        final Game pendingCopy = copyGame(f);
        requireNoCopiedWave(pendingCopy, setup.scenario());
        takeAndSettle(f);
        require(HordeMode.eldraziStatus(f.horde.getView()).balanceRemaining() == 9,
                "the pending live Balance draft still resolves");
        require(f.rules.nextAction() != null && f.rules.waves() == 2, "Eldrazi still starts its second live wave");
    }

    private static void requireNoCopiedWave(final Game copy, final HordeMode.Scenario scenario) {
        final HordeController controller = copiedController(copy);
        require(copy.isSimulationCopy() && controller.rules().isActive(), "Forge copied an active " + scenario + " Horde");
        require(controller.chooseSpellAbilityToPlay() == null && controller.rules().waves() == 0
                && controller.rules().lastDieSides() == 0,
                "an active " + scenario + " simulation does not schedule another Horde action");
    }

    private static void cleanup(final HordeGameFixture fixture, final int survivor, final int turn) {
        fixture.game.getPhaseHandler().devModeSet(PhaseType.CLEANUP, fixture.player(survivor), false, turn);
    }

    private static boolean skipsTurn(final HordeGameFixture fixture) {
        return fixture.game.getReplacementHandler().run(ReplacementType.BeginTurn,
                AbilityKey.mapFromAffected(fixture.horde)) != ReplacementResult.NotReplaced;
    }

    private static void diceRamp(final HordeMode.Ramp ramp, final int... expected) {
        final var fixture = new HordeGameFixture(new HordeMode.Setup(HordeMode.Health.DECK, 150)
                .withPreparationRounds(0).withRamp(ramp));
        for (int wave = 0; wave < expected.length; wave++) {
            fixture.activeMain(4 + wave);
            require(fixture.rules.nextAction() != null && fixture.rules.lastDieSides() == expected[wave]
                    && fixture.rules.lastRoll() > 0 && fixture.rules.lastRoll() <= expected[wave],
                    "configured " + ramp + " rolls D" + expected[wave] + " on wave " + (wave + 1));
        }
    }

    private static void checkCombatOptions(final HordeMode.Setup setup, final String creature,
                                           final boolean haste, final boolean canBlock) {
        final var fixture = new HordeGameFixture(setup);
        final Card fighter = fixture.add(creature, 3, ZoneType.Battlefield);
        final Card challenger = fixture.add(creature, 1, ZoneType.Battlefield);
        final Card printedHaste = fixture.add("Goblin Guide", 3, ZoneType.Battlefield);
        final Card printedNoBlock = fixture.add("Bloodghast", 3, ZoneType.Battlefield);
        fighter.setSickness(true);
        fixture.game.getAction().checkStaticAbilities();
        require(fighter.hasKeyword(Keyword.HASTE) == haste && !challenger.hasKeyword(Keyword.HASTE),
                "configured haste applies to the Horde without leaking to survivors");
        require(CombatUtil.canBlock(fighter) == canBlock && CombatUtil.canBlock(challenger),
                "configured Horde blocking applies only to the Horde");
        require(printedHaste.hasKeyword(Keyword.HASTE) && !CombatUtil.canBlock(printedNoBlock),
                "scenario options leave printed haste and blocking restrictions intact");
    }

    private static void openingAllowance() {
        final var f = eldraziFixture(HordeMode.Setup.eldrazi().withOpeningThreats(2),
                "Nest Invader", "Culling Drone", "Salvage Drone", "Nest Invader");
        takeAndSettle(f);
        takeAndSettle(f);
        require(f.rules.entriesPlayed() == 2 && f.rules.nextAction() == null,
                "configured first wave resolves two non-tokens");
        f.activeMain(8);
        takeAndSettle(f);
        require(f.rules.entriesPlayed() == 3 && f.rules.nextAction() == null,
                "later waves retain the default allowance when no breach has opened");

        final var cap = eldraziFixture(HordeMode.Setup.eldrazi().withOpeningThreats(2),
                SCION, SCION, SCION, SCION, SCION, SCION, SCION, BREACH);
        for (int i = 0; i < 6; i++) { takeAndSettle(cap); }
        require(cap.rules.nextAction() == null && cap.horde.getCardsIn(ZoneType.Library).size() == 2,
                "two opening threats do not raise the total six-entry cap");
    }

    private static void prioritizedBreachAndReward() {
        final var f = eldraziFixture(HordeMode.Setup.eldrazi().withBreachWave(1),
                SCION, "Culling Drone", BREACH, "Nest Invader");
        EldraziEngineTest.takeEntry(f);
        final var boss = f.game.getStack().peekAbility();
        require(f.rules.entriesPlayed() == 1 && f.rules.breaches() == 1 && boss != null && boss.isSpell()
                && boss.getActivatingPlayer() == f.horde
                && f.horde.getCardsIn(ZoneType.Library).get(0).getName().equals(SCION),
                "prioritized Breach spends one entry, preserves other cards' order, and puts a boss on the stack");
        final int bossId = boss.getHostCard().getId();
        EldraziEngineTest.settleStack(f);
        require(f.rules.nextAction() == null, "prioritized Breach spends the normal first-wave threat allowance");
        final Card creature = f.horde.getCreaturesInPlay().stream()
                .filter(card -> card.getId() == bossId).findFirst().orElseThrow();
        f.game.getAction().moveToGraveyard(creature, null);
        takeAndSettle(f);
        require(HordeMode.eldraziStatus(f.horde.getView()).balanceRemaining() == 9
                && f.rules.entriesPlayed() == 1, "removing the prioritized boss offers one reward to every survivor");

        final var second = eldraziFixture(HordeMode.Setup.eldrazi().withBreachWave(2),
                "Culling Drone", SCION, BREACH, "Nest Invader");
        takeAndSettle(second);
        require(second.rules.breaches() == 0 && second.rules.nextAction() == null,
                "wave-two priority leaves the first wave untouched");
        second.activeMain(8);
        takeAndSettle(second);
        require(second.rules.breaches() == 1 && second.rules.entriesPlayed() == 2
                && second.horde.getCardsIn(ZoneType.Library).get(0).getName().equals(SCION),
                "wave two opens the first remaining marker before other library entries");
    }

    private static void earlierBreachStaysOpened() {
        final var f = eldraziFixture(HordeMode.Setup.eldrazi().withBreachWave(2),
                BREACH, SCION, "Culling Drone", BREACH, SPAWN);
        takeAndSettle(f);
        require(f.rules.breaches() == 1, "a natural first-wave Breach opens normally");
        f.activeMain(8);
        takeAndSettle(f);
        require(f.rules.breaches() == 1 && f.rules.entriesPlayed() == 2
                && f.horde.getCardsIn(ZoneType.Library).get(0).getName().equals("Culling Drone"),
                "an earlier opening disables wave-two priority for the remaining markers");
    }

    private static void milledPrioritizedBreach() {
        final var setup = HordeMode.Setup.eldrazi().withBreachWave(1);
        final var f = eldraziFixture(setup, BREACH, SCION, "Culling Drone");
        millOne(f);
        takeAndSettle(f);
        require(f.rules.breaches() == 0 && f.rules.entriesPlayed() == 1
                && f.horde.getCreaturesInPlay().stream().anyMatch(Card::isToken),
                "milling the only remaining marker leaves the opening wave to resolve normally");
        final var exhausted = eldraziFixture(setup, BREACH);
        millOne(exhausted);
        require(exhausted.rules.nextAction() == null, "a depleted library has no prioritized Breach action");
        exhausted.game.getAction().checkStateEffects(true);
        require(exhausted.rules.breaches() == 0 && exhausted.game.isGameOver() && exhausted.horde.hasLost(),
                "milling the last marker still wins if Eldrazi has no creatures");
    }

    private static void millOne(final HordeGameFixture f) {
        final Card source = f.add("Grizzly Bears", 0, ZoneType.Battlefield);
        f.horde.addDamageAfterPrevention(1, source, null, false, new GameEntityCounterTable());
    }

    private static HordeGameFixture eldraziFixture(final HordeMode.Setup setup, final String... cards) {
        final var f = new HordeGameFixture(setup.withPreparationRounds(0));
        f.horde.getZone(ZoneType.Library).setCards(List.of());
        for (final String name : cards) { f.add(name, 3, ZoneType.Library); }
        f.activeMain(4);
        return f;
    }

    private static void takeAndSettle(final HordeGameFixture f) {
        EldraziEngineTest.takeEntry(f);
        EldraziEngineTest.settleStack(f);
    }

    private static void playEntry(final HordeGameFixture f) {
        final var action = f.rules.nextAction();
        require(action != null && f.horde.getController().playChosenSpellAbility(action),
                "a Horde wave action goes on the stack");
        f.game.getStack().resolveStack();
        f.game.getAction().checkStateEffects(true);
    }

    private static void require(final boolean condition, final String message) {
        if (!condition) { throw new AssertionError(message); }
    }
}
