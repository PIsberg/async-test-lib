package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The agent feed of {@code DEADLINE_OUTLIVED_MUTATION} (#2186), driven through the hooks the agent
 * weaves: a task handed over by {@code supplyAsync}, bounded by {@code orTimeout},
 * {@code completeOnTimeout} or a timed {@code get}, that writes state it was handed after the
 * deadline passed is reported; a write before the deadline, or to an object the task made itself,
 * is not.
 */
class AgentDeadlineHooksTest {

    /** State the attempts are handed: captured by their suppliers, so shared with the caller. */
    private final Map<String, Integer> ledger = new ConcurrentHashMap<>();

    @BeforeEach
    void install() {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder()
                .detectAll(false).detectDeadlineOutlivedMutation(true).build()));
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    private static boolean reported() {
        return AsyncTestContext.deadlineOutlivedMutationDetector().analyze().hasIssues();
    }

    /**
     * Counted down when the attempt starts. The deadline goes on only after it: a future the
     * timeout completes before its task starts never runs the supplier at all
     * ({@code AsyncSupply.run} skips a completed dependent), as a busy common pool showed in CI.
     */
    private final CountDownLatch started = new CountDownLatch(1);

    /** {@return a supplier that says it started, waits for {@code go}, then runs {@code write}} */
    private Supplier<Object> after(CountDownLatch go, Runnable write) {
        return () -> {
            started.countDown();
            try {
                go.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            write.run();
            return "done";
        };
    }

    @Test
    void aWriteToHandedStateAfterAnOrTimeoutFiredIsReported() throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        CompletableFuture<Object> attempt = AgentConcurrencyUtilHooks.supplyAsync(
                after(go, () -> AgentCollectionHooks.mapPut(cast(ledger), "charge", 1)));
        assertTrue(started.await(10, TimeUnit.SECONDS), "the attempt never started");
        CompletableFuture<Object> bounded = AgentConcurrencyUtilHooks.orTimeout(attempt, 1, TimeUnit.MILLISECONDS);
        ExecutionException late = assertThrows(ExecutionException.class, bounded::get);
        assertTrue(late.getCause() instanceof TimeoutException);
        go.countDown();
        awaitWritten();
        assertTrue(reported(), "the attempt put into the ledger it was handed after its orTimeout fired");
    }

    @Test
    void theSameWriteBeforeTheDeadlineIsNotReported() throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        go.countDown();
        CompletableFuture<Object> attempt = AgentConcurrencyUtilHooks.supplyAsync(
                after(go, () -> AgentCollectionHooks.mapPut(cast(ledger), "charge", 1)));
        assertTrue(started.await(10, TimeUnit.SECONDS), "the attempt never started");
        CompletableFuture<Object> bounded = AgentConcurrencyUtilHooks.orTimeout(attempt, 10, TimeUnit.SECONDS);
        assertEquals("done", bounded.get());
        assertFalse(reported(), "the write landed well inside the deadline");
    }

    @Test
    void aLateWriteToAnObjectTheTaskMadeItselfIsNotReported() throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        CompletableFuture<Object> attempt = AgentConcurrencyUtilHooks.supplyAsync(after(go, () -> {
            List<Object> scratch = new ArrayList<>();
            AgentCollectionHooks.collectionAdd(scratch, "line");
        }));
        assertTrue(started.await(10, TimeUnit.SECONDS), "the attempt never started");
        CompletableFuture<Object> bounded = AgentConcurrencyUtilHooks.orTimeout(attempt, 1, TimeUnit.MILLISECONDS);
        assertThrows(ExecutionException.class, bounded::get);
        go.countDown();
        awaitWritten();
        assertFalse(reported(), "the list was the task's own scratch, never handed to anyone");
    }

    @Test
    void aTimedGetThatTimedOutMakesTheAttemptsLaterWritesLate() throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        CompletableFuture<Object> attempt = AgentConcurrencyUtilHooks.supplyAsync(
                after(go, () -> AgentCollectionHooks.mapPut(cast(ledger), "charge", 1)));
        assertTrue(started.await(10, TimeUnit.SECONDS), "the attempt never started");
        assertThrows(TimeoutException.class,
                () -> AgentConcurrencyUtilHooks.get(cast(attempt), 1, TimeUnit.MILLISECONDS));
        go.countDown();
        attempt.get(10, TimeUnit.SECONDS);
        assertTrue(reported(), "the caller stopped waiting, and the attempt then wrote the ledger");
    }

    @Test
    void aCompleteOnTimeoutThatSubstitutedItsValueMakesLaterWritesLate() throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        CompletableFuture<Object> attempt = AgentConcurrencyUtilHooks.supplyAsync(
                after(go, () -> AgentCollectionHooks.mapPut(cast(ledger), "charge", 1)));
        assertTrue(started.await(10, TimeUnit.SECONDS), "the attempt never started");
        CompletableFuture<Object> bounded = AgentConcurrencyUtilHooks.completeOnTimeout(attempt, "fallback", 1,
                TimeUnit.MILLISECONDS);
        assertEquals("fallback", bounded.get());
        go.countDown();
        awaitWritten();
        assertTrue(reported(), "the fallback answered the caller, and the attempt then wrote the ledger");
    }

    /** A blocking queue the attempts are handed (#2206 review): its offer and poll are writes too. */
    private final java.util.concurrent.BlockingQueue<Object> outbox = new java.util.concurrent.LinkedBlockingQueue<>();

    /** {@code write}, made after the caller's timed get gave up on the attempt. */
    private void lateAfterATimedGet(Runnable write) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        CompletableFuture<Object> attempt = AgentConcurrencyUtilHooks.supplyAsync(after(go, write));
        assertTrue(started.await(10, TimeUnit.SECONDS), "the attempt never started");
        assertThrows(TimeoutException.class,
                () -> AgentConcurrencyUtilHooks.get(cast(attempt), 1, TimeUnit.MILLISECONDS));
        go.countDown();
        attempt.get(10, TimeUnit.SECONDS);
    }

    @Test
    void aLateOfferToAHandedBlockingQueueIsReported() throws Exception {
        lateAfterATimedGet(() -> AgentConcurrencyUtilHooks.offer(cast(outbox), "charge"));
        assertTrue(reported(), "a call typed BlockingQueue is late as one typed Queue is");
    }

    @Test
    void aLateTimedOfferToAHandedBlockingQueueIsReported() throws Exception {
        lateAfterATimedGet(() -> {
            try {
                AgentConcurrencyUtilHooks.offer(cast(outbox), "charge", 1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(reported(), "a timed offer is a write as the plain one is");
    }

    @Test
    void aLatePollOfAHandedBlockingQueueIsReported() throws Exception {
        outbox.add("charge");
        lateAfterATimedGet(() -> AgentConcurrencyUtilHooks.poll(cast(outbox)));
        assertTrue(reported(), "a poll takes from the queue it was handed, a write as Queue.poll is");
    }

    @Test
    void aLateTimedPollOfAHandedBlockingQueueIsReported() throws Exception {
        outbox.add("charge");
        lateAfterATimedGet(() -> {
            try {
                AgentConcurrencyUtilHooks.poll(cast(outbox), 1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(reported(), "a timed poll is a write as the plain one is");
    }

    /** Waits until the attempt's write has landed in the ledger, or the task has had ample time. */
    private void awaitWritten() throws InterruptedException {
        for (int i = 0; i < 500 && ledger.isEmpty(); i++) {
            Thread.sleep(10);
        }
        Thread.sleep(50);
    }

    @SuppressWarnings("unchecked")
    private static <T> T cast(Object o) {
        return (T) o;
    }
}
