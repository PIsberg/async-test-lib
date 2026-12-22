package se.deversity.asynctest;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RunOutcomes} counts what the workers of a run did and asserts on the totals after it.
 *
 * <p>The checks it replaces were each a static counter and a hand-written {@code @AfterAll}, and
 * one of them, {@code LicenseGuard}'s old {@code cacheIsThreadSafe}, asserted something that held
 * whatever the code did (#904). The concurrent half here records from every worker of every round
 * and requires exact totals, so a lost update in the collector fails it.
 */
@ConcurrencyTestFor(RunOutcomes.class)
class RunOutcomesTest {

    private static final int THREADS = 8;
    private static final int ROUNDS = 100;

    private static final RunOutcomes CONCURRENT = new RunOutcomes();
    private static final AtomicLong IDS = new AtomicLong();

    /** One new event per round, so all its workers race to register it, 100 times a run. */
    private static final Set<String> ROUND_EVENTS = ConcurrentHashMap.newKeySet();

    @AsyncTest(threads = THREADS, invocations = ROUNDS, timeoutMs = 60_000, detectAll = true)
    void everyWorkerRecords() {
        CONCURRENT.record("ran");
        String round = "round " + AsyncTestContext.replaySeed();
        ROUND_EVENTS.add(round);
        CONCURRENT.record(round);
        CONCURRENT.recordValue(IDS.incrementAndGet());
        if (AsyncTestContext.replaySeed() == Long.MIN_VALUE) {
            CONCURRENT.record("never");
        }
    }

    @AfterAll
    static void theTotalsAreExact() {
        CONCURRENT.assertCount("ran", THREADS * ROUNDS);
        for (String round : ROUND_EVENTS) {
            CONCURRENT.assertCount(round, THREADS);
        }
        CONCURRENT.assertAtMostOnce("never");
        CONCURRENT.assertDistinct();
        assertEquals(0, CONCURRENT.count("never"));
    }

    @Test
    void exactlyOncePassesOnOneAndFailsOnNoneOrTwo() {
        RunOutcomes outcomes = new RunOutcomes();
        AssertionError none = assertThrows(AssertionError.class, () -> outcomes.assertExactlyOnce("won"));
        assertTrue(none.getMessage().contains("'won' happened 0 times"), none.getMessage());

        outcomes.record("won");
        assertDoesNotThrow(() -> outcomes.assertExactlyOnce("won"));

        outcomes.record("won");
        AssertionError twice = assertThrows(AssertionError.class, () -> outcomes.assertExactlyOnce("won"));
        assertTrue(twice.getMessage().contains("'won' happened 2 times, expected exactly 1"), twice.getMessage());
        assertTrue(twice.getMessage().contains(Thread.currentThread().getName()),
                "the message names the threads that recorded it: " + twice.getMessage());
    }

    @Test
    void atMostOnceAllowsNoneButNotTwo() {
        RunOutcomes outcomes = new RunOutcomes();
        assertDoesNotThrow(() -> outcomes.assertAtMostOnce("gate"));
        outcomes.record("gate");
        assertDoesNotThrow(() -> outcomes.assertAtMostOnce("gate"));
        outcomes.record("gate");
        AssertionError e = assertThrows(AssertionError.class, () -> outcomes.assertAtMostOnce("gate"));
        assertTrue(e.getMessage().contains("expected at most 1"), e.getMessage());
    }

    @Test
    void assertCountComparesTheExactTotal() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.record("hit");
        outcomes.record("hit");
        assertEquals(2, outcomes.count("hit"));
        assertDoesNotThrow(() -> outcomes.assertCount("hit", 2));
        AssertionError e = assertThrows(AssertionError.class, () -> outcomes.assertCount("hit", 3));
        assertTrue(e.getMessage().contains("'hit' happened 2 times, expected 3"), e.getMessage());
    }

    @Test
    void assertDistinctNamesTheDuplicatedValues() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordValue("a");
        outcomes.recordValue("b");
        assertDoesNotThrow(outcomes::assertDistinct);
        outcomes.recordValue("a");
        AssertionError e = assertThrows(AssertionError.class, outcomes::assertDistinct);
        assertTrue(e.getMessage().contains("a (2 times)"), e.getMessage());
        assertTrue(!e.getMessage().contains("b ("), "only duplicates are listed: " + e.getMessage());
    }

    @Test
    void nullEventsAndValuesAreRefused() {
        RunOutcomes outcomes = new RunOutcomes();
        assertThrows(NullPointerException.class, () -> outcomes.record(null));
        assertThrows(NullPointerException.class, () -> outcomes.recordValue(null));
    }

    // --- one callback per call (#1967, #1970)

    @Test
    void aCallAnsweredTwiceOrNeverIsNamed() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.expectCallback("a");
        outcomes.expectCallback("b");
        outcomes.expectCallback("c");
        outcomes.recordCallback("a", "response");
        outcomes.recordCallback("b", "response");
        outcomes.recordCallback("b", "timeout");
        AssertionError e = assertThrows(AssertionError.class, outcomes::assertCalledBackOnce);
        assertTrue(e.getMessage().contains("b (response, timeout)"), e.getMessage());
        assertTrue(e.getMessage().contains("never called back: c"), e.getMessage());
        assertTrue(!e.getMessage().contains("a ("), e.getMessage());
    }

    @Test
    void everyCallAnsweredOncePasses() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.expectCallback(1);
        outcomes.recordCallback(1, "response");
        outcomes.recordCallback(2, "response"); // a callback nobody announced still counts once
        assertDoesNotThrow(outcomes::assertCalledBackOnce);
        outcomes.recordCallback(2, "timeout");
        assertThrows(AssertionError.class, outcomes::assertCalledBackOnce);
    }

    /** Both workers of a round answer one call, a receiver and a timer, guarded racily or not. */
    private static RunOutcomes answerEachCallFromTwoThreads(boolean guarded) throws Throwable {
        RunOutcomes outcomes = new RunOutcomes();
        Set<Long> answered = ConcurrentHashMap.newKeySet();
        AtomicLong bodies = new AtomicLong();
        AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(20).useVirtualThreads(false)
                .timeoutMs(60_000).licenseMockMode(true).build(), () -> {
            long call = bodies.getAndIncrement() / 2;
            outcomes.expectCallback(call);
            String outcome = Thread.currentThread().getName().endsWith("0") ? "response" : "timeout";
            if (guarded) {
                if (answered.add(call)) {
                    outcomes.recordCallback(call, outcome);
                }
                AsyncTestContext.rendezvous();
            } else {
                boolean open = !answered.contains(call);
                AsyncTestContext.rendezvous(); // both have looked before either answers
                if (open) {
                    answered.add(call);
                    outcomes.recordCallback(call, outcome);
                }
            }
        });
        return outcomes;
    }

    @Test
    void aTimerAndAReceiverThatBothAnswerAreReported() throws Throwable {
        AssertionError e = assertThrows(AssertionError.class,
                () -> answerEachCallFromTwoThreads(false).assertCalledBackOnce());
        assertTrue(e.getMessage().contains("more than once"), e.getMessage());
    }

    @Test
    void oneAnswerPerCallIsNot() throws Throwable {
        answerEachCallFromTwoThreads(true).assertCalledBackOnce();
    }

    // --- no callback after its cancel returned (#1971)

    @Test
    void aCallbackAfterTheCancelReturnedIsNamed() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordCallback("kept", "response");
        outcomes.recordCallback("retried", "response");
        outcomes.recordCancelled("kept");
        outcomes.recordCancelled("retried");
        outcomes.recordCallback("retried", "timeout");
        outcomes.recordCallback("never cancelled", "response");
        AssertionError e = assertThrows(AssertionError.class,
                () -> outcomes.assertNotCalledBackAfterCancel(Duration.ZERO));
        assertTrue(e.getMessage().startsWith("1 of 2 cancelled calls"), e.getMessage());
        assertTrue(e.getMessage().contains("retried (timeout after "), e.getMessage());
    }

    @Test
    void aCallbackWithinTheGraceIsAllowed() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordCancelled("a");
        outcomes.recordCallback("a", "response"); // on its way when the cancel returned
        assertDoesNotThrow(() -> outcomes.assertNotCalledBackAfterCancel(Duration.ofHours(1)));
    }

    /** The second cancel of a call must not restart the clock, or it would hide what came between. */
    @Test
    void theFirstCancelCounts() throws InterruptedException {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordCancelled("a");
        Thread.sleep(60);
        outcomes.recordCancelled("a");
        outcomes.recordCallback("a", "timeout");
        assertThrows(AssertionError.class, () -> outcomes.assertNotCalledBackAfterCancel(Duration.ofMillis(50)));
    }

    @Test
    void aRunThatCancelledNothingIsNotAPass() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordCallback("a", "response");
        AssertionError e = assertThrows(AssertionError.class,
                () -> outcomes.assertNotCalledBackAfterCancel(Duration.ZERO));
        assertTrue(e.getMessage().contains("nothing was checked"), e.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> outcomes.assertNotCalledBackAfterCancel(Duration.ofMillis(-1)));
        assertThrows(NullPointerException.class, () -> outcomes.recordCancelled(null));
    }

    /** A request that arms a retry when it is sent; {@code disarm} says whether cancel stops it. */
    private static RunOutcomes cancelEachRequest(boolean disarm) throws Throwable {
        RunOutcomes outcomes = new RunOutcomes();
        AtomicLong bodies = new AtomicLong();
        ScheduledExecutorService timer = Executors.newScheduledThreadPool(2);
        try {
            AsyncTestRunner.run(AsyncTestConfig.builder().threads(4).invocations(3)
                    .timeoutMs(60_000).licenseMockMode(true).build(), () -> {
                long call = bodies.getAndIncrement();
                Future<?> retry = timer.schedule(() -> outcomes.recordCallback(call, "timeout"), 300,
                        TimeUnit.MILLISECONDS);
                outcomes.recordCallback(call, "response");
                if (disarm) {
                    retry.cancel(false);
                }
                outcomes.recordCancelled(call);
            });
        } finally {
            timer.shutdown(); // runs the timers still armed
            assertTrue(timer.awaitTermination(30, TimeUnit.SECONDS));
        }
        return outcomes;
    }

    @Test
    void aRetryLeftArmedByTheCancelIsReported() throws Throwable {
        AssertionError e = assertThrows(AssertionError.class,
                () -> cancelEachRequest(false).assertNotCalledBackAfterCancel(Duration.ofMillis(20)));
        assertTrue(e.getMessage().contains("of 12 cancelled calls were called back"), e.getMessage());
    }

    @Test
    void aRetryTheCancelStopsIsNot() throws Throwable {
        cancelEachRequest(true).assertNotCalledBackAfterCancel(Duration.ofMillis(20));
    }

    // --- state changes in an order they can happen in (#2023)

    private enum Breaker { CLOSED, OPEN, HALF_OPEN }

    private static final Map<Breaker, Set<Breaker>> BREAKER = Map.of(
            Breaker.CLOSED, Set.of(Breaker.OPEN),
            Breaker.OPEN, Set.of(Breaker.HALF_OPEN),
            Breaker.HALF_OPEN, Set.of(Breaker.OPEN, Breaker.CLOSED));

    @Test
    void anImpossibleOrderIsNamed() {
        RunOutcomes outcomes = new RunOutcomes();
        for (Breaker told : List.of(Breaker.OPEN, Breaker.HALF_OPEN, Breaker.CLOSED, Breaker.OPEN)) {
            outcomes.recordState("fine", told);
        }
        for (Breaker told : List.of(Breaker.OPEN, Breaker.OPEN, Breaker.HALF_OPEN, Breaker.HALF_OPEN)) {
            outcomes.recordState("swapped", told);
        }
        AssertionError e = assertThrows(AssertionError.class,
                () -> outcomes.assertStateOrder(Breaker.CLOSED, BREAKER));
        assertTrue(e.getMessage().startsWith("1 of 2 subjects"), e.getMessage());
        assertTrue(e.getMessage().contains("swapped (told OPEN after OPEN as change 2, 2 of 4 impossible)"),
                e.getMessage());
    }

    @Test
    void theFirstChangeIsJudgedAgainstTheInitialState() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordState("b", Breaker.HALF_OPEN);
        AssertionError e = assertThrows(AssertionError.class,
                () -> outcomes.assertStateOrder(Breaker.CLOSED, BREAKER));
        assertTrue(e.getMessage().contains("HALF_OPEN after CLOSED"), e.getMessage());
        assertDoesNotThrow(() -> outcomes.assertStateOrder(Breaker.OPEN, BREAKER));
        assertThrows(AssertionError.class, () -> outcomes.assertStateOrder(Breaker.OPEN, Map.of()),
                "a state with no entry is final");
    }

    @Test
    void theLastStateToldIsComparedWithTheActualOne() {
        RunOutcomes outcomes = new RunOutcomes();
        AssertionError never = assertThrows(AssertionError.class, () -> outcomes.assertLastState("b", Breaker.OPEN));
        assertTrue(never.getMessage().contains("never told any state"), never.getMessage());
        outcomes.recordState("b", Breaker.HALF_OPEN);
        outcomes.recordState("b", Breaker.OPEN);
        assertDoesNotThrow(() -> outcomes.assertLastState("b", Breaker.OPEN));
        AssertionError stale = assertThrows(AssertionError.class,
                () -> outcomes.assertLastState("b", Breaker.HALF_OPEN));
        assertTrue(stale.getMessage().contains("b is HALF_OPEN, but its observer was last told OPEN"),
                stale.getMessage());
        assertThrows(NullPointerException.class, () -> outcomes.assertLastState("other", null),
                "a null actual state would match a subject whose observer was told nothing");
    }

    @Test
    void subjectsThatPrintAlikeAreCountedApart() {
        RunOutcomes outcomes = new RunOutcomes();
        for (int i = 0; i < 3; i++) {
            Object breaker = new Object() {
                @Override
                public String toString() {
                    return "db";
                }
            };
            outcomes.recordState(breaker, Breaker.OPEN);
            outcomes.recordState(breaker, Breaker.OPEN);
        }
        AssertionError e = assertThrows(AssertionError.class,
                () -> outcomes.assertStateOrder(Breaker.CLOSED, BREAKER));
        assertTrue(e.getMessage().contains("3 of 3 subjects"), e.getMessage());
    }

    @Test
    void aRunThatRecordedNoStateIsNotAPass() {
        RunOutcomes outcomes = new RunOutcomes();
        AssertionError e = assertThrows(AssertionError.class,
                () -> outcomes.assertStateOrder(Breaker.CLOSED, BREAKER));
        assertTrue(e.getMessage().contains("nothing was checked"), e.getMessage());
        assertThrows(NullPointerException.class, () -> outcomes.recordState(null, Breaker.OPEN));
        assertThrows(NullPointerException.class, () -> outcomes.recordState("b", null));
    }

    /** Two workers move one switch off, on, off, ... and tell its observer after or inside the change. */
    private static RunOutcomes toggle(boolean tellUnderTheLock) throws Throwable {
        RunOutcomes outcomes = new RunOutcomes();
        AtomicLong switched = new AtomicLong();
        Object lock = new Object();
        AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(50).useVirtualThreads(false)
                .timeoutMs(60_000).licenseMockMode(true).build(), () -> {
            if (tellUnderTheLock) {
                synchronized (lock) {
                    outcomes.recordState("switch", switched.getAndIncrement() % 2 == 0 ? "on" : "off");
                }
            } else {
                boolean on = switched.getAndIncrement() % 2 == 0;
                AsyncTestContext.rendezvous(); // both have switched before either tells
                if (on) {
                    Thread.sleep(2);
                }
                outcomes.recordState("switch", on ? "on" : "off");
            }
        });
        return outcomes;
    }

    private static final Map<String, Set<String>> SWITCH = Map.of("off", Set.of("on"), "on", Set.of("off"));

    @Test
    void anObserverToldAfterTheChangeIsReported() throws Throwable {
        AssertionError e = assertThrows(AssertionError.class,
                () -> toggle(false).assertStateOrder("off", SWITCH));
        assertTrue(e.getMessage().contains("off after off"), e.getMessage());
    }

    @Test
    void anObserverToldInsideTheChangeIsNot() throws Throwable {
        toggle(true).assertStateOrder("off", SWITCH);
    }

    // --- at most once per submission (#1939)

    @Test
    void anAcceptedSubmissionThatRanOncePasses() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordSubmission("job-1", true);
        outcomes.recordSubmission("job-1", false);
        outcomes.recordRun("job-1");
        outcomes.recordSubmission("job-2", false); // refused, and nothing ran: fine
        assertDoesNotThrow(outcomes::assertRunAtMostOnce);
    }

    @Test
    void anIdThatRanTwiceIsNamed() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordSubmission("job-1", true);
        outcomes.recordSubmission("job-1", true);
        outcomes.recordRun("job-1");
        outcomes.recordRun("job-1");
        outcomes.recordSubmission("job-2", true);
        outcomes.recordRun("job-2");
        AssertionError e = assertThrows(AssertionError.class, outcomes::assertRunAtMostOnce);
        assertTrue(e.getMessage().contains("1 of 2 ids ran more than once: job-1 (ran 2 times, 2 of 2 submissions accepted)"),
                e.getMessage());
        assertTrue(!e.getMessage().contains("job-2"), "an id that ran once is not listed: " + e.getMessage());
    }

    @Test
    void anAcceptedSubmissionThatNeverRanIsNamed() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordSubmission("event-7", true);
        AssertionError e = assertThrows(AssertionError.class, outcomes::assertRunAtMostOnce);
        assertTrue(e.getMessage().contains("1 of 1 ids were accepted and never ran: event-7"), e.getMessage());
    }

    @Test
    void anIdThatRanAlthoughEverySubmissionWasRefusedIsNamed() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordSubmission("job-3", false);
        outcomes.recordSubmission("job-3", false);
        outcomes.recordRun("job-3");
        AssertionError e = assertThrows(AssertionError.class, outcomes::assertRunAtMostOnce);
        assertTrue(e.getMessage().contains("1 of 1 ids ran although every submission was refused: job-3"),
                e.getMessage());
    }

    @Test
    void twoAcceptedSubmissionsAnsweredByOneRunPass() {
        // An idempotent submit may tell both callers "accepted" for the one run it makes.
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordSubmission("job-1", true);
        outcomes.recordSubmission("job-1", true);
        outcomes.recordRun("job-1");
        assertDoesNotThrow(outcomes::assertRunAtMostOnce);
    }

    @Test
    void aRunWithNoRecordedSubmissionMayHappenOnce() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordRun(42);
        assertDoesNotThrow(outcomes::assertRunAtMostOnce);
        outcomes.recordRun(42);
        assertThrows(AssertionError.class, outcomes::assertRunAtMostOnce);
    }

    @Test
    void nullIdsAreRefused() {
        RunOutcomes outcomes = new RunOutcomes();
        assertThrows(NullPointerException.class, () -> outcomes.recordSubmission(null, true));
        assertThrows(NullPointerException.class, () -> outcomes.recordRun(null));
    }

    /**
     * Both workers of a round submit the same job id to a deduplicating executor, whose job runs on a
     * thread of its own: the guarded executor claims the id in one step, the unguarded one looks,
     * and only after both workers have looked does it claim and run.
     */
    private static RunOutcomes submitEachJobFromTwoThreads(boolean guarded) throws Throwable {
        RunOutcomes outcomes = new RunOutcomes();
        Set<Long> claimed = ConcurrentHashMap.newKeySet();
        AtomicLong bodies = new AtomicLong();
        ExecutorService jobs = Executors.newSingleThreadExecutor();
        try {
            AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(20).useVirtualThreads(false)
                    .timeoutMs(60_000).licenseMockMode(true).build(), () -> {
                long job = bodies.getAndIncrement() / 2;
                boolean accepted;
                if (guarded) {
                    accepted = claimed.add(job);
                    AsyncTestContext.rendezvous();
                } else {
                    accepted = !claimed.contains(job);
                    AsyncTestContext.rendezvous(); // both have looked before either claims
                    if (accepted) {
                        claimed.add(job);
                    }
                }
                outcomes.recordSubmission(job, accepted);
                if (accepted) {
                    jobs.submit(() -> outcomes.recordRun(job)).get();
                }
            });
        } finally {
            jobs.shutdownNow();
        }
        return outcomes;
    }

    @Test
    void anExecutorThatRunsADuplicateSubmissionIsReported() throws Throwable {
        AssertionError e = assertThrows(AssertionError.class,
                () -> submitEachJobFromTwoThreads(false).assertRunAtMostOnce());
        assertTrue(e.getMessage().contains("ran more than once"), e.getMessage());
    }

    @Test
    void anExecutorThatRefusesTheDuplicateIsNot() throws Throwable {
        submitEachJobFromTwoThreads(true).assertRunAtMostOnce();
    }

    // --- acknowledged means applied (#1938)

    @Test
    void everyAcknowledgementMatchedByTheFinalStatePasses() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordAck("a", RunOutcomes.Ack.ACKED);
        outcomes.recordAck("b", RunOutcomes.Ack.FAILED);
        outcomes.recordAck("c", RunOutcomes.Ack.UNKNOWN);
        outcomes.recordAck("d", RunOutcomes.Ack.UNKNOWN);
        assertDoesNotThrow(() -> outcomes.assertAcknowledgedApplied(List.of("a", "c", "seeded")));
    }

    @Test
    void anAcknowledgedEffectMissingFromTheFinalStateIsNamed() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordAck("credit 1", RunOutcomes.Ack.ACKED);
        outcomes.recordAck("credit 2", RunOutcomes.Ack.ACKED);
        AssertionError e = assertThrows(AssertionError.class,
                () -> outcomes.assertAcknowledgedApplied(List.of("credit 1")));
        assertTrue(e.getMessage().contains("1 of 2 acknowledged effects are missing: credit 2"), e.getMessage());
    }

    @Test
    void aFailedEffectPresentInTheFinalStateIsNamed() {
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordAck("log 3", RunOutcomes.Ack.FAILED);
        AssertionError e = assertThrows(AssertionError.class,
                () -> outcomes.assertAcknowledgedApplied(List.of("log 3")));
        assertTrue(e.getMessage().contains("1 of 1 failed effects are present: log 3"), e.getMessage());
    }

    @Test
    void anEffectPresentTwiceIsNamedWhateverItWasTold() {
        // A failed attempt that was kept, then a retry told success: the rows are there twice.
        RunOutcomes outcomes = new RunOutcomes();
        outcomes.recordAck("job 1", RunOutcomes.Ack.FAILED);
        outcomes.recordAck("job 1", RunOutcomes.Ack.ACKED);
        outcomes.recordAck("job 2", RunOutcomes.Ack.UNKNOWN);
        AssertionError e = assertThrows(AssertionError.class,
                () -> outcomes.assertAcknowledgedApplied(List.of("job 1", "job 1", "job 2", "job 2")));
        assertTrue(e.getMessage().contains("2 effects are present more than once: job 1 (FAILED, ACKED; found 2 times),"
                + " job 2 (UNKNOWN; found 2 times)"), e.getMessage());
    }

    @Test
    void nullEffectsAndAcksAreRefused() {
        RunOutcomes outcomes = new RunOutcomes();
        assertThrows(NullPointerException.class, () -> outcomes.recordAck(null, RunOutcomes.Ack.ACKED));
        assertThrows(NullPointerException.class, () -> outcomes.recordAck("a", null));
        assertThrows(NullPointerException.class, () -> outcomes.assertAcknowledgedApplied(null));
    }

    /**
     * Both workers of a round append their own entry to one list and are told it was stored. The
     * unguarded store reads the list, waits for the other worker, and writes back its copy, so one
     * acknowledged entry is lost; the guarded one appends under a lock.
     */
    private static void appendAndAcknowledge(boolean guarded) throws Throwable {
        Map<Long, List<String>> store = new ConcurrentHashMap<>();
        AtomicLong bodies = new AtomicLong();
        AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(20).useVirtualThreads(false)
                .timeoutMs(60_000).licenseMockMode(true).build(), () -> {
            long body = bodies.getAndIncrement();
            long round = body / 2;
            String entry = "entry " + body;
            RunOutcomes outcomes = ROUND_LEDGERS.computeIfAbsent(guarded + " " + round, k -> new RunOutcomes());
            if (guarded) {
                synchronized (store) {
                    List<String> copy = new ArrayList<>(store.getOrDefault(round, List.of()));
                    copy.add(entry);
                    store.put(round, copy);
                }
                AsyncTestContext.rendezvous();
            } else {
                List<String> copy = new ArrayList<>(store.getOrDefault(round, List.of()));
                AsyncTestContext.rendezvous(); // both have read before either writes back
                copy.add(entry);
                store.put(round, copy);
            }
            outcomes.recordAck(entry, RunOutcomes.Ack.ACKED);
            AsyncTestContext.rendezvous(); // both have been told their entry is stored
            if (body % 2 == 0) {
                outcomes.assertAcknowledgedApplied(store.get(round));
            }
        });
    }

    private static final Map<String, RunOutcomes> ROUND_LEDGERS = new ConcurrentHashMap<>();

    @Test
    void aStoreThatLosesAnAcknowledgedWriteIsReported() {
        Throwable e = assertThrows(Throwable.class, () -> appendAndAcknowledge(false));
        assertTrue(String.valueOf(e.getMessage()).contains("acknowledged effects are missing")
                || String.valueOf(e.getCause()).contains("acknowledged effects are missing"), String.valueOf(e));
    }

    @Test
    void aStoreThatAppliesEveryAcknowledgedWriteIsNot() throws Throwable {
        appendAndAcknowledge(true);
    }
}
