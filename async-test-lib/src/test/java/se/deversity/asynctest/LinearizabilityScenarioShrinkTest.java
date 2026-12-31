package se.deversity.asynctest;

import org.junit.jupiter.api.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A failing drawn scenario is shrunk by re-running it (#1025): {@code assertLinearizable} replays
 * the round's drawn operations under its seed and a controlled schedule with operations removed,
 * delta debugging style, and reports the smallest scenario that still fails beside the prefix.
 *
 * <p>The subject loses an update only when a switch lands between an increment's read and its
 * write, which the scheduling point inside it offers; the {@code get}s around the increments are
 * noise the shrink must take out. The smallest scenario that still fails is two increments on two
 * workers that both return 1.
 */
class LinearizabilityScenarioShrinkTest {

    private static final SequentialSpec<int[]> COUNTER = SequentialSpec.of(
            () -> new int[1], int[]::clone,
            (state, op, arg) -> op.equals("increment") ? ++state[0] : state[0]);

    /** An increment that reads, reaches a scheduling point, then writes: an update lost to a switch. */
    static final class ReadPointWriteCounter {
        private int value;

        int increment() {
            int read = value;
            AsyncTestContext.schedulePoint();
            value = read + 1;
            return read + 1;
        }

        int get() {
            return value;
        }
    }

    private static OperationHistory<ReadPointWriteCounter> history() {
        return OperationHistory.of(ReadPointWriteCounter::new)
                .operation("increment", random -> null, (counter, arg) -> counter.increment())
                .operation("get", random -> null, (counter, arg) -> counter.get());
    }

    private static AsyncTestConfig controlled(long seed) {
        return AsyncTestConfig.builder().threads(3).invocations(1).replaySeed(seed)
                .controlledSchedule(true).timeoutMs(60_000).licenseMockMode(true).build();
    }

    /** {@return the failure of the first seed in 1..64 whose drawn scenario loses an update} */
    private static AssertionError firstFailure() throws Throwable {
        for (long seed = 1; seed <= 64; seed++) {
            OperationHistory<ReadPointWriteCounter> history = history();
            AsyncTestRunner.run(controlled(seed), () -> history.generate(6));
            try {
                history.assertLinearizable(COUNTER);
            } catch (AssertionError e) {
                return e;
            }
        }
        throw new AssertionError("no seed in 1..64 lost an update, so there is nothing to shrink");
    }

    @Test
    void aFailingDrawnScenarioIsShrunkToTwoIncrements() throws Throwable {
        String message = firstFailure().getMessage();
        assertTrue(message.contains("is not linearizable"), message);
        Matcher shrunk = Pattern.compile("(\\d+) of the (\\d+) drawn operations still fail").matcher(message);
        assertTrue(shrunk.find(), "the failure must carry the shrunk scenario: " + message);
        assertEquals(2, Integer.parseInt(shrunk.group(1)), "a lost update needs two increments: " + message);
        assertEquals(18, Integer.parseInt(shrunk.group(2)), "three workers drew six each: " + message);
        String scenario = message.substring(shrunk.end());
        assertFalse(scenario.contains("get()"), "every get is noise the shrink removes: " + message);
        assertEquals(2, scenario.split("increment\\(\\)", -1).length - 1, message);
        assertTrue(scenario.matches("(?s).*worker (\\d+): increment\\(\\).*worker (?!\\1)\\d+: increment\\(\\).*"),
                "the two increments must be on two workers, or nothing could interleave: " + message);
    }

    /** The switch that loses the update is what the reader looks for, and in the shrunk scenario little else is left. */
    @Test
    void theShrunkScenarioSaysWhoRanWhen() throws Throwable {
        String message = firstFailure().getMessage();
        String shrunk = message.substring(message.indexOf("drawn operations still fail"));
        assertTrue(shrunk.contains("How the round ran, one thread at a time ("), message);
        assertTrue(shrunk.contains("paused at LinearizabilityScenarioShrinkTest$ReadPointWriteCounter.increment("), message);
        assertEquals(3, message.split("How the round ran", -1).length, "the round's own and the shrunk one's: " + message);
    }

    /** One switch inside an increment is enough, and a second one leaves the reader to find out which of them did it (#1720). */
    @Test
    void theShrunkScenarioHasNoSwitchToSpare() throws Throwable {
        int failures = 0;
        for (long seed = 1; seed <= 64 && failures < 8; seed++) {
            OperationHistory<ReadPointWriteCounter> history = history();
            AsyncTestRunner.run(controlled(seed), () -> history.generate(6));
            try {
                history.assertLinearizable(COUNTER);
            } catch (AssertionError e) {
                failures++;
                String shrunk = e.getMessage().substring(e.getMessage().indexOf("drawn operations still fail"));
                assertTrue(shrunk.contains("(2 switches, 1 in the middle of a thread's work)"), "seed " + seed + ": " + shrunk);
            }
        }
        assertEquals(8, failures, "too few of the seeds 1 to 64 lost an update");
    }

    /** Breaks only when two walks alternate four steps, which takes a worker switched out twice (#2111). */
    static final class Alternation {
        private final StringBuffer steps = new StringBuffer();
        private final Thread[] first = new Thread[1];

        String walk() {
            for (int i = 0; i < 3; i++) {
                if (i > 0) {
                    AsyncTestContext.schedulePoint();
                }
                if (first[0] == null) {
                    first[0] = Thread.currentThread();
                }
                steps.append(first[0] == Thread.currentThread() ? 'a' : 'b');
            }
            return steps.indexOf("abab") == 0 ? "broken" : "ok";
        }
    }

    /** A seed means another interleaving at another depth, so the re-runs must use the round's own. */
    @Test
    void aFailureFoundAtAnotherDepthIsReplayedAtThatDepth() throws Throwable {
        SequentialSpec<int[]> alwaysOk = SequentialSpec.of(() -> new int[1], int[]::clone, (state, op, arg) -> "ok");
        String message = null;
        for (long seed = 1; seed <= 3_000 && message == null; seed++) {
            OperationHistory<Alternation> history = OperationHistory.of(Alternation::new)
                    .operation("walk", random -> null, (subject, arg) -> subject.walk());
            AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(1).replaySeed(seed)
                    .controlledSchedule(true).scheduleDepth(4).preset(Preset.NONE).timeoutMs(60_000)
                    .licenseMockMode(true).build(), () -> history.generate(1));
            try {
                history.assertLinearizable(alwaysOk);
            } catch (AssertionError e) {
                message = e.getMessage();
            }
        }
        assertTrue(message != null, "no seed in 1..3000 alternated four steps at depth 4");
        assertTrue(message.contains("2 of the 2 drawn operations still fail"), message);
        assertTrue(Pattern.compile("scheduleDepth = 4.*\\([34] switches, ", Pattern.DOTALL).matcher(
                message.substring(message.indexOf("drawn operations"))).find(), "four steps in turn take three switches: " + message);
    }

    @Test
    void aScenarioThatIsNotDrawnIsNotShrunk() throws Throwable {
        OperationHistory<ReadPointWriteCounter> history = OperationHistory.of(ReadPointWriteCounter::new);
        AssertionError found = null;
        for (long seed = 1; seed <= 64 && found == null; seed++) {
            OperationHistory<ReadPointWriteCounter> each = OperationHistory.of(ReadPointWriteCounter::new);
            AsyncTestRunner.run(controlled(seed), () -> {
                ReadPointWriteCounter counter = each.subject();
                each.call("increment", null, counter::increment);
            });
            try {
                each.assertLinearizable(COUNTER);
            } catch (AssertionError e) {
                found = e;
            }
        }
        assertTrue(found != null, "no seed lost an update with three hand-written increments");
        assertFalse(found.getMessage().contains("drawn operations still fail"),
                "operations recorded with call() were not drawn, so there is no scenario to replay: "
                        + found.getMessage());
        assertEquals(0, history.rounds());
    }

    @Test
    void verifiedAgainstAlsoShrinksAFailingDrawnScenario() throws Throwable {
        String message = null;
        for (long seed = 1; seed <= 64 && message == null; seed++) {
            OperationHistory<ReadPointWriteCounter> history = history().verifiedAgainst(COUNTER);
            AsyncFindings findings = AsyncTestRunner.run(
                    AsyncTestConfig.builder().threads(3).invocations(1).replaySeed(seed)
                            .controlledSchedule(true).timeoutMs(60_000).licenseMockMode(true)
                            .failOn(FailOn.NONE).build(),
                    () -> history.generate(6));
            var violations = findings.violationsFrom("Linearizability");
            if (!violations.isEmpty()) {
                message = String.valueOf(violations.get(0).attributes().get("report"));
            }
        }
        assertTrue(message != null, "no seed in 1..64 lost an update under verifiedAgainst");
        Matcher shrunk = Pattern.compile("(\\d+) of the (\\d+) drawn operations still fail").matcher(message);
        assertTrue(shrunk.find(), "verifiedAgainst finding must carry the shrunk scenario: " + message);
        assertEquals(2, Integer.parseInt(shrunk.group(1)), message);
    }

    @Test
    void aLinearizableScenarioIsNotReRun() throws Throwable {
        OperationHistory<java.util.concurrent.atomic.AtomicInteger> history =
                OperationHistory.of(java.util.concurrent.atomic.AtomicInteger::new)
                        .operation("increment", random -> null, (counter, arg) -> counter.incrementAndGet())
                        .operation("get", random -> null, (counter, arg) -> counter.get());
        AsyncTestRunner.run(controlled(3L), () -> history.generate(6));
        history.assertLinearizable(COUNTER);
        assertEquals(1, history.rounds(), "a passing check re-runs nothing into the history");
        assertThrows(NullPointerException.class, () -> history.assertLinearizable(null));
    }

    /**
     * The shrink a failing drawn scenario triggers runs on the caller's thread, inside the outer
     * run's gate, through {@link AsyncTestRunner#run} again. Its run used to remove the outer
     * run's display name when it ended, so the outer gate and baseline key read {@code #run}
     * instead of the name the caller chose (#1504).
     */
    @Test
    void aNamedRunKeepsItsNameThroughTheShrinkItsGateRuns() throws Throwable {
        for (long seed = 1; seed <= 64; seed++) {
            OperationHistory<ReadPointWriteCounter> history = history().verifiedAgainst(COUNTER);
            AsyncTestConfig cfg = AsyncTestConfig.builder().threads(3).invocations(1).replaySeed(seed)
                    .controlledSchedule(true).timeoutMs(60_000).licenseMockMode(true)
                    .failOn(FailOn.HIGH).build();
            try {
                AsyncTestRunner.run("custom-name", cfg, () -> history.generate(6));
            } catch (AssertionError gate) {
                assertTrue(gate.getMessage().contains("#custom-name"),
                        "the outer gate must keep the caller's name: " + gate.getMessage());
                return;
            }
        }
        throw new AssertionError("no seed in 1..64 lost an update, so no shrink ran");
    }
}
