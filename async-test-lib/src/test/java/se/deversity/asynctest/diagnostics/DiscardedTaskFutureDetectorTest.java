package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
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
