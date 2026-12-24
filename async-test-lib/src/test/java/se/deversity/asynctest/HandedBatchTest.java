package se.deversity.asynctest;

import java.lang.ref.WeakReference;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RunnableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import se.deversity.asynctest.diagnostics.RaceConditionDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whom the caller of {@code invokeAll} and {@code invokeAny} comes after, and what the wrapped tasks of these, a
 * one-shot {@code schedule} and {@code completeAsync} show of themselves (#2290). The races between such tasks need
 * the agent: {@code HandedOverTasksWeavingTest}.
 */
@Timeout(60)
class HandedBatchTest {

    private static final class Box {
        int value;
    }

    private final RaceConditionDetector detector = new RaceConditionDetector();
    private final Box box = new Box();
    private final ScheduledExecutorService pool = Executors.newScheduledThreadPool(2);

    @BeforeEach
    void drainWhatTheHooksPublish() {
        TelemetryRegistry.start();
    }

    @AfterEach
    void stop() {
        pool.shutdownNow();
        TelemetryRegistry.stop();
    }

    private void write() {
        box.value++;
        detector.recordFieldWrite(box, "value");
    }

    private boolean readIsReported() {
        detector.recordFieldRead(box, "value");
        return detector.analyzeRaceConditions().hasIssues();
    }

    private static void await(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                assertTrue(latch.await(30, TimeUnit.SECONDS));
                break;
            } catch (InterruptedException e) {
                interrupted = true; // a cancelled task here runs on
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("invokeAll orders its caller after each task, one that failed among them")
    void invokeAllComesAfterEach() throws Exception {
        List<Future<Object>> futures = AgentConcurrencyUtilHooks.invokeAll(pool, List.of(() -> "v", () -> {
            write();
            throw new IllegalStateException("mine");
        }));
        assertFalse(readIsReported(), "both had ended");
        assertEquals("v", futures.get(0).get());
        assertEquals("mine", assertThrows(ExecutionException.class, () -> futures.get(1).get()).getCause().getMessage());
    }

    @Test
    @DisplayName("another thread that gets a future of an invokeAll comes after its task")
    void anotherThreadGetsOne() throws Exception {
        CompletableFuture<Future<Object>> handedOn = new CompletableFuture<>();
        Thread caller = new Thread(() -> {
            try {
                handedOn.complete(AgentConcurrencyUtilHooks.invokeAll(pool, List.<Callable<Object>>of(() -> {
                    write();
                    return "v";
                })).get(0));
            } catch (Exception e) {
                handedOn.completeExceptionally(e);
            }
        });
        caller.start();
        assertEquals("v", AgentConcurrencyUtilHooks.get(handedOn.get(30, TimeUnit.SECONDS)));
        assertFalse(readIsReported(), "the get found the task done");
    }

    /** Waits until {@code executor} has run {@code tasks} of its tasks, which says nothing to the hooks. */
    private static void untilCompleted(ThreadPoolExecutor executor, int tasks) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (executor.getCompletedTaskCount() < tasks) {
            assertTrue(System.nanoTime() - deadline < 0, "fewer than " + tasks + " tasks completed");
            Thread.onSpinWait();
        }
    }

    @Test
    @DisplayName("invokeAny orders its caller after a task that had failed before the one it returned")
    void invokeAnyComesAfterAFailureItSaw() throws Exception {
        ThreadPoolExecutor two = (ThreadPoolExecutor) Executors.newFixedThreadPool(2);
        try {
            CountDownLatch bothRun = new CountDownLatch(2); // on a thread each, so that no thread orders the two
            Object value = AgentConcurrencyUtilHooks.invokeAny(two, List.of(() -> {
                bothRun.countDown();
                await(bothRun);
                write();
                throw new IllegalStateException("mine");
            }, () -> {
                bothRun.countDown();
                untilCompleted(two, 1);
                return "v";
            }));
            assertEquals("v", value);
            assertFalse(readIsReported(), "invokeAny waited on for the second when it had seen the first fail");
        } finally {
            two.shutdownNow();
        }
    }

    @Test
    @DisplayName("invokeAny orders its caller after no task that failed between the end of the one it returned and its own")
    void invokeAnyDoesNotComeAfterAFailureItDidNotSee() throws Exception {
        CountDownLatch firstMayReturn = new CountDownLatch(1);
        CountDownLatch secondMayFail = new CountDownLatch(1);
        AtomicInteger threads = new AtomicInteger();
        AtomicReference<ThreadPoolExecutor> self = new AtomicReference<>();
        // The caller starts the third thread, between handing over the third task and looking for a result.
        ThreadPoolExecutor three = new ThreadPoolExecutor(3, 3, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), task -> {
            if (threads.incrementAndGet() == 3) {
                firstMayReturn.countDown();
                untilCompleted(self.get(), 1);
                secondMayFail.countDown();
                untilCompleted(self.get(), 2);
            }
            return new Thread(task);
        });
        self.set(three);
        try {
            Object value = AgentConcurrencyUtilHooks.invokeAny(three, List.of(() -> {
                await(firstMayReturn);
                return "v";
            }, () -> {
                await(secondMayFail);
                write();
                throw new IllegalStateException("mine");
            }, () -> "third"));
            assertEquals("v", value);
            assertTrue(readIsReported(), "invokeAny returned the first result there was");
        } finally {
            three.shutdownNow();
        }
    }

    @Test
    @DisplayName("invokeAny orders its caller after no task that failed later than the one it returned")
    void invokeAnyDoesNotComeAfterALaterFailure() throws Exception {
        CountDownLatch bothRun = new CountDownLatch(2);
        CountDownLatch returned = new CountDownLatch(1);
        CountDownLatch written = new CountDownLatch(1);
        Object value = AgentConcurrencyUtilHooks.invokeAny(pool, List.of(() -> {
            bothRun.countDown();
            await(bothRun);
            return "v";
        }, () -> {
            bothRun.countDown();
            await(returned);
            write();
            written.countDown();
            throw new IllegalStateException("mine");
        }));
        returned.countDown();
        await(written);
        assertEquals("v", value);
        assertTrue(readIsReported(), "that one still ran when invokeAny returned");
    }

    @Test
    @DisplayName("an invokeAny whose tasks all failed orders its caller after them, and throws as without the agent")
    void invokeAnyWhereAllFailed() {
        ExecutionException thrown = assertThrows(ExecutionException.class,
                () -> AgentConcurrencyUtilHooks.invokeAny(pool, List.of(() -> {
                    write();
                    throw new IllegalStateException("mine");
                })));
        assertEquals("mine", thrown.getCause().getMessage());
        assertFalse(readIsReported(), "the exception is the task's own");
    }

    @Test
    @DisplayName("a null task is the executor's to refuse, and the ones before it have been handed over")
    void aNullTask() {
        List<Callable<Object>> tasks = Arrays.asList(() -> "v", null);
        assertThrows(NullPointerException.class, () -> pool.invokeAll(tasks));
        assertThrows(NullPointerException.class, () -> AgentConcurrencyUtilHooks.invokeAll(pool, tasks));
        assertThrows(NullPointerException.class, () -> AgentConcurrencyUtilHooks.invokeAny(pool, Arrays.asList(null, null)));
        assertThrows(NullPointerException.class, () -> AgentConcurrencyUtilHooks.schedule(pool, (Runnable) null, 1, TimeUnit.HOURS));
        assertThrows(NullPointerException.class, () -> AgentConcurrencyUtilHooks.completeAsync(new CompletableFuture<>(), null));
        assertThrows(NullPointerException.class,
                () -> AgentConcurrencyUtilHooks.completionSubmit(new ExecutorCompletionService<>(pool), null));
    }

    @Test
    @DisplayName("a future prints the caller's task, not the agent's")
    void theWrapperPrintsAsTheTask() throws Exception {
        class Named implements Callable<Object>, Runnable {
            @Override
            public Object call() {
                return "v";
            }

            @Override
            public void run() {
                call();
            }

            @Override
            public String toString() {
                return "the caller's";
            }
        }
        ScheduledFuture<?> delayed = AgentConcurrencyUtilHooks.schedule(pool, (Runnable) new Named(), 1, TimeUnit.HOURS);
        assertTrue(delayed.toString().contains("the caller's"), delayed.toString());
        ScheduledFuture<?> valued = AgentConcurrencyUtilHooks.schedule(pool, (Callable<Object>) new Named(), 1, TimeUnit.HOURS);
        assertTrue(valued.toString().contains("the caller's"), valued.toString());
    }

    @Test
    @DisplayName("an executor of the user's is handed the caller's own tasks")
    void anExecutorOfTheUsersSeesTheTasks() throws Exception {
        List<Object> seen = new ArrayList<>();
        AbstractExecutorService own = new AbstractExecutorService() {
            @Override
            protected <T> RunnableFuture<T> newTaskFor(Callable<T> callable) {
                seen.add(callable);
                return super.newTaskFor(callable);
            }

            @Override
            public void execute(Runnable command) {
                command.run();
            }

            @Override
            public void shutdown() { }

            @Override
            public List<Runnable> shutdownNow() {
                return List.of();
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return false;
            }
        };
        Callable<Object> task = () -> "v";
        // Behind a wrapper of the JDK's it is the user's executor all the same.
        for (ExecutorService executor : List.of(own, AgentConcurrencyUtilHooks.unconfigurableExecutorService(own))) {
            seen.clear();
            assertEquals("v", AgentConcurrencyUtilHooks.invokeAll(executor, List.of(task)).get(0).get());
            assertEquals("v", AgentConcurrencyUtilHooks.invokeAny(executor, List.of(task)));
            assertEquals("v", AgentConcurrencyUtilHooks.submit(executor, task).get());
            ExecutorCompletionService<Object> service = new ExecutorCompletionService<>(executor);
            Future<Object> submitted = AgentConcurrencyUtilHooks.completionSubmit(service, task);
            assertSame(submitted, AgentConcurrencyUtilHooks.completionPoll(service));
            // A service in front of the wrapper makes the future itself, and its executor sees that.
            assertEquals(executor == own ? List.of(task, task, task, task) : List.of(task, task, task), seen);
        }
    }

    @Test
    @DisplayName("the tasks are read as the executor asks for them, so one may wait for the one before it")
    void theTasksAreReadOneByOne() throws Exception {
        for (boolean all : new boolean[] {true, false}) {
            CountDownLatch firstRan = new CountDownLatch(1);
            Iterator<Callable<Object>> tasks = List.<Callable<Object>>of(() -> {
                firstRan.countDown();
                return "v";
            }, () -> "v").iterator();
            Collection<Callable<Object>> given = new AbstractCollection<>() {
                @Override
                public Iterator<Callable<Object>> iterator() {
                    return new Iterator<>() {
                        private boolean first = true;

                        @Override
                        public boolean hasNext() {
                            return tasks.hasNext();
                        }

                        @Override
                        public Callable<Object> next() {
                            if (!first) {
                                await(firstRan);
                            }
                            first = false;
                            return tasks.next();
                        }
                    };
                }

                @Override
                public int size() {
                    return 2;
                }
            };
            Object value = all ? AgentConcurrencyUtilHooks.invokeAll(pool, given).get(1).get()
                    : AgentConcurrencyUtilHooks.invokeAny(pool, given);
            assertEquals("v", value);
        }
    }

    @Test
    @DisplayName("invokeAny on an executor that does not look at each failure orders its caller after none")
    void invokeAnyWhereNobodyLooksAtFailures() throws Exception {
        for (ExecutorService executor : List.of(new ForkJoinPool(4), Executors.newVirtualThreadPerTaskExecutor())) {
            try {
                RaceConditionDetector races = new RaceConditionDetector();
                Box mine = new Box();
                CountDownLatch otherRuns = new CountDownLatch(1);
                CountDownLatch written = new CountDownLatch(1);
                assertEquals("v", AgentConcurrencyUtilHooks.invokeAny(executor, List.of(() -> {
                    await(otherRuns); // or one thread runs both, and then its clock carries the order
                    races.recordFieldWrite(mine, "value");
                    written.countDown();
                    throw new IllegalStateException("mine");
                }, () -> {
                    otherRuns.countDown();
                    await(written);
                    Thread.sleep(50); // the first has ended by then
                    return "v";
                })));
                races.recordFieldRead(mine, "value");
                assertTrue(races.analyzeRaceConditions().hasIssues(), executor.getClass().getName());
            } finally {
                executor.shutdownNow();
            }
        }
    }

    /** A future that something else would make done, but not before {@code goOn}. */
    private Map<String, CompletableFuture<Object>> waitingForSomethingElse(CountDownLatch goOn) {
        CompletableFuture<Object> pending = new CompletableFuture<>();
        CompletableFuture<Object> done = CompletableFuture.completedFuture("v");
        Map<String, CompletableFuture<Object>> waiting = new LinkedHashMap<>();
        waiting.put("a stage of a pending future", AgentConcurrencyUtilHooks.thenApply(pending, value -> value));
        waiting.put("a copy of one", AgentConcurrencyUtilHooks.copy(pending));
        waiting.put("a stage composed with one", AgentConcurrencyUtilHooks.thenCompose(done, value -> pending));
        waiting.put("a task", AgentConcurrencyUtilHooks.supplyAsync(() -> {
            await(goOn);
            return "slow";
        }, pool));
        waiting.put("a stage whose function runs", AgentConcurrencyUtilHooks.thenApplyAsync(done, value -> {
            await(goOn);
            return "slow";
        }, pool));
        return waiting;
    }

    @Test
    @DisplayName("a completeAsync is heard on a future that waits for something else")
    void completeAsyncOnAFutureThatWaits() {
        CountDownLatch goOn = new CountDownLatch(1);
        waitingForSomethingElse(goOn).forEach((what, future) -> {
            AgentConcurrencyUtilHooks.completeAsync(future, () -> {
                write();
                return "fast";
            });
            assertEquals("fast", AgentConcurrencyUtilHooks.join(future), what);
            assertFalse(readIsReported(), what);
        });
        goOn.countDown();
    }

    @Test
    @DisplayName("a completeAsync is heard on a stage whose function starts after it")
    void completeAsyncBeforeTheFunctionStarts() {
        CountDownLatch busy = new CountDownLatch(1);
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        ExecutorService one = Executors.newSingleThreadExecutor();
        try {
            one.execute(() -> await(busy));
            CompletableFuture<Object> stage = AgentConcurrencyUtilHooks.thenApplyAsync(
                    CompletableFuture.completedFuture((Object) "v"), value -> {
                        running.countDown();
                        await(goOn);
                        return "slow";
                    }, one);
            AgentConcurrencyUtilHooks.completeAsync(stage, () -> {
                await(running);
                write();
                return "fast";
            });
            busy.countDown();
            assertEquals("fast", AgentConcurrencyUtilHooks.join(stage));
            assertFalse(readIsReported(), "the supplier made it done");
        } finally {
            goOn.countDown();
            one.shutdownNow();
        }
    }

    @Test
    @DisplayName("a completeAsync on a future done already leaves nothing behind")
    void completeAsyncOnADoneFuture() {
        CompletableFuture<Object> done = CompletableFuture.completedFuture("v");
        for (int i = 0; i < 200_000; i++) { // took a minute when each was kept and copied
            AgentConcurrencyUtilHooks.completeAsync(done, () -> "too late", Runnable::run);
        }
        assertEquals("v", AgentConcurrencyUtilHooks.join(done));
    }

    @Test
    @DisplayName("a task that ran is let go of, however long its future is kept")
    void aTaskThatRanIsLetGo() throws Exception {
        CompletableFuture<Object> completed = new CompletableFuture<>();
        List<WeakReference<Object>> captured = new ArrayList<>();
        List<Future<?>> kept = List.of(
                AgentConcurrencyUtilHooks.submit(pool, (Callable<Object>) holding(captured)),
                AgentConcurrencyUtilHooks.schedule(pool, (Callable<Object>) holding(captured), 0, TimeUnit.SECONDS),
                AgentConcurrencyUtilHooks.schedule(pool, (Runnable) holding(captured), 0, TimeUnit.SECONDS),
                AgentConcurrencyUtilHooks.supplyAsync(holding(captured), pool),
                AgentConcurrencyUtilHooks.runAsync(holding(captured), pool),
                AgentConcurrencyUtilHooks.completeAsync(completed, holding(captured), pool));
        for (Future<?> future : kept) {
            future.get(); // not through a hook, which would forget the task
        }
        for (int i = 0; i < captured.size(); i++) {
            WeakReference<Object> one = captured.get(i);
            for (int tries = 0; tries < 100 && !one.refersTo(null); tries++) {
                System.gc();
                Thread.sleep(20);
            }
            assertTrue(one.refersTo(null), "task " + i + " is still held");
        }
        assertEquals(6, kept.size());
    }

    /** Work of every shape that holds an object, added to {@code captured}. */
    private static final class Holding implements Runnable, Callable<Object>, Supplier<Object> {
        private final Object held;

        Holding(Object held) {
            this.held = held;
        }

        @Override
        public void run() {
            get();
        }

        @Override
        public Object call() {
            return get();
        }

        @Override
        public Object get() {
            return held.hashCode();
        }
    }

    private static Holding holding(List<WeakReference<Object>> captured) {
        Object held = new Object();
        captured.add(new WeakReference<>(held));
        return new Holding(held);
    }

    @Test
    @DisplayName("a future with a completeAsync of its own is handed the caller's own supplier")
    void aFutureOfTheUsersSeesTheSupplier() {
        List<Object> seen = new ArrayList<>();
        CompletableFuture<Object> own = new CompletableFuture<>() {
            @Override
            public CompletableFuture<Object> completeAsync(java.util.function.Supplier<?> supplier) {
                seen.add(supplier);
                return this;
            }
        };
        java.util.function.Supplier<Object> supplier = () -> "v";
        assertSame(own, AgentConcurrencyUtilHooks.completeAsync(own, supplier));
        assertEquals(List.of(supplier), seen);
    }

    @Test
    @DisplayName("a future two threads completeAsync at once is known to both, whichever work was first")
    void twoCompleteAsyncAtOnce() throws Exception {
        for (int i = 0; i < 300; i++) {
            CompletableFuture<Object> future = new CompletableFuture<>();
            java.util.concurrent.CyclicBarrier meet = new java.util.concurrent.CyclicBarrier(2);
            Thread[] callers = new Thread[2];
            for (int t = 0; t < 2; t++) {
                callers[t] = new Thread(() -> {
                    try {
                        meet.await(30, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    AgentConcurrencyUtilHooks.completeAsync(future, () -> {
                        Box mine = new Box();
                        detector.recordFieldWrite(mine, "value");
                        return mine;
                    });
                });
                callers[t].start();
            }
            detector.recordFieldRead(AgentConcurrencyUtilHooks.join(future), "value");
            assertFalse(detector.analyzeRaceConditions().hasIssues(), "round " + i);
            for (Thread caller : callers) {
                caller.join();
            }
        }
    }

    @Test
    @DisplayName("what followed a future before its completeAsync comes after the work too, unless something else was first")
    void aCopyMadeBeforeCompleteAsync() throws Exception {
        CompletableFuture<Object> future = new CompletableFuture<>();
        CompletableFuture<Object> copy = AgentConcurrencyUtilHooks.copy(future);
        assertSame(future, AgentConcurrencyUtilHooks.completeAsync(future, () -> {
            write();
            return "v";
        }));
        assertEquals("v", AgentConcurrencyUtilHooks.join(copy));
        assertFalse(readIsReported(), "the work made the future done, and that the copy");

        CountDownLatch goOn = new CountDownLatch(1);
        CountDownLatch written = new CountDownLatch(1);
        CompletableFuture<Object> overtaken = new CompletableFuture<>();
        CompletableFuture<Object> itsCopy = AgentConcurrencyUtilHooks.copy(overtaken);
        CountDownLatch running = new CountDownLatch(1); // else the JDK skips the supplier of a done future
        AgentConcurrencyUtilHooks.completeAsync(overtaken, () -> {
            running.countDown();
            await(goOn);
            write();
            written.countDown();
            return "late";
        }, pool);
        await(running);
        assertTrue(AgentConcurrencyUtilHooks.complete(overtaken, "by hand"));
        assertEquals("by hand", AgentConcurrencyUtilHooks.join(itsCopy));
        goOn.countDown();
        await(written);
        Thread.sleep(50); // the wrapper around the supplier ends too
        assertEquals("by hand", AgentConcurrencyUtilHooks.join(itsCopy));
        assertTrue(readIsReported(), "the work was overtaken and still ran");
    }
}
