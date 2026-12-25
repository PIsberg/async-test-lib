package se.deversity.asynctest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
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

    /** Says it is done when a woven get of no time finds it so. */
    private static class AsksItself extends FutureTask<Integer> {
        private int asked;

        AsksItself(Callable<Integer> work) {
            super(work);
        }

        @Override
        public boolean isDone() {
            asked++;
            try {
                AgentConcurrencyUtilHooks.get(erased(this), 0, TimeUnit.NANOSECONDS);
                return true;
            } catch (TimeoutException stillRuns) {
                return false;
            } catch (Exception e) {
                return true;
            }
        }
    }

    @Test
    @DisplayName("a task whose isDone() is a get of no time answers as it does without the agent, and only when it is asked")
    void anIsDoneThatGetsIsNotAskedByTheGet() throws Exception {
        AsksItself task = new AsksItself(() -> 1);
        assertFalse(AgentConcurrencyUtilHooks.isDone(task));
        run(task);
        assertTrue(AgentConcurrencyUtilHooks.isDone(task));
        assertEquals(2, task.asked);
        assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task)));
        assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task), 1, TimeUnit.SECONDS));
        assertEquals(2, task.asked, "and nobody asked it since");
    }

    @Test
    @DisplayName("a future of the program's own whose isDone() is a get of no time ends")
    void aFutureThatIsNoneOfTheJdksEnds() throws Exception {
        class Plain implements Future<Integer> {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return false;
            }

            @Override
            public boolean isCancelled() {
                return false;
            }

            @Override
            public boolean isDone() {
                try {
                    return AgentConcurrencyUtilHooks.get(erased(this), 0, TimeUnit.NANOSECONDS) != null;
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            }

            @Override
            public Integer get() {
                return 1;
            }

            @Override
            public Integer get(long timeout, TimeUnit unit) {
                return 1;
            }
        }
        Future<Integer> plain = new Plain();
        assertEquals(1, AgentConcurrencyUtilHooks.get(erased(plain)));
        assertTrue(AgentConcurrencyUtilHooks.isDone(plain));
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

    /** A task whose class the agent has woven, and so is its superclass, whose {@code done()} it calls. */
    private FutureTask<Integer> withAWovenDone() {
        return new FutureTask<>(() -> {
            update("in the task");
            return 1;
        }) {
            @Override
            protected void done() {
                AgentConcurrencyUtilHooks.futureTaskDone(this);
                update("after");
                AgentConcurrencyUtilHooks.futureTaskDone(this);
            }
        };
    }

    private void readBoth(FutureTask<Integer> task) throws InterruptedException {
        new Running(() -> {
            assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task)));
            update("in the task");
            update("after");
        }).end();
    }

    @Test
    @DisplayName("what a done() does after the task was done races with a reader, however late that is")
    void aDoneOrdersNobody() throws InterruptedException {
        FutureTask<Integer> task = withAWovenDone();
        new Running(() -> run(task)).end();
        readBoth(task);
        assertEquals(List.of("after"), reported());
    }

    @Test
    @DisplayName("nor does the end of the thread the task was started on order its reader after the done()")
    void aThreadThatEndedOrdersNobodyAfterTheDone() throws InterruptedException {
        FutureTask<Integer> task = withAWovenDone();
        AgentThreadHooks.threadTarget(task);
        Thread thread = new Thread(task);
        AgentThreadHooks.threadConstructed(thread);
        thread.start();
        thread.join(); // which no agent has woven
        readBoth(task);
        assertEquals(List.of("after"), reported());
    }

    @Test
    @DisplayName("a task that a stage runs orders its reader")
    void aTaskGivenToAStageOrders() throws InterruptedException {
        FutureTask<Integer> task = new FutureTask<>(() -> {
            update("in the task");
            return 1;
        });
        CompletableFuture<Object> first = new CompletableFuture<>();
        AgentConcurrencyUtilHooks.thenRun(first, task);
        new Running(() -> first.complete("go")).end();
        new Running(() -> {
            assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task)));
            update("in the task");
        }).end();
        assertEquals(List.of(), reported());
    }

    @Test
    @DisplayName("a reader waits neither for a done() that lasts nor for a run that has ended")
    void aReaderIsNotKeptWaiting() throws InterruptedException {
        long waited = 0;
        for (int i = 0; i < 40; i++) {
            boolean lasts = i % 2 == 0;
            CountDownLatch done = new CountDownLatch(1);
            CountDownLatch read = new CountDownLatch(1);
            FutureTask<Integer> task = new FutureTask<>(() -> 1) {
                @Override
                protected void done() {
                    if (lasts) {
                        AgentConcurrencyUtilHooks.futureTaskDone(this);
                        done.countDown();
                        try {
                            await(read);
                        } catch (InterruptedException e) {
                            throw new AssertionError(e);
                        }
                    }
                }
            };
            Running runs = new Running(() -> run(task));
            if (lasts) {
                await(done);
            } else {
                runs.end();
            }
            long start = System.nanoTime();
            assertTrue(AgentConcurrencyUtilHooks.isDone(task));
            waited += System.nanoTime() - start;
            read.countDown();
            runs.end();
        }
        assertTrue(waited < TimeUnit.MILLISECONDS.toNanos(1_000), waited / 1_000_000 + " ms for 40 reads, of which none has to wait");
    }

    @Test
    @DisplayName("a run that leaves the task to be run again orders nobody")
    void aRunThatDoesNotEndTheTaskSaysNothing() throws InterruptedException {
        aRunThatDoesNotEndTheTaskSaysNothing(new FutureTask<>(() -> {
            update("in the task");
            return 1;
        }) {
            @Override
            public void run() {
                runAndReset();
            }
        });
    }

    @Test
    @DisplayName("nor does one of a class with an isDone() of its own")
    void aRunThatDoesNotEndATaskWithAnAnswerOfItsOwnSaysNothing() throws InterruptedException {
        aRunThatDoesNotEndTheTaskSaysNothing(new FutureTask<>(() -> {
            update("in the task");
            return 1;
        }) {
            @Override
            public void run() {
                runAndReset();
            }

            @Override
            public boolean isDone() {
                return super.isDone();
            }
        });
    }

    private void aRunThatDoesNotEndTheTaskSaysNothing(FutureTask<Integer> again) throws InterruptedException {
        new Running(() -> run(again)).end();
        assertFalse(again.isDone());
        assertTrue(again.cancel(false)); // which no agent has woven
        new Running(() -> {
            assertTrue(AgentConcurrencyUtilHooks.isDone(again));
            update("in the task");
        }).end();
        assertEquals(List.of("in the task"), reported());
    }

    @Test
    @DisplayName("a latch that periodic runs count down orders whoever waited for it after them")
    void aLatchOfPeriodicRunsOrders() throws InterruptedException {
        pool = new ScheduledThreadPoolExecutor(1);
        CountDownLatch two = new CountDownLatch(2);
        AtomicInteger runs = new AtomicInteger();
        try {
            new Running(() -> AgentConcurrencyUtilHooks.scheduleAtFixedRate(pool, () -> {
                if (runs.getAndIncrement() < 2) {
                    update("in the task");
                }
                AgentConcurrencyUtilHooks.countDown(two);
            }, 0, 1, TimeUnit.MILLISECONDS)).end();
            new Running(() -> {
                AgentConcurrencyUtilHooks.await(two);
                update("in the task");
            }).end();
        } finally {
            pool.shutdownNow();
        }
        assertEquals(List.of(), reported());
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
    @DisplayName("a pool told to go on with its periodic tasks once shut down cancels them all the same when it is stopped")
    void aStoppedPoolCancels() throws InterruptedException {
        CountDownLatch stopped = new CountDownLatch(1);
        CountDownLatch inTheRun = new CountDownLatch(1);
        new Running(() -> {
            pool = new ScheduledThreadPoolExecutor(1);
            pool.setContinueExistingPeriodicTasksAfterShutdownPolicy(true);
            Future<?> future = AgentConcurrencyUtilHooks.scheduleAtFixedRate(pool, () -> {
                inTheRun.countDown();
                while (stopped.getCount() > 0) {
                    Thread.onSpinWait(); // the shutdownNow interrupts the run, and cancels it once it has ended
                }
                update("in the task");
            }, 0, 1, TimeUnit.MILLISECONDS);
            await(inTheRun);
            pool.shutdownNow();
            stopped.countDown();
            readOnceCancelled(future);
        }).end();
        assertEquals(List.of(), reported());
    }

    @Test
    @DisplayName("what a container of futures releases into one is not taken for a cancel of it")
    void aContainerCancelsNothing() throws InterruptedException {
        new Running(() -> {
            Future<?> future = repeated();
            HappensBefore.release(future); // as a container or a volatile field may
            pool.shutdown();
            readOnceCancelled(future);
        }).end();
        assertEquals(List.of(), reported());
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
