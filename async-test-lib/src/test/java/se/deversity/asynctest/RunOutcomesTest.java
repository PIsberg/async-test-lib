package se.deversity.asynctest;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
}
