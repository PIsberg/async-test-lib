package se.deversity.asynctest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whom a {@code FutureTask} of the program's own orders when a hook runs it (#1307, #2290): whoever finds it done, after
 * the one run that made it so, and after nothing else.
 */
@Timeout(60)
class FutureTaskRunsTest {

    private static final class Box {
        int value;
    }

    private final Box box = new Box();
    private final RaceConditionDetector detector = new RaceConditionDetector();

    private void update(String field) {
        detector.recordFieldRead(box, field);
        box.value++;
        detector.recordFieldWrite(box, field);
    }

    private List<String> reported() {
        String report = detector.analyzeRaceConditions().toString();
        return List.of("before", "in the task", "after").stream().filter(field -> report.contains("." + field + ": ")).toList();
    }

    /** A step that may throw. */
    private interface Step {
        void run() throws Exception;
    }

    private static final class Running {
        private final AtomicReference<@Nullable Throwable> failed = new AtomicReference<>();
        private final Thread thread;

        Running(Step step) {
            thread = new Thread(() -> {
                try {
                    step.run();
                } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - asserted on the test thread
                    failed.set(thrown);
                }
            });
            thread.start();
        }

        void end() throws InterruptedException {
            thread.join();
            assertNull(failed.get(), () -> "a step failed: " + failed.get());
        }
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(30, TimeUnit.SECONDS));
    }

    @SuppressWarnings("unchecked")
    private static <T> T erased(Object value) {
        return (T) value;
    }

    private static void run(FutureTask<?> task) {
        AgentConcurrencyUtilHooks.futureTaskRun(erased(task));
    }

    @Test
    @DisplayName("a task may ask for its own value once it is done")
    void aTaskThatAsksItselfIsNotKeptWaiting() throws InterruptedException {
        long start = System.nanoTime();
        for (int i = 0; i < 20; i++) {
            FutureTask<Integer> task = new FutureTask<>(() -> 1) {
                @Override
                protected void done() {
                    try {
                        assertEquals(1, AgentConcurrencyUtilHooks.get(erased(this)));
                        assertTrue(AgentConcurrencyUtilHooks.isDone(this));
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                }
            };
            new Running(() -> run(task)).end();
        }
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(took < 1_500, took + " ms for 20 tasks, each of which waited for itself");
    }

    @Test
    @DisplayName("nobody asks a task for its hash or whether it equals another")
    void aTaskIsKnownByWhichItIs() throws Exception {
        class Unhashable extends FutureTask<Integer> {
            Unhashable(Callable<Integer> work) {
                super(work);
            }

            @Override
            public int hashCode() {
                throw new UnsupportedOperationException("not asked by the program");
            }

            @Override
            public boolean equals(Object other) {
                throw new UnsupportedOperationException("not asked by the program");
            }
        }
        FutureTask<Integer> run = new Unhashable(() -> 1);
        new Running(() -> run(run)).end();
        assertEquals(1, AgentConcurrencyUtilHooks.get(erased(run)));

        FutureTask<Integer> started = new Unhashable(() -> 2);
        AgentThreadHooks.threadTarget(started);
        Thread thread = new Thread(started);
        AgentThreadHooks.threadConstructed(thread);
        thread.start();
        assertEquals(2, AgentConcurrencyUtilHooks.get(erased(started)));
        thread.join();
    }

    @Test
    @DisplayName("of two threads that run one task, the one that did not do it orders nobody, and hides nothing")
    void onlyTheRunThatMadeItDoneCounts() throws InterruptedException {
        CountDownLatch inTheTask = new CountDownLatch(1);
        CountDownLatch otherLeft = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        FutureTask<Integer> task = new FutureTask<>(() -> {
            inTheTask.countDown();
            await(otherLeft);
            update("in the task");
            return 1;
        }) {
            @Override
            protected void done() { // which no agent has woven: the run is under way still when its reader comes
                done.countDown();
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
        };
        Running runs = new Running(() -> run(task));
        Running other = new Running(() -> {
            await(inTheTask);
            update("before");
            run(task); // does nothing
        });
        other.end();
        otherLeft.countDown();
        Running reader = new Running(() -> {
            await(done);
            assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task)));
            update("before");
            update("in the task");
        });
        reader.end();
        runs.end();
        assertEquals(List.of("before"), reported());
    }

    @Test
    @DisplayName("a run that leaves the task to be run again orders nobody")
    void aRunThatDoesNotEndTheTaskSaysNothing() throws InterruptedException {
        FutureTask<Integer> again = new FutureTask<>(() -> {
            update("in the task");
            return 1;
        }) {
            @Override
            public void run() {
                runAndReset();
            }
        };
        new Running(() -> run(again)).end();
        assertFalse(again.isDone());
        assertTrue(again.cancel(false)); // which no agent has woven
        new Running(() -> {
            assertTrue(AgentConcurrencyUtilHooks.isDone(again));
            update("in the task");
        }).end();
        assertEquals(List.of("in the task"), reported());
    }

    /** Schedules a task that updates in each run, and answers with its future once it ran. */
    private ScheduledThreadPoolExecutor pool;

    private Future<?> repeated() throws InterruptedException {
        pool = new ScheduledThreadPoolExecutor(1);
        CountDownLatch ran = new CountDownLatch(2);
        Future<?> future = AgentConcurrencyUtilHooks.scheduleAtFixedRate(pool, () -> {
            update("in the task");
            ran.countDown();
        }, 0, 1, TimeUnit.MILLISECONDS);
        await(ran);
        return future;
    }

    private void readOnceCancelled(Future<?> future) throws Exception {
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        try {
            AgentConcurrencyUtilHooks.get(erased(future));
        } catch (CancellationException expected) {
            update("in the task");
            return;
        }
        throw new AssertionError("not cancelled");
    }

    @Test
    @DisplayName("a pool told to go on with its periodic tasks once shut down does not cancel them, so whoever did orders nobody")
    void aPoolThatGoesOnCancelsNothing() throws InterruptedException {
        new Running(() -> {
            Future<?> future = repeated();
            pool.setContinueExistingPeriodicTasksAfterShutdownPolicy(true);
            pool.shutdown();
            assertTrue(future.cancel(false)); // which no agent has woven
            readOnceCancelled(future);
        }).end();
        assertEquals(List.of("in the task"), reported());
    }

    @Test
    @DisplayName("a cancel of a future that many others came after is not taken for the pool's")
    void aCancelIsNotTakenForThePools() throws InterruptedException {
        new Running(() -> {
            Future<?> future = repeated();
            for (int i = 0; i < 100_000; i++) {
                FinishedFutures.remember(new Object(), new FinishedFutures.Outcome(false));
            }
            new Running(() -> assertTrue(AgentConcurrencyUtilHooks.cancel(future, false))).end();
            pool.shutdown();
            readOnceCancelled(future);
        }).end();
        assertEquals(List.of("in the task"), reported());
    }

    @Test
    @DisplayName("a pool that was shut down cancels its periodic tasks after their last run")
    void aPoolsOwnCancelOrders() throws InterruptedException {
        new Running(() -> {
            Future<?> future = repeated();
            pool.shutdown();
            readOnceCancelled(future);
        }).end();
        assertEquals(List.of(), reported());
    }
}
