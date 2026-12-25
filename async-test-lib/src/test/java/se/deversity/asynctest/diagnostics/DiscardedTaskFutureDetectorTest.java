package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A future whose task a {@code ThreadPoolExecutor} dropped without a word (#2232). Every case runs a
 * real pool: one worker held on a latch, a queue of one, and submissions beyond both.
 */
class DiscardedTaskFutureDetectorTest {

    private final DiscardedTaskFutureDetector detector = new DiscardedTaskFutureDetector();
    private final CountDownLatch gate = new CountDownLatch(1);
    private final List<ThreadPoolExecutor> pools = new ArrayList<>();

    @AfterEach
    void stopPools() {
        gate.countDown();
        pools.forEach(ThreadPoolExecutor::shutdownNow);
    }

    private ThreadPoolExecutor pool(int queue, RejectedExecutionHandler handler) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queue), handler);
        pools.add(pool);
        return pool;
    }

    /** Submits a task that waits for the gate, records it, and returns its future. */
    private Future<?> submit(ThreadPoolExecutor pool) {
        Future<?> future = pool.submit(() -> {
            gate.await();
            return "done";
        });
        detector.recordSubmitted(pool, future, "loader");
        return future;
    }

    /** Holds the one worker, so what is submitted next can only queue or be rejected. */
    private void occupyTheWorker(ThreadPoolExecutor pool) throws InterruptedException {
        CountDownLatch running = new CountDownLatch(1);
        Future<?> future = pool.submit(() -> {
            running.countDown();
            gate.await();
            return "done";
        });
        detector.recordSubmitted(pool, future, "loader");
        running.await();
    }

    private void finish(ThreadPoolExecutor pool) throws InterruptedException {
        gate.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS), "the pool ended");
    }

    private List<Violation> findings() {
        return detector.analyze().structuredViolations;
    }

    private Violation onlyFinding(String issue, IssueSeverity severity) {
        List<Violation> found = findings();
        assertEquals(1, found.size(), found::toString);
        assertEquals(issue, found.get(0).attributes().get("issue"));
        assertEquals(severity, found.get(0).severity());
        return found.get(0);
    }

    @Test
    void aWaitOnADiscardedTaskIsHigh() throws InterruptedException {
        ThreadPoolExecutor pool = pool(1, new ThreadPoolExecutor.DiscardPolicy());
        occupyTheWorker(pool);
        submit(pool);
        Future<?> dropped = submit(pool);
        detector.recordWait(dropped);
        assertThrows(TimeoutException.class, () -> dropped.get(20, TimeUnit.MILLISECONDS));
        finish(pool);

        assertFalse(dropped.isDone(), "premise: the pool ended and the future never completed");
        Violation v = onlyFinding("waitOnDiscardedTask", IssueSeverity.HIGH);
        assertEquals("loader", v.attributes().get("pool"));
        assertEquals("DiscardPolicy", v.attributes().get("policy"));
        assertEquals("1", v.attributes().get("discarded"));
    }

    @Test
    void aDiscardedTaskNobodyWaitedForIsMedium() throws InterruptedException {
        ThreadPoolExecutor pool = pool(1, new ThreadPoolExecutor.DiscardPolicy());
        occupyTheWorker(pool);
        submit(pool);
        submit(pool);
        submit(pool);
        finish(pool);

        assertEquals("2", onlyFinding("discardedTask", IssueSeverity.MEDIUM).attributes().get("discarded"));
    }

    @Test
    void theOldestTaskEvictedFromTheQueueIsReported() throws InterruptedException {
        ThreadPoolExecutor pool = pool(1, new ThreadPoolExecutor.DiscardOldestPolicy());
        occupyTheWorker(pool);
        Future<?> evicted = submit(pool);
        Future<?> last = submit(pool);
        detector.recordWait(evicted);
        finish(pool);

        assertTrue(last.isDone() && !evicted.isDone(), "premise: the newer task took the older one's place");
        assertEquals("DiscardOldestPolicy",
                onlyFinding("waitOnDiscardedTask", IssueSeverity.HIGH).attributes().get("policy"));
    }

    @Test
    void aTaskDiscardedWhileTheWorkerStillRunsIsReported() throws InterruptedException {
        ThreadPoolExecutor pool = pool(1, new ThreadPoolExecutor.DiscardPolicy());
        occupyTheWorker(pool);
        submit(pool);
        detector.recordWait(submit(pool));
        detector.recordWait(submit(pool));

        // One worker can hold one task, and two futures are outside the queue and undone.
        assertTrue(Integer.parseInt(String.valueOf(onlyFinding("waitOnDiscardedTask", IssueSeverity.HIGH)
                .attributes().get("discarded"))) >= 1);
    }

    @Test
    void runningAndQueuedTasksAreSilent() throws InterruptedException {
        ThreadPoolExecutor pool = pool(4, new ThreadPoolExecutor.DiscardPolicy());
        detector.recordWait(submit(pool));
        detector.recordWait(submit(pool));
        submit(pool);

        assertTrue(findings().isEmpty(), findings()::toString);
        finish(pool);
        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void whatShutdownNowHandedBackIsSilent() throws InterruptedException {
        ThreadPoolExecutor pool = pool(4, new ThreadPoolExecutor.DiscardPolicy());
        occupyTheWorker(pool);
        Future<?> queued = submit(pool);
        detector.recordWait(queued);
        assertEquals(1, pool.shutdownNow().size());
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));

        assertFalse(queued.isDone(), "premise: shutdownNow left it undone, and said so to its caller");
        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void whatShutdownNowHandedBackFromADiscardOldestPoolIsSilent() throws InterruptedException {
        ThreadPoolExecutor pool = pool(4, new ThreadPoolExecutor.DiscardOldestPolicy());
        occupyTheWorker(pool);
        submit(pool);
        submit(pool);
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void policiesThatTellTheCallerAreSilent() throws InterruptedException {
        ThreadPoolExecutor inline = pool(1, (task, pool) -> task.run());
        Future<String> ran = inline.submit(() -> "ran");
        detector.recordSubmitted(inline, ran, "custom");
        ThreadPoolExecutor callerRuns = pool(1, new ThreadPoolExecutor.CallerRunsPolicy());
        Future<String> first = callerRuns.submit(() -> "ran");
        detector.recordSubmitted(callerRuns, first, "callerRuns");
        finish(inline);
        finish(callerRuns);

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aFutureTheCallerDroppedIsSilent() throws InterruptedException {
        ThreadPoolExecutor pool = pool(1, new ThreadPoolExecutor.DiscardPolicy());
        occupyTheWorker(pool);
        submit(pool);
        detector.recordResultDropped(submit(pool));
        finish(pool);

        assertTrue(findings().isEmpty(), () -> "fire and forget is what DiscardPolicy is for: " + findings());
    }

    @Test
    void aCancelledFutureIsSilent() throws InterruptedException {
        ThreadPoolExecutor pool = pool(1, new ThreadPoolExecutor.DiscardPolicy());
        occupyTheWorker(pool);
        submit(pool);
        submit(pool).cancel(false);
        finish(pool);

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aCompletableFutureIsFollowedByTheTaskItQueued() throws InterruptedException {
        ThreadPoolExecutor pool = pool(1, new ThreadPoolExecutor.DiscardPolicy());
        occupyTheWorker(pool);
        submit(pool);
        AtomicReference<Runnable> queued = new AtomicReference<>();
        CompletableFuture<String> dropped = CompletableFuture.supplyAsync(() -> "never", task -> {
            queued.set(task);
            pool.execute(task);
        });
        detector.recordObservedSubmitted(pool, queued.get(), dropped);
        detector.recordWait(dropped);
        finish(pool);

        onlyFinding("waitOnDiscardedTask", IssueSeverity.HIGH);
    }

    @Test
    void aPoolWithItsOwnExecuteIsNotJudged() throws InterruptedException {
        // Its queue holds a wrapper, so the future's absence from the queue says nothing.
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(4), new ThreadPoolExecutor.DiscardPolicy()) {
            @Override
            public void execute(Runnable command) {
                super.execute(() -> command.run());
            }
        };
        pools.add(pool);
        occupyTheWorker(pool);
        submit(pool);
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void anUnboundedQueueAndNullsAreSilent() throws InterruptedException {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), new ThreadPoolExecutor.DiscardPolicy());
        pools.add(pool);
        submit(pool);
        detector.recordSubmitted(null, null, null);
        detector.recordSubmitted(pool, null, null);
        detector.recordSubmitted(pool, new CompletableFuture<>(), null);
        detector.recordObservedSubmitted(null, null, null);
        detector.recordWait(null);
        detector.recordResultDropped(null);
        finish(pool);

        DiscardedTaskFutureDetector.Report report = detector.analyze();
        assertFalse(report.hasIssues(), report::toString);
        assertFalse(report.toString().isBlank());
    }

    /** Calls {@code invokeAll} with {@code count} tasks on a thread of its own, which ends when interrupted. */
    private Thread inInvokeAll(ThreadPoolExecutor pool, int count) throws InterruptedException {
        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            tasks.add(() -> {
                gate.await();
                return "done";
            });
        }
        DiscardedTaskFutureDetector.InvokeAllCall<String> call = detector.invokeAllStarts(pool, tasks);
        assertNotNull(call, "premise: the pool's handler drops in silence");
        Thread caller = new Thread(() -> {
            try {
                pool.invokeAll(call.tasks());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                detector.invokeAllEnded(call);
            }
        });
        caller.start();
        while (caller.getState() != Thread.State.WAITING) {
            Thread.onSpinWait();
        }
        return caller;
    }

    private static void interruptAndJoin(Thread caller) throws InterruptedException {
        caller.interrupt();
        caller.join();
    }

    /** #2240: the caller never gets the futures, so the call is judged by its tasks. */
    @Test
    void tasksDroppedInsideInvokeAllAreReportedOnce() throws InterruptedException {
        ThreadPoolExecutor pool = pool(1, new ThreadPoolExecutor.DiscardPolicy());
        Thread caller = inInvokeAll(pool, 4); // one runs, one queues, two are dropped
        detector.markRoundTimedOut();
        interruptAndJoin(caller);

        Violation v = onlyFinding("waitOnDiscardedTask", IssueSeverity.HIGH);
        assertEquals("2", v.attributes().get("discarded"));
        assertTrue(v.toString().contains("invokeAll"), v::toString);
    }

    @Test
    void anInvokeAllStillWaitingAtTheEndIsReported() throws InterruptedException {
        ThreadPoolExecutor pool = pool(1, new ThreadPoolExecutor.DiscardOldestPolicy());
        Thread caller = inInvokeAll(pool, 3);

        assertEquals("1", onlyFinding("waitOnDiscardedTask", IssueSeverity.HIGH).attributes().get("discarded"));
        interruptAndJoin(caller);
    }

    @Test
    void aSlowInvokeAllWhoseTasksAllRunOrQueueIsSilent() throws InterruptedException {
        ThreadPoolExecutor pool = pool(4, new ThreadPoolExecutor.DiscardPolicy());
        Thread caller = inInvokeAll(pool, 5);
        detector.markRoundTimedOut();
        interruptAndJoin(caller); // which cancels the queued tasks: the worker then takes them unrun
        finish(pool);

        assertTrue(findings().isEmpty(), () -> findings().toString());
    }

    @Test
    void anInvokeAllThatReturnedIsSilent() throws InterruptedException {
        ThreadPoolExecutor pool = pool(4, new ThreadPoolExecutor.DiscardPolicy());
        Thread caller = inInvokeAll(pool, 5);
        gate.countDown();
        caller.join();

        assertTrue(findings().isEmpty(), () -> findings().toString());
    }

    @Test
    void anInvokeAllWhoseTasksShutdownNowHandedBackIsSilent() throws InterruptedException {
        ThreadPoolExecutor pool = pool(4, new ThreadPoolExecutor.DiscardPolicy());
        Thread caller = inInvokeAll(pool, 5);
        pool.shutdownNow();

        assertTrue(findings().isEmpty(), () -> findings().toString());
        interruptAndJoin(caller);
    }

    /** Takes the worker and one queue slot with tasks no future was asked for; returns the queued one. */
    private Runnable othersHold(ThreadPoolExecutor pool) throws InterruptedException {
        CountDownLatch running = new CountDownLatch(1);
        pool.execute(() -> {
            running.countDown();
            try {
                gate.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        running.await();
        Runnable queued = () -> { };
        pool.execute(queued);
        return queued;
    }

    /**
     * A worker the pool started without a task counts as active until its thread first unlocks it
     * (#2244 review). The threads here wait to run until the call has handed its tasks over, so the
     * baseline is read while every worker is in that state.
     */
    @Test
    void workersStartedBeforeTheCallAreNotTakenForTasksBegun() throws InterruptedException {
        CountDownLatch go = new CountDownLatch(1);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(4, 4, 1, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4),
                task -> new Thread(() -> {
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    task.run();
                }), new ThreadPoolExecutor.DiscardPolicy());
        pools.add(pool);
        pool.prestartAllCoreThreads();
        Thread caller = inInvokeAll(pool, 4); // all four run: nothing is dropped
        go.countDown();
        while (!pool.getQueue().isEmpty()) {
            Thread.onSpinWait();
        }
        detector.markRoundTimedOut();
        interruptAndJoin(caller);

        assertTrue(findings().isEmpty(), () -> findings().toString());
    }

    /** A later call's drop counts from its own start, not the oldest call's, on a pool busy meanwhile (#2244 review). */
    @Test
    void aLaterCallsDropIsCountedFromItsOwnStart() throws Exception {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 1, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1),
                new ThreadPoolExecutor.DiscardPolicy());
        pools.add(pool);
        Thread older = inInvokeAll(pool, 1); // runs, holding one worker
        for (int i = 0; i < 10; i++) {
            pool.submit(() -> { }).get(); // others' traffic on the other worker
        }
        CountDownLatch running = new CountDownLatch(1);
        pool.execute(() -> {
            running.countDown();
            try {
                gate.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        running.await();
        Thread later = inInvokeAll(pool, 3); // one queues, two are dropped
        detector.markRoundTimedOut();
        interruptAndJoin(later);
        interruptAndJoin(older);

        assertEquals("2", onlyFinding("waitOnDiscardedTask", IssueSeverity.HIGH).attributes().get("discarded"));
    }

    /** #2244: the worker and the queue slot are other callers', so neither stands for one of the call's tasks. */
    @Test
    void tasksDroppedWhileOthersKeepThePoolBusyAreCounted() throws InterruptedException {
        ThreadPoolExecutor pool = pool(1, new ThreadPoolExecutor.DiscardPolicy());
        othersHold(pool);
        Thread caller = inInvokeAll(pool, 2);
        detector.markRoundTimedOut();
        interruptAndJoin(caller);

        assertEquals("2", onlyFinding("waitOnDiscardedTask", IssueSeverity.HIGH).attributes().get("discarded"));
    }

    /** Two calls on one pool are counted together, from the first one's start. */
    @Test
    void whatTwoInvokeAllCallsLostIsCountedOnce() throws InterruptedException {
        ThreadPoolExecutor pool = pool(1, new ThreadPoolExecutor.DiscardPolicy());
        Thread first = inInvokeAll(pool, 2); // one runs, one queues
        Thread second = inInvokeAll(pool, 2); // both are dropped
        detector.markRoundTimedOut();
        interruptAndJoin(first);
        interruptAndJoin(second);

        assertEquals("2", onlyFinding("waitOnDiscardedTask", IssueSeverity.HIGH).attributes().get("discarded"));
    }

    @Test
    void aTaskOfAnotherCallerEvictedByAnInvokeAllIsNotOneOfItsOwn() throws InterruptedException {
        ThreadPoolExecutor pool = pool(1, new ThreadPoolExecutor.DiscardOldestPolicy());
        othersHold(pool);
        Thread caller = inInvokeAll(pool, 1); // takes the queue slot
        detector.markRoundTimedOut();
        interruptAndJoin(caller);

        assertTrue(findings().isEmpty(), () -> findings().toString());
    }

    @Test
    void aTaskOfAnotherCallerTakenOutOfTheQueueIsNotOneTheInvokeAllLost() throws InterruptedException {
        ThreadPoolExecutor pool = pool(2, new ThreadPoolExecutor.DiscardPolicy());
        Runnable queued = othersHold(pool);
        Thread caller = inInvokeAll(pool, 1);
        assertTrue(pool.remove(queued), "premise: it was still queued");
        detector.markRoundTimedOut();
        interruptAndJoin(caller);

        assertTrue(findings().isEmpty(), () -> findings().toString());
    }

    @Test
    void anInvokeAllOnAPoolThatTellsItsCallersIsNotFollowed() {
        List<Callable<String>> tasks = List.of(() -> "done");
        assertNull(detector.invokeAllStarts(null, tasks));
        assertNull(detector.invokeAllStarts(pool(1, new ThreadPoolExecutor.DiscardPolicy()), null));
        ThreadPoolExecutor silent = pool(1, new ThreadPoolExecutor.DiscardPolicy());
        DiscardedTaskFutureDetector.InvokeAllCall<String> missing =
                detector.invokeAllStarts(silent, Collections.<Callable<String>>singletonList(null));
        assertNotNull(missing);
        assertThrows(NullPointerException.class, () -> silent.invokeAll(missing.tasks()),
                "the pool refuses a missing task itself");
        detector.invokeAllEnded(missing);
        assertNull(detector.invokeAllStarts(pool(1, new ThreadPoolExecutor.CallerRunsPolicy()), tasks));
        ThreadPoolExecutor neverFull = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                new ThreadPoolExecutor.DiscardPolicy());
        pools.add(neverFull);
        assertNull(detector.invokeAllStarts(neverFull, tasks), "an unbounded queue refuses nothing");
        ThreadPoolExecutor ownFutures = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1),
                new ThreadPoolExecutor.DiscardPolicy()) { };
        pools.add(ownFutures);
        assertNull(detector.invokeAllStarts(ownFutures, tasks), "a subclass may make its own futures");
    }

    @Test
    void aTaskStillRunningHoldsNoneOfTheOthers() throws InterruptedException {
        DiscardedTaskFutureDetector.InvokeAllCall<String> call = detector.invokeAllStarts(
                pool(1, new ThreadPoolExecutor.DiscardPolicy()), new ArrayList<>(List.of(() -> "v")));
        assertNotNull(call, "premise: the pool's handler drops in silence");
        Callable<String> running = call.tasks().iterator().next(); // all that its thread has of the call
        detector.invokeAllEnded(call);
        WeakReference<Object> ended = new WeakReference<>(call);
        call = null;
        for (int i = 0; i < 100 && !ended.refersTo(null); i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertTrue(ended.refersTo(null), "the call holds the collection, and that every task");
        assertNotNull(running);
    }

    @Test
    void theReportNamesTheFix() throws InterruptedException {
        ThreadPoolExecutor pool = pool(1, new ThreadPoolExecutor.DiscardPolicy());
        occupyTheWorker(pool);
        submit(pool);
        submit(pool);
        finish(pool);

        String text = detector.analyze().toString();
        assertTrue(text.contains("AbortPolicy") && text.contains("CallerRunsPolicy"), text);
    }
}
