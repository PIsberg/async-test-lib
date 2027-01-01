package se.deversity.asynctest;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A run seed decides every round's replay seed, so it brings back a failure that needs what earlier
 * rounds left behind (#2108), and one found by a check made after the run (#2106). A round's own
 * seed cannot: {@code replaySeed} puts every round on it.
 */
class RunSeedTest {

    private static final Pattern RUN_SEED = Pattern.compile("runSeed=(-?\\d+)L");

    private static AsyncTestConfig.Builder config() {
        return AsyncTestConfig.builder().threads(1).timeoutMs(60_000).licenseMockMode(true);
    }

    private static List<Long> roundSeeds(AsyncTestConfig config) throws Throwable {
        Queue<Long> seeds = new ConcurrentLinkedQueue<>();
        AsyncTestRunner.run(config, () -> seeds.add(AsyncTestContext.replaySeed()));
        return new ArrayList<>(seeds);
    }

    @Test
    void aRunSeedDrawsTheSameSeedForEveryRoundAgain() throws Throwable {
        List<Long> first = roundSeeds(config().invocations(5).runSeed(42L).build());
        assertEquals(5, first.stream().distinct().count(), "each round has a seed of its own: " + first);
        assertEquals(first, roundSeeds(config().invocations(5).runSeed(42L).build()));
        assertNotEquals(first, roundSeeds(config().invocations(5).runSeed(43L).build()));
        assertNotEquals(roundSeeds(config().invocations(5).build()), roundSeeds(config().invocations(5).build()),
                "two runs with no run seed draw their own");
    }

    /** What one run of {@link #thirdMarkedRoundFails} did: where it failed and what it printed. */
    private record Failed(int round, String stderr) { }

    /**
     * Fails in the third round whose seed is divisible by 4, so never in the first two rounds: the
     * count earlier rounds left behind is part of the failure, as a pool damaged by an earlier round
     * is (Agroal #1896).
     */
    private static Failed thirdMarkedRoundFails(AsyncTestConfig config) {
        AtomicInteger rounds = new AtomicInteger();
        AtomicInteger marked = new AtomicInteger();
        String err = stderrOf(() -> assertThrows(AssertionError.class, () -> AsyncTestRunner.run(config, () -> {
            rounds.incrementAndGet();
            if ((AsyncTestContext.replaySeed() & 3) == 0 && marked.incrementAndGet() == 3) {
                throw new IllegalStateException("the third marked round");
            }
        })));
        return new Failed(rounds.get(), err);
    }

    @Test
    void thePrintedRunSeedBringsBackAFailureThatNeedsEarlierRounds() {
        // 200 rounds hold fewer than three marked ones about once in 10^21 runs.
        Failed first = thirdMarkedRoundFails(config().invocations(200).build());
        assertTrue(first.stderr().contains("Failure with replaySeed="), first.stderr());
        long runSeed = runSeedIn(first.stderr());
        Failed again = thirdMarkedRoundFails(config().invocations(200).runSeed(runSeed).build());
        assertEquals(first.round(), again.round(), "the same run fails in the same round");
        assertFalse(again.stderr().contains("runSeed="), "the test already names it: " + again.stderr());
        assertTrue(again.stderr().contains("put replaySeed in its place"),
                "the round's own line says to paste replaySeed, which build() refuses beside runSeed: " + again.stderr());
    }

    @Test
    void aTimedOutRunNamesItsRunSeed() {
        AtomicInteger rounds = new AtomicInteger();
        String err = stderrOf(() -> assertThrows(AssertionError.class, () -> AsyncTestRunner.run(
                config().invocations(3).timeoutMs(1_500).build(), () -> {
                    if (rounds.incrementAndGet() == 2) {
                        Thread.sleep(60_000);
                    }
                })));
        assertTrue(err.contains("timed out after 1 completed round(s) of 1 thread(s)"), err);
        runSeedIn(err);
    }

    @Test
    void aFailureAfterTheLastRoundCountsEveryRound() {
        // Interrupting nobody fails the run once its rounds are over: the body has no blocking call.
        String err = stderrOf(() -> assertThrows(AssertionError.class, () -> AsyncTestRunner.run(
                config().invocations(2).injectInterrupts(true).build(), () -> { })));
        assertTrue(err.contains("2 round(s) of 1 thread(s) completed before the failure"), err);
    }

    @Test
    void escapesAreCountedOverTheWholeRun() {
        String err = stderrOf(() -> AsyncTestRunner.run(
                config().threads(2).invocations(3).controlledSchedule(true).build(), () -> Thread.sleep(300)));
        Matcher escapes = Pattern.compile("Over the run, (\\d+) time").matcher(err);
        assertTrue(escapes.find(), "a worker that sleeps leaves the schedule, and the line must say so: " + err);
        assertTrue(Integer.parseInt(escapes.group(1)) >= 3, "at least one in each of the three rounds: " + err);
    }

    /** Without the line, a replay that left the schedule and passed reads as a fixed bug (#2370). */
    @Test
    void aReplayThatPassedSaysWhenItLeftTheSchedule() {
        AsyncTestConfig.Builder replay = config().threads(2).invocations(1).controlledSchedule(true);
        String left = stderrOf(() -> AsyncTestRunner.run(replay.replaySeed(7L).build(), () -> Thread.sleep(300)));
        assertTrue(left.contains("No round failed on replaySeed=7L, but ") && left.contains("left the schedule")
                && left.contains("Run it once more"), left);
        String kept = stderrOf(() -> AsyncTestRunner.run(replay.build(), AsyncTestContext::schedulePoint));
        assertFalse(kept.contains("No round failed on"), "the seed's interleaving ran, and passed: " + kept);
        String run = stderrOf(() -> AsyncTestRunner.run(
                config().threads(2).invocations(1).controlledSchedule(true).runSeed(9L).build(), () -> Thread.sleep(300)));
        assertTrue(run.contains("No round failed on runSeed=9L, but "), run);
    }

    @Test
    void aFailureInTheFirstRoundNamesOnlyItsOwnSeed() {
        String err = stderrOf(() -> assertThrows(AssertionError.class, () -> AsyncTestRunner.run(
                config().invocations(3).build(), () -> {
                    throw new IllegalStateException("at once");
                })));
        assertTrue(err.contains("Failure with replaySeed="), err);
        assertFalse(err.contains("runSeed="), "no earlier round to replay: " + err);
    }

    @Test
    void aControlledRunWhoseRoundsAllCompletedNamesItsRunSeed() throws Throwable {
        List<Long> seeds = new ArrayList<>();
        String err = stderrOf(() -> seeds.addAll(roundSeeds(config().invocations(4).controlledSchedule(true).build())));
        // What a check made after this run has to paste: it draws the same rounds.
        assertEquals(seeds, roundSeeds(config().invocations(4).controlledSchedule(true)
                .runSeed(runSeedIn(err)).build()), err);
    }

    @Test
    void aRunThatCompletedSaysNothingUnlessTheScheduleWasItsOwnToReplay() {
        for (AsyncTestConfig quiet : new AsyncTestConfig[] {
                config().invocations(2).build(),
                config().invocations(2).controlledSchedule(true).replaySeed(7L).build(),
                config().invocations(2).controlledSchedule(true).runSeed(7L).build()}) {
            String err = stderrOf(() -> roundSeeds(quiet));
            assertFalse(err.contains("runSeed="), err);
        }
    }

    @Test
    void aRunSeedAndAReplaySeedCannotBeCombined() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> AsyncTestConfig.builder().runSeed(1L).replaySeed(2L).build());
        assertTrue(e.getMessage().contains("runSeed") && e.getMessage().contains("replaySeed"), e.getMessage());
    }

    @Test
    void theAnnotationReachesTheConfig() throws NoSuchMethodException {
        AsyncTest ann = Annotated.class.getDeclaredMethod("pinned").getAnnotation(AsyncTest.class);
        assertEquals(99L, AsyncTestConfig.from(ann).runSeed);
        assertEquals(0L, AsyncTestConfig.builder().build().runSeed, "fresh by default");
    }

    static final class Annotated {
        @AsyncTest(runSeed = 99L)
        void pinned() {
            // read, never run
        }
    }

    private static long runSeedIn(String stderr) {
        Matcher m = RUN_SEED.matcher(stderr);
        assertTrue(m.find(), "no run seed was printed: " + stderr);
        return Long.parseLong(m.group(1));
    }

    private interface Action {
        void run() throws Throwable;
    }

    private static String stderrOf(Action action) {
        PrintStream previous = System.err;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (PrintStream capture = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
            System.setErr(capture);
            action.run();
        } catch (Throwable t) {
            throw new AssertionError("the run itself failed", t);
        } finally {
            System.setErr(previous);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }
}
