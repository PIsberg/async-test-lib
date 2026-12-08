package se.deversity.asynctest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.LinearizabilityChecker.Op;
import se.deversity.asynctest.LinearizabilityChecker.Verdict;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link OperationHistory#sequentialRuns()}: the object under test, run one operation at a time, as
 * its own model (#2043). Four async-findings defects (Coherence, Geode, Arrow, Jedis) were wrong
 * results of a documented-atomic operation found only by a hand-written counting assertion; this
 * needs no model written by hand. Both directions: the racing object is reported and the correct
 * one is not.
 */
class LinearizabilitySequentialRunsTest {

    private static Op op(String name, Object argument, Object result, long invoke, long response) {
        return new Op("t", name, argument, result, invoke, response);
    }

    /** A counter whose increment reads, waits for its peer inside a run, then writes. */
    static final class RacyCounter {
        private final boolean racy;
        private int value;

        RacyCounter(boolean racy) {
            this.racy = racy;
        }

        int increment() {
            if (!racy) {
                synchronized (this) {
                    return ++value;
                }
            }
            int seen = value;
            try {
                AsyncTestContext.rendezvous(); // both workers have read
            } catch (IllegalStateException replayedOutsideARun) {
                // The sequential replay runs it alone, where there is no peer to meet.
            }
            value = seen + 1;
            return value;
        }
    }

    private static OperationHistory<RacyCounter> counters(boolean racy) {
        return OperationHistory.of(() -> new RacyCounter(racy))
                .operation("increment", random -> null, (counter, unused) -> counter.increment());
    }

    @Test
    @DisplayName("two overlapping increments that both return 1 have no sequential explanation")
    void aLostIncrementIsNotLinearizable() {
        SequentialSpec<?> spec = counters(false).sequentialRuns();
        assertEquals(Verdict.NOT_LINEARIZABLE, LinearizabilityChecker.check(List.of(
                op("increment", null, 1, 1, 3), op("increment", null, 1, 2, 4)),
                spec, LinearizabilityChecker.DEFAULT_BUDGET));
        assertEquals(Verdict.LINEARIZABLE, LinearizabilityChecker.check(List.of(
                op("increment", null, 2, 1, 3), op("increment", null, 1, 2, 4)),
                spec, LinearizabilityChecker.DEFAULT_BUDGET));
    }

    @Test
    @DisplayName("a conditional remove that succeeds twice after one create is reported (the Geode shape)")
    void aRemoveThatSucceedsTwiceIsNotLinearizable() {
        // The correct map is the model; the history is what Geode's Region gave (#2030).
        SequentialSpec<?> spec = OperationHistory.of(ConcurrentHashMap<String, String>::new)
                .operation("putIfAbsent", random -> "a", (map, value) -> map.putIfAbsent("k", (String) value))
                .operation("remove", random -> "a", (map, value) -> map.remove("k", value))
                .sequentialRuns();
        assertEquals(Verdict.NOT_LINEARIZABLE, LinearizabilityChecker.check(List.of(
                op("putIfAbsent", "a", null, 1, 2), op("remove", "a", true, 3, 6), op("remove", "a", true, 4, 5)),
                spec, LinearizabilityChecker.DEFAULT_BUDGET));
        assertEquals(Verdict.LINEARIZABLE, LinearizabilityChecker.check(List.of(
                op("putIfAbsent", "a", null, 1, 2), op("remove", "a", true, 3, 6), op("remove", "a", false, 4, 5)),
                spec, LinearizabilityChecker.DEFAULT_BUDGET));
    }

    @Test
    @DisplayName("an operation recorded but never declared is named, not guessed")
    void anUndeclaredOperationIsNamed() {
        SequentialSpec<?> spec = counters(false).sequentialRuns();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> applyTo(spec, "decrement"));
        assertTrue(e.getMessage().contains("decrement"), e.getMessage());
    }

    private static <M> Object applyTo(SequentialSpec<M> spec, String operation) {
        return spec.apply(spec.initial(), operation, null);
    }

    private static AsyncFindings run(OperationHistory<RacyCounter> history) throws Throwable {
        return AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(3).useVirtualThreads(false)
                .timeoutMs(60_000).licenseMockMode(true).build(), () -> history.generate(1));
    }

    @Test
    @DisplayName("a run of the racing counter is reported against its own sequential runs")
    void theRacingCounterIsReportedInARun() throws Throwable {
        OperationHistory<RacyCounter> history = counters(true);
        history.verifiedAgainst(history.sequentialRuns());
        run(history).assertReported("Linearizability");
    }

    @Test
    @DisplayName("a run of the locked counter is not")
    void theLockedCounterIsNot() throws Throwable {
        OperationHistory<RacyCounter> history = counters(false);
        history.verifiedAgainst(history.sequentialRuns());
        run(history).assertNotReported("Linearizability");
    }
}
