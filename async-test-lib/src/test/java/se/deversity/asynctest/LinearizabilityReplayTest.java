package se.deversity.asynctest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A history that is not linearizable is found once the rounds are over, when the run has passed and printed no seed. So the
 * check's own failure has to say how to replay the round (#2337).
 */
@DisplayName("a round that is not linearizable says how to replay it (#2337)")
class LinearizabilityReplayTest {

    private static final SequentialSpec<int[]> COUNTER =
            SequentialSpec.of(() -> new int[1], int[]::clone, (state, op, arg) -> ++state[0]);

    private static final Pattern SEED = Pattern.compile("replaySeed = (-?\\d+)L");

    /** The example of docs/ASYNC_ASSERT.md: a lost update when the schedule switches between the read and the write. */
    static final class Counter {
        private int value;

        int increment() {
            int read = value;
            AsyncTestContext.schedulePoint();
            value = read + 1;
            return value;
        }
    }

    private static AsyncTestConfig.Builder rounds(int invocations) {
        return AsyncTestConfig.builder().threads(2).invocations(invocations).timeoutMs(60_000).licenseMockMode(true);
    }

    private static OperationHistory<Counter> increments(AsyncTestConfig config) throws Throwable {
        OperationHistory<Counter> history = OperationHistory.of(Counter::new);
        AsyncTestRunner.run(config, () -> history.call("increment", null, history.subject()::increment));
        return history;
    }

    private static String failureOf(OperationHistory<?> history) {
        return String.valueOf(assertThrows(AssertionError.class, () -> history.assertLinearizable(COUNTER)).getMessage());
    }

    private static long seedIn(String failure) {
        Matcher seed = SEED.matcher(failure);
        assertTrue(seed.find(), "no seed to replay: " + failure);
        return Long.parseLong(seed.group(1));
    }

    @Test
    @DisplayName("the seed of a controlled round fails again, in the first round and every other")
    void aControlledRoundNamesTheSeedThatReplaysIt() throws Throwable {
        String found = failureOf(increments(rounds(200).controlledSchedule(true).build()));
        assertTrue(found.contains("@AsyncTest(threads = 2, replaySeed = "), found);
        assertTrue(found.contains("controlledSchedule = true) replays this round"), found);

        for (int again = 0; again < 5; again++) {
            OperationHistory<Counter> replayed =
                    increments(rounds(1).controlledSchedule(true).replaySeed(seedIn(found)).build());
            String repeated = failureOf(replayed);
            assertTrue(repeated.startsWith("Round 1 is not linearizable"));
            assertEquals(interleavingIn(found), interleavingIn(repeated));
        }
    }

    /** {@return the part of {@code failure} that says who ran when, its threads numbered as they come: names go on from round to round} */
    private static String interleavingIn(String failure) {
        int at = failure.indexOf("\n\nHow the round ran, one thread at a time (");
        assertTrue(at >= 0, "nothing says how the round ran: " + failure);
        List<String> threads = new ArrayList<>();
        return Pattern.compile("async-test-worker-\\d+").matcher(failure.substring(at)).replaceAll(name -> {
            if (!threads.contains(name.group())) {
                threads.add(name.group());
            }
            return "thread " + threads.indexOf(name.group());
        });
    }

    @Test
    @DisplayName("a controlled round says who ran when, and stopped where the update was lost")
    void aControlledRoundSaysWhoRanWhen() throws Throwable {
        String ran = interleavingIn(failureOf(increments(rounds(200).controlledSchedule(true).build())));

        assertFalse(ran.contains("none in the middle of a thread's work"), "an update is lost only by a switch inside: " + ran);
        assertTrue(ran.contains("paused at " + Counter.class.getName().replaceAll(".*\\.", "") + ".increment("), ran);
        assertFalse(ran.contains("[AsyncTest]"), "a prefix of lines on stderr, not of a message: " + ran);
    }

    @Test
    @DisplayName("the round that failed is the one described, not the last one that ran")
    void theFailedRoundIsDescribed() throws Throwable {
        OperationHistory<Counter> history = OperationHistory.of(Counter::new);
        AtomicInteger bodies = new AtomicInteger();
        AsyncTestRunner.run(rounds(2).controlledSchedule(true).build(), () -> {
            boolean first = bodies.getAndIncrement() < 2;
            history.call("increment", null, () -> first ? 1 : history.subject().value + 1);
            if (!first) {
                AsyncTestContext.schedulePoint();
                AsyncTestContext.schedulePoint();
            }
        });
        String found = failureOf(history);

        assertTrue(found.startsWith("Round 1 is not linearizable"), found);
        assertFalse(interleavingIn(found).contains("2 points"), "only a body of round 2 came to two points: " + found);
    }

    @Test
    @DisplayName("a schedule of another depth is part of what has to be pasted")
    void anotherDepthIsNamed() throws Throwable {
        String found = failureOf(increments(rounds(200).controlledSchedule(true).scheduleDepth(5).build()));

        assertTrue(found.contains("scheduleDepth = 5, controlledSchedule = true"), found);
    }

    @Test
    @DisplayName("a round the operating system interleaved does not claim that its seed replays it")
    void anUncontrolledRoundPromisesNothing() throws Throwable {
        OperationHistory<Counter> history = OperationHistory.of(Counter::new);
        AsyncTestRunner.run(rounds(1).build(), () -> {
            Counter counter = history.subject();
            history.call("increment", null, () -> {
                int read = counter.value;
                AsyncTestContext.rendezvous();
                counter.value = read + 1;
                return read + 1;
            });
        });
        String found = failureOf(history);

        assertFalse(found.contains("replays this round"), found);
        assertFalse(found.contains("How the round ran"), found);
        assertTrue(found.contains("controlledSchedule = true"), "what would make it replay: " + found);
    }

    @Test
    @DisplayName("a round that left the schedule says that a replay may differ")
    void anEscapedRoundSaysSo() throws Throwable {
        OperationHistory<Counter> history = OperationHistory.of(Counter::new);
        AtomicInteger arrived = new AtomicInteger();
        AsyncTestRunner.run(rounds(1).controlledSchedule(true).build(), () -> {
            Counter counter = history.subject();
            history.call("increment", null, () -> {
                int read = counter.value;
                arrived.incrementAndGet();
                while (arrived.get() < 2) {
                    Thread.onSpinWait(); // no scheduling point: the worker stalls and is let go
                }
                counter.value = read + 1;
                return read + 1;
            });
        });
        String found = failureOf(history);

        assertTrue(found.contains("may interleave differently"), found);
        assertFalse(found.contains("replays this round"), found);
    }

    @Test
    @DisplayName("a finding of verifiedAgainst carries the seed too")
    void aReportedRoundNamesItsSeed() throws Throwable {
        OperationHistory<Counter> history = OperationHistory.of(Counter::new).verifiedAgainst(COUNTER);
        AsyncFindings findings = AsyncTestRunner.run(rounds(200).controlledSchedule(true).build(),
                () -> history.call("increment", null, history.subject()::increment));

        List<String> reports = findings.violations().stream().map(Object::toString).toList();
        assertFalse(reports.isEmpty(), "nothing was reported");
        assertTrue(reports.stream().allMatch(report -> SEED.matcher(report).find()), reports.toString());
    }

    @Test
    @DisplayName("a history recorded outside a round has no seed to name")
    void outsideARoundThereIsNoSeed() {
        OperationHistory<Counter> history = OperationHistory.of(Counter::new);
        history.call("increment", null, () -> 7);
        String found = failureOf(history);

        assertFalse(found.contains("replaySeed"), found);
        assertEquals(1, history.rounds());
    }
}
