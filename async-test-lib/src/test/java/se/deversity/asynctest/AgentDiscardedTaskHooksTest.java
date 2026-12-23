package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hooks that feed {@code DISCARDED_TASK_FUTURE} (#2232), called as woven code calls them, on a
 * pool whose one worker and one queue slot are taken.
 */
class AgentDiscardedTaskHooksTest {

    private final CountDownLatch gate = new CountDownLatch(1);
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), new ThreadPoolExecutor.DiscardPolicy());

    @BeforeEach
    void installAndFillThePool() throws InterruptedException {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.DISCARDED_TASK_FUTURE}).build()));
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
        pool.execute(() -> { });
    }

    @AfterEach
    void uninstall() {
        gate.countDown();
        pool.shutdownNow();
        AsyncTestContext.uninstall();
    }

    private List<Violation> findingsOnceThePoolEnded() throws InterruptedException {
        gate.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        return AsyncTestContext.discardedTaskFutureDetector().analyze().structuredViolations;
    }

    private void assertWaitReported(Future<?> future) throws InterruptedException {
        List<Violation> found = findingsOnceThePoolEnded();
        assertTrue(!future.isDone(), "premise: nothing completed the future");
        assertEquals(1, found.size(), found::toString);
        assertEquals("waitOnDiscardedTask", found.get(0).attributes().get("issue"));
    }

    private static void timesOut(Future<Object> future) {
        assertThrows(TimeoutException.class,
                () -> AgentConcurrencyUtilHooks.get(future, 10, TimeUnit.MILLISECONDS));
    }

    @Test
    void aSubmittedCallable() throws InterruptedException {
        Future<Object> future = AgentConcurrencyUtilHooks.submit(pool, () -> "never");
        timesOut(future);
        assertWaitReported(future);
    }

    @Test
    void aSubmittedRunnableWithAResult() throws InterruptedException {
        Future<Object> future = AgentConcurrencyUtilHooks.submit(pool, () -> { }, "result");
        timesOut(future);
        assertWaitReported(future);
    }

    @Test
    void aSubmittedRunnableNobodyWaitedFor() throws InterruptedException {
        Runnable task = () -> { };
        AgentConcurrencyUtilHooks.submit(pool, task);
        List<Violation> found = findingsOnceThePoolEnded();
        assertEquals("discardedTask", found.get(0).attributes().get("issue"));
    }

    @Test
    void aSupplyAsync() throws InterruptedException {
        CompletableFuture<Object> future = AgentConcurrencyUtilHooks.supplyAsync(() -> "never", pool);
        timesOut(future);
        assertWaitReported(future);
    }

    @Test
    void aRunAsyncJoined() throws InterruptedException {
        CompletableFuture<Void> future = AgentConcurrencyUtilHooks.runAsync(() -> { }, pool);
        @SuppressWarnings("unchecked")
        CompletableFuture<Object> joined = (CompletableFuture<Object>) (CompletableFuture<?>) future;
        AsyncTestContext context = AsyncTestContext.get();
        Thread waiter = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                AgentConcurrencyUtilHooks.join(joined);
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        waiter.start();
        while (waiter.getState() != Thread.State.WAITING) {
            Thread.onSpinWait();
        }
        assertWaitReported(future);
        future.complete(null);
        waiter.join();
    }

    /** Its futures never reach the caller, so the call itself is followed (#2240). */
    @Test
    void anInvokeAllThatNeverReturns() throws InterruptedException {
        AsyncTestContext context = AsyncTestContext.get();
        Thread caller = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                AgentConcurrencyUtilHooks.invokeAll(pool, List.of(() -> "never", () -> "nor", () -> "this"));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        caller.start();
        while (caller.getState() != Thread.State.WAITING) {
            Thread.onSpinWait();
        }
        List<Violation> found = AsyncTestContext.discardedTaskFutureDetector().analyze().structuredViolations;
        caller.interrupt();
        caller.join();

        assertEquals(1, found.size(), found::toString);
        assertEquals("waitOnDiscardedTask", found.get(0).attributes().get("issue"));
        assertEquals("3", found.get(0).attributes().get("discarded"), "others hold the worker and the queue slot (#2244)");
    }

    @Test
    void anInvokeAllThatReturns() throws Exception {
        gate.countDown();
        while (pool.getActiveCount() > 0 || !pool.getQueue().isEmpty()) {
            Thread.onSpinWait();
        }
        // One task: a second could find the queue slot still taken by the first, and be dropped.
        List<Future<Object>> results = AgentConcurrencyUtilHooks.invokeAll(pool, List.of(() -> "one"));

        assertEquals("one", results.get(0).get());
        assertTrue(findingsOnceThePoolEnded().isEmpty());
    }

    @Test
    void futuresTheCallerDroppedAreSilent() throws InterruptedException {
        Runnable task = () -> { };
        AgentConcurrencyUtilHooks.submitResultDiscarded(AgentConcurrencyUtilHooks.submit(pool, task));
        AgentConcurrencyUtilHooks.asyncResultDiscarded(AgentConcurrencyUtilHooks.runAsync(task, pool));

        List<Violation> found = findingsOnceThePoolEnded();
        assertTrue(found.isEmpty(), found::toString);
    }

    @Test
    void otherExecutorsAndAThrowPassThrough() throws Exception {
        assertEquals("ran", AgentConcurrencyUtilHooks.supplyAsync(() -> "ran", Runnable::run).get());
        assertEquals("ran", AgentConcurrencyUtilHooks.supplyAsync(() -> "ran", ForkJoinPool.commonPool()).get());
        assertThrows(NullPointerException.class, () -> AgentConcurrencyUtilHooks.runAsync(() -> { }, null));
        IllegalStateException refusal = new IllegalStateException("refused");
        assertEquals(refusal, assertThrows(IllegalStateException.class,
                () -> AgentConcurrencyUtilHooks.runAsync(() -> { }, task -> {
                    throw refusal;
                })));
        List<Violation> found = findingsOnceThePoolEnded();
        assertTrue(found.isEmpty(), found::toString);
    }
}
