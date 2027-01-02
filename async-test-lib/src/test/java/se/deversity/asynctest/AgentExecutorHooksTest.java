package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.ExecutorShutdownDetector;
import se.deversity.asynctest.diagnostics.FutureIgnoredDetector;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Executor ownership and discarded futures, reported through the woven hooks alone.
 *
 * <p>{@code EXECUTOR_SHUTDOWN} reports only an executor declared as owned, and the agent could
 * not declare one: the {@code Executors} factories are static calls the weaver did not rewrite
 * (#386), and feeding {@code submit} alone left every executor undeclared and the detector silent
 * (#387). The factories are woven now, and an executor a run thread creates is the run's own.
 * {@code FUTURE_IGNORED} compared a recorded submit with a recorded inspection; a {@code submit}
 * whose result the caller pops can never be inspected, and the agent sees that {@code POP}.
 */
class AgentExecutorHooksTest {

    private final List<ExecutorService> made = new ArrayList<>();

    @AfterEach
    void shutDownWhatTheTestsMade() throws InterruptedException {
        for (ExecutorService executor : made) {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static AsyncTestContext installed() {
        AsyncTestContext context =
                new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AsyncTestContext.install(context);
        return context;
    }

    private <E extends ExecutorService> E kept(E executor) {
        made.add(executor);
        return executor;
    }

    // --- A task waiting on its own pool (#1160) ------------------------------------------------

    /**
     * Runs a task on {@code outer} that submits to {@code inner} and waits for it, briefly, through
     * the woven calls, and {@return what the run's detector reports}.
     */
    private boolean taskWaitingOnAPoolIsReported(ExecutorService outer, ExecutorService inner)
            throws Exception {
        AsyncTestContext context = installed();
        try {
            Future<Object> task = AgentConcurrencyUtilHooks.submit(outer, (Callable<Object>) () -> {
                Future<Object> nested = AgentConcurrencyUtilHooks.submit(inner, (Callable<Object>) () -> "done");
                try {
                    return AgentConcurrencyUtilHooks.get(nested, 100, TimeUnit.MILLISECONDS);
                } catch (TimeoutException expected) {
                    return "timed out";
                }
            });
            AgentConcurrencyUtilHooks.get(task);
            return context.executorDeadlockDetector.analyze().hasIssues();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a task waiting on its own single-thread pool is reported")
    void aTaskWaitingOnItsOwnSingleThreadPoolIsReported() throws Exception {
        ExecutorService pool = kept(Executors.newSingleThreadExecutor());
        assertTrue(taskWaitingOnAPoolIsReported(pool, pool),
                "the nested task can only run on the thread that is waiting for it");
    }

    @Test
    @DisplayName("a task waiting on its own one-thread fixed pool is reported")
    void aTaskWaitingOnItsOwnFixedPoolIsReported() throws Exception {
        ExecutorService pool = kept(Executors.newFixedThreadPool(1));
        assertTrue(taskWaitingOnAPoolIsReported(pool, pool),
                "the same deadlock through the class newFixedThreadPool builds");
    }

    @Test
    @DisplayName("a task waiting on another pool is not reported")
    void aTaskWaitingOnAnotherPoolIsNotReported() throws Exception {
        assertFalse(taskWaitingOnAPoolIsReported(kept(Executors.newSingleThreadExecutor()),
                        kept(Executors.newSingleThreadExecutor())),
                "the nested task has a thread of its own");
    }

    @Test
    @DisplayName("a task waiting on its own pool with a thread to spare is not reported")
    void aTaskWaitingOnAPoolWithAFreeThreadIsNotReported() throws Exception {
        ExecutorService pool = kept(Executors.newFixedThreadPool(2));
        assertFalse(taskWaitingOnAPoolIsReported(pool, pool), "the second thread runs the nested task");
    }

    @Test
    @DisplayName("a task waiting on its own growing pool is not reported")
    void aTaskWaitingOnACachedPoolIsNotReported() throws Exception {
        ExecutorService pool = kept(Executors.newCachedThreadPool());
        assertFalse(taskWaitingOnAPoolIsReported(pool, pool), "a cached pool starts another thread");
    }

    /** Runs a task on {@code outer} that waits on {@code inner} through {@code waits}. */
    private boolean taskWaitingThroughReported(ExecutorService outer, Callable<Object> waits)
            throws Exception {
        AsyncTestContext context = installed();
        try {
            AgentConcurrencyUtilHooks.get(AgentConcurrencyUtilHooks.submit(outer, waits));
            return context.executorDeadlockDetector.analyze().hasIssues();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    /** A wait on {@code inner} through a join on a future {@code supplyAsync} gave it (#1175). */
    @SuppressWarnings("unchecked")
    private static Callable<Object> joinOn(ExecutorService inner) {
        return () -> {
            CompletableFuture<Object> nested = AgentConcurrencyUtilHooks.supplyAsync(() -> "done", inner);
            nested.completeOnTimeout("timed out", 100, TimeUnit.MILLISECONDS);
            return AgentConcurrencyUtilHooks.join(nested);
        };
    }

    /** {@return the message of the NullPointerException {@code call} threw, or "returned"} */
    private static String nullMessage(Callable<?> call) {
        try {
            call.call();
            return "returned";
        } catch (NullPointerException e) {
            return String.valueOf(e.getMessage());
        } catch (Exception e) {
            return e.getClass().getName();
        }
    }

    @Test
    @DisplayName("a task of a pool handing invokeAll or invokeAny a null task list gets the pool's own exception")
    void aNullTaskListGoesToTheExecutor() throws Exception {
        // The hooks read tasks.size() to record the wait before handing the call on (#1415), so a
        // task of the pool got the hook's NullPointerException, not the one the pool throws.
        ExecutorService pool = kept(Executors.newFixedThreadPool(2));
        installed();
        try {
            Object answers = AgentConcurrencyUtilHooks.get(AgentConcurrencyUtilHooks.submit(pool,
                    (Callable<Object>) () -> List.of(
                            List.of(nullMessage(() -> AgentConcurrencyUtilHooks.invokeAll(pool, null)),
                                    nullMessage(() -> pool.invokeAll(null))),
                            List.of(nullMessage(() -> AgentConcurrencyUtilHooks.invokeAll(pool, null, 1, TimeUnit.SECONDS)),
                                    nullMessage(() -> pool.invokeAll(null, 1, TimeUnit.SECONDS))),
                            List.of(nullMessage(() -> AgentConcurrencyUtilHooks.invokeAny(pool, null)),
                                    nullMessage(() -> pool.invokeAny(null))),
                            List.of(nullMessage(() -> AgentConcurrencyUtilHooks.invokeAny(pool, null, 1, TimeUnit.SECONDS)),
                                    nullMessage(() -> pool.invokeAny(null, 1, TimeUnit.SECONDS))))));
            for (Object pair : (List<?>) answers) {
                List<?> wovenAndDirect = (List<?>) pair;
                assertEquals(wovenAndDirect.get(1), wovenAndDirect.get(0),
                        "the woven call must fail as the pool's own call does: " + answers);
            }
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    /** {@return a pool of one thread and a queue of one, whose callers run what it refuses} */
    private ThreadPoolExecutor poolWhoseCallersRun() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1),
                new ThreadPoolExecutor.CallerRunsPolicy());
        kept(pool);
        return pool;
    }

    @Test
    @DisplayName("a task that a task of the same pool executed runs on that pool, and so does what it runs itself")
    void aTaskExecutedByAnotherOfItsPoolRunsOnThePool() throws Exception {
        ExecutorService pool = kept(Executors.newFixedThreadPool(1));
        ThreadPoolExecutor full = poolWhoseCallersRun();
        CountDownLatch ended = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        AsyncTestContext context = installed();
        try {
            AgentConcurrencyUtilHooks.submit(full, (Callable<Object>) () -> goOn.await(30, TimeUnit.SECONDS));
            AgentConcurrencyUtilHooks.submit(full, (Callable<Object>) () -> "fills the queue");
            Runnable second = () -> {
                try {
                    AgentConcurrencyUtilHooks.submit(full, (Callable<Object>) () -> { // which this thread runs itself
                        Future<Object> nested = AgentConcurrencyUtilHooks.submit(pool, (Callable<Object>) () -> "done");
                        try {
                            return AgentConcurrencyUtilHooks.get(nested, 100, TimeUnit.MILLISECONDS);
                        } catch (TimeoutException expected) {
                            return "timed out";
                        }
                    });
                } finally {
                    ended.countDown();
                }
            };
            AgentConcurrencyUtilHooks.submit(pool, () -> { // the thread that hands over the second runs it later
                AgentConcurrencyUtilHooks.execute(pool, second);
                return null;
            });
            assertTrue(ended.await(30, TimeUnit.SECONDS));
            assertTrue(context.executorDeadlockDetector.analyze().hasIssues(),
                    "the nested task can only run on the thread that is waiting for it");
        } finally {
            goOn.countDown();
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a task its caller ran itself waits on the pool from outside, and is not reported")
    void aTaskTheCallerRanWaitsFromOutside() throws Exception {
        for (boolean submitted : new boolean[] {true, false}) {
            ThreadPoolExecutor pool = poolWhoseCallersRun();
            AsyncTestContext context = installed();
            try {
                CountDownLatch goOn = new CountDownLatch(1);
                AgentConcurrencyUtilHooks.submit(pool, (Callable<Object>) () -> goOn.await(30, TimeUnit.SECONDS));
                AgentConcurrencyUtilHooks.submit(pool, (Callable<Object>) () -> "fills the queue");
                Callable<Object> task = () -> {
                    goOn.countDown();
                    while (!pool.getQueue().isEmpty()) {
                        Thread.onSpinWait();
                    }
                    Future<Object> nested = AgentConcurrencyUtilHooks.submit(pool, (Callable<Object>) () -> {
                        Thread.sleep(50);
                        return "done";
                    });
                    return AgentConcurrencyUtilHooks.get(nested);
                };
                Future<Object> inline = submitted ? AgentConcurrencyUtilHooks.submit(pool, task)
                        : AgentConcurrencyUtilHooks.completeAsync(new CompletableFuture<>(), () -> {
                            try {
                                return task.call();
                            } catch (Exception e) { // reported by the get below
                                throw new IllegalStateException(e);
                            }
                        }, pool);
                assertTrue(inline.isDone(), "it ran inside the hand-over");
                assertEquals("done", inline.get());
                assertFalse(context.executorDeadlockDetector.analyze().hasIssues(),
                        "the pool's one thread was free to run it, submitted=" + submitted);
            } finally {
                AsyncTestContext.uninstall();
            }
        }
    }

    @Test
    @DisplayName("a task that a pool's own thread ran inside its hand-over waits on that thread, however the outer one came")
    void aTaskThePoolsThreadRanInsideItsHandOverIsReported() throws Exception {
        for (boolean submitted : new boolean[] {true, false}) {
            ThreadPoolExecutor pool = poolWhoseCallersRun();
            AsyncTestContext context = installed();
            try {
                CountDownLatch over = new CountDownLatch(1);
                Runnable outer = () -> {
                    pool.getQueue().add(() -> { }); // so the pool refuses the next one, which runs here
                    AgentConcurrencyUtilHooks.submit(pool, (Callable<Object>) () -> {
                        pool.getQueue().clear();
                        Future<Object> nested = AgentConcurrencyUtilHooks.submit(pool, (Callable<Object>) () -> "never");
                        return AgentConcurrencyUtilHooks.get(nested, 100, TimeUnit.MILLISECONDS);
                    });
                    over.countDown();
                };
                if (submitted) {
                    AgentConcurrencyUtilHooks.submit(pool, outer);
                } else {
                    AgentConcurrencyUtilHooks.execute(pool, outer);
                }
                assertTrue(over.await(30, TimeUnit.SECONDS));
                assertTrue(context.executorDeadlockDetector.analyze().hasIssues(),
                        "the pool's one thread waits for a task only it could run, submitted=" + submitted);
            } finally {
                AsyncTestContext.uninstall();
            }
        }
    }

    /** A wait on {@code inner} through invokeAll, with a timeout so the deadlock ends (#1175). */
    private static Callable<Object> invokeAllOn(ExecutorService inner) {
        return () -> AgentConcurrencyUtilHooks.invokeAll(inner,
                List.<Callable<Object>>of(() -> "done"), 100, TimeUnit.MILLISECONDS);
    }

    @Test
    @DisplayName("a task joining a future on its own full pool is reported")
    void aTaskJoiningOnItsOwnPoolIsReported() throws Exception {
        ExecutorService pool = kept(Executors.newSingleThreadExecutor());
        assertTrue(taskWaitingThroughReported(pool, joinOn(pool)),
                "the nested supplier can only run on the thread that is joining it");
    }

    @Test
    @DisplayName("a task joining a future on another pool is not reported")
    void aTaskJoiningOnAnotherPoolIsNotReported() throws Exception {
        assertFalse(taskWaitingThroughReported(kept(Executors.newSingleThreadExecutor()),
                        joinOn(kept(Executors.newSingleThreadExecutor()))),
                "the nested supplier has a thread of its own");
    }

    @Test
    @DisplayName("a task calling invokeAll on its own full pool is reported")
    void aTaskInvokingAllOnItsOwnPoolIsReported() throws Exception {
        ExecutorService pool = kept(Executors.newFixedThreadPool(1));
        assertTrue(taskWaitingThroughReported(pool, invokeAllOn(pool)),
                "invokeAll waits for tasks only this thread could run");
    }

    @Test
    @DisplayName("a task calling invokeAny on its own full pool is reported")
    void aTaskInvokingAnyOnItsOwnPoolIsReported() throws Exception {
        ExecutorService pool = kept(Executors.newFixedThreadPool(1));
        assertTrue(taskWaitingThroughReported(pool, () -> {
            try {
                return AgentConcurrencyUtilHooks.invokeAny(pool,
                        List.<Callable<Object>>of(() -> "done"), 100, TimeUnit.MILLISECONDS);
            } catch (TimeoutException expected) {
                return "timed out";
            }
        }), "invokeAny waits for a task only this thread could run");
    }

    @Test
    @DisplayName("a task calling invokeAll on another pool is not reported")
    void aTaskInvokingAllOnAnotherPoolIsNotReported() throws Exception {
        assertFalse(taskWaitingThroughReported(kept(Executors.newFixedThreadPool(1)),
                        invokeAllOn(kept(Executors.newFixedThreadPool(1)))),
                "those tasks have a thread of their own");
    }

    @Test
    @DisplayName("a task calling invokeAll on its own pool with threads to spare is not reported")
    void aTaskInvokingAllWithAFreeThreadIsNotReported() throws Exception {
        ExecutorService pool = kept(Executors.newFixedThreadPool(2));
        assertFalse(taskWaitingThroughReported(pool, invokeAllOn(pool)),
                "the second thread runs them");
    }

    // --- A ThreadPoolExecutor's execute inside a run (#1155) -----------------------------------

    /** A one-thread pool whose thread is held until {@code release} counts down. */
    private ThreadPoolExecutor heldPool(CountDownLatch release) {
        ThreadPoolExecutor pool = kept(new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>()));
        pool.execute(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        return pool;
    }

    @Test
    @DisplayName("shutdownNow gives back the task a woven execute was given, not its wrapper")
    void shutdownNowGivesBackTheTaskItself() {
        installed();
        CountDownLatch release = new CountDownLatch(1);
        try {
            ThreadPoolExecutor pool = heldPool(release);
            Runnable queued = () -> { };
            AgentConcurrencyUtilHooks.execute(pool, queued);

            assertEquals(List.of(queued), AgentConcurrencyUtilHooks.shutdownNow(pool),
                    "code that re-queues or inspects what shutdownNow returned sees its own task");
        } finally {
            release.countDown();
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("remove finds the task a woven execute was given, not only its wrapper")
    void removeFindsTheTaskItself() {
        installed();
        CountDownLatch release = new CountDownLatch(1);
        try {
            ThreadPoolExecutor pool = heldPool(release);
            Runnable queued = () -> { };
            AgentConcurrencyUtilHooks.execute(pool, queued);

            assertTrue(AgentConcurrencyUtilHooks.removeFromPool(pool, queued),
                    "the task is still queued, so remove must find it");
            assertTrue(pool.getQueue().isEmpty(), "and the queue must really have let it go");
            assertFalse(AgentConcurrencyUtilHooks.removeFromPool(pool, queued),
                    "a second remove has nothing left to find");
        } finally {
            release.countDown();
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("outside a run a ThreadPoolExecutor's task is not wrapped at all")
    void outsideARunTheTaskIsLeftAlone() {
        CountDownLatch release = new CountDownLatch(1);
        try {
            ThreadPoolExecutor pool = heldPool(release);
            Runnable queued = () -> { };
            AgentConcurrencyUtilHooks.execute(pool, queued);

            assertTrue(pool.getQueue().contains(queued),
                    "no run is watching, so nothing here should change what the pool holds");
        } finally {
            release.countDown();
        }
    }

    // --- What a pool's own code is handed (#1173) ---------------------------------------------

    /** A one-thread pool with no queue, so a second task is rejected while the first is held. */
    private ThreadPoolExecutor saturated(CountDownLatch release, RejectedExecutionHandler handler) {
        ThreadPoolExecutor pool = kept(new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new SynchronousQueue<>(), handler));
        pool.execute(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        return pool;
    }

    @Test
    @DisplayName("a custom rejection handler is handed the caller's own task, not a wrapper")
    void customRejectionHandlerSeesTheTaskItself() {
        installed();
        CountDownLatch release = new CountDownLatch(1);
        List<Runnable> rejected = new CopyOnWriteArrayList<>();
        try {
            ThreadPoolExecutor pool = saturated(release, (task, executor) -> rejected.add(task));
            Runnable mine = () -> { };
            AgentConcurrencyUtilHooks.execute(pool, mine);

            assertEquals(1, rejected.size(), "premise: the pool had no room, so it rejected");
            assertSame(mine, rejected.get(0),
                    "a handler that re-queues, logs or matches on its own task type must get it");
        } finally {
            release.countDown();
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("AbortPolicy's rejection names the caller's task, not the wrapper around it")
    void abortPolicyNamesTheTaskItself() {
        installed();
        CountDownLatch release = new CountDownLatch(1);
        try {
            ThreadPoolExecutor pool = saturated(release, new ThreadPoolExecutor.AbortPolicy());
            Runnable mine = new Runnable() {
                @Override
                public void run() {
                }

                @Override
                public String toString() {
                    return "the-callers-task";
                }
            };
            RejectedExecutionException thrown = assertThrows(RejectedExecutionException.class,
                    () -> AgentConcurrencyUtilHooks.execute(pool, mine));

            assertTrue(thrown.getMessage().contains("the-callers-task"),
                    "the message is the only place a rejected task is named: " + thrown.getMessage());
        } finally {
            release.countDown();
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a subclass's beforeExecute is handed the caller's own task, not a wrapper")
    void subclassBeforeExecuteSeesTheTaskItself() throws InterruptedException {
        installed();
        List<Runnable> seen = new CopyOnWriteArrayList<>();
        CountDownLatch ran = new CountDownLatch(1);
        try {
            ThreadPoolExecutor pool = kept(new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<>()) {
                @Override
                protected void beforeExecute(Thread worker, Runnable task) {
                    seen.add(task);
                }
            });
            Runnable mine = ran::countDown;
            AgentConcurrencyUtilHooks.execute(pool, mine);

            assertTrue(ran.await(10, TimeUnit.SECONDS), "the task never ran");
            assertSame(mine, seen.get(0), "an overriding beforeExecute sees what it was given");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    // --- EXECUTOR_SHUTDOWN --------------------------------------------------------------------

    @Test
    @DisplayName("a pool a run thread created, used and never shut down is reported")
    void poolCreatedInTheRunAndLeftRunningIsReported() {
        installed();
        try {
            ExecutorService pool = kept(AgentConcurrencyUtilHooks.newFixedThreadPool(2));
            AgentConcurrencyUtilHooks.submit(pool, (Runnable) () -> { });

            ExecutorShutdownDetector.ExecutorShutdownReport report =
                    AsyncTestContext.executorShutdownDetector().analyze();
            assertTrue(report.hasIssues(),
                    "the pool was made by a woven factory on a run thread, so the run owns it, "
                            + "and it is still running at analysis; the woven calls are the only "
                            + "feed here. " + report);
            assertTrue(report.toString().contains("shutdown() never called"), report.toString());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a pool the run created and shut down with awaitTermination stays silent")
    void poolShutDownAndAwaitedIsSilent() throws InterruptedException {
        installed();
        try {
            ExecutorService pool = kept(AgentConcurrencyUtilHooks.newCachedThreadPool());
            AgentConcurrencyUtilHooks.submit(pool, (Runnable) () -> { });
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));

            assertFalse(AsyncTestContext.executorShutdownDetector().analyze().hasIssues(),
                    "the pool was closed the documented way before analysis");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a woven awaitTermination that gives up is named in the still-running finding (#1271)")
    void awaitTerminationThatTimesOutIsNamed() throws InterruptedException {
        installed();
        CountDownLatch release = new CountDownLatch(1);
        try {
            ExecutorService pool = kept(AgentConcurrencyUtilHooks.newFixedThreadPool(1));
            AgentConcurrencyUtilHooks.submit(pool, (Runnable) () -> {
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            pool.shutdown();
            assertFalse(AgentConcurrencyUtilHooks.awaitTermination(pool, 1, TimeUnit.MILLISECONDS),
                    "the task is still blocked, so the wait must time out");

            String report = AsyncTestContext.executorShutdownDetector().analyze().toString();
            assertTrue(report.contains("still running")
                            && report.contains("awaitTermination() was called, so the wait timed out"),
                    "the woven awaitTermination is the only record of the wait; without it the "
                            + "finding cannot tell a pool nobody waited for from one whose wait "
                            + "was too short: " + report);
        } finally {
            release.countDown();
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a pool closed through the woven close stays silent (#1271)")
    void poolClosedThroughTheWovenCloseIsSilent() {
        installed();
        try {
            ExecutorService pool = kept(AgentConcurrencyUtilHooks.newFixedThreadPool(2));
            AgentConcurrencyUtilHooks.submit(pool, (Runnable) () -> { });
            AgentConcurrencyUtilHooks.closeExecutor(pool);

            assertFalse(AsyncTestContext.executorShutdownDetector().analyze().hasIssues(),
                    "close shuts the pool down and waits for its tasks");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    /** A pool held in a static field, built the first time the class is used. */
    static final class StaticPool {
        static final ExecutorService POOL = AgentConcurrencyUtilHooks.newSingleThreadExecutor();

        private StaticPool() {
        }
    }

    @Test
    @DisplayName("a pool built in a static initializer is not the run's to shut down")
    void poolFromAStaticInitializerIsSilent() {
        installed();
        try {
            ExecutorService pool = kept(StaticPool.POOL);
            AgentConcurrencyUtilHooks.submit(pool, (Runnable) () -> { });

            assertFalse(AsyncTestContext.executorShutdownDetector().analyze().hasIssues(),
                    "a static pool is shared by design and lives as long as its class; the run "
                            + "happened to load the class, which makes it neither the creator's "
                            + "nor the run's to close (#387)");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a pool created outside the run and used inside it stays silent")
    void poolCreatedOutsideTheRunIsSilent() {
        ExecutorService handedIn = kept(AgentConcurrencyUtilHooks.newFixedThreadPool(1));
        installed();
        try {
            AgentConcurrencyUtilHooks.submit(handedIn, (Runnable) () -> { });

            assertFalse(AsyncTestContext.executorShutdownDetector().analyze().hasIssues(),
                    "an executor the code was handed is not its to close");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("the factory hooks return working executors of the declared types")
    void factoriesReturnWhatTheJdkReturns() throws Exception {
        ScheduledExecutorService scheduled = kept(AgentConcurrencyUtilHooks.newScheduledThreadPool(1));
        assertEquals(7, scheduled.schedule(() -> 7, 1, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS));
        ExecutorService virtual = kept(AgentConcurrencyUtilHooks.newVirtualThreadPerTaskExecutor());
        assertEquals("v", virtual.submit(() -> "v").get(5, TimeUnit.SECONDS));
        assertInstanceOf(ScheduledExecutorService.class,
                kept(AgentConcurrencyUtilHooks.newSingleThreadScheduledExecutor()));
        assertInstanceOf(ExecutorService.class,
                kept(AgentConcurrencyUtilHooks.newWorkStealingPool(1)));
    }

    @Test
    @DisplayName("each factory hook that takes a thread factory builds the pool with it, and the run owns the pool")
    void factoriesUseTheThreadFactoryTheyAreGiven() throws Exception {
        Map<String, Function<ThreadFactory, ExecutorService>> factories = Map.of(
                "newFixedThreadPool", threads -> AgentConcurrencyUtilHooks.newFixedThreadPool(1, threads),
                "newCachedThreadPool", AgentConcurrencyUtilHooks::newCachedThreadPool,
                "newSingleThreadExecutor", AgentConcurrencyUtilHooks::newSingleThreadExecutor,
                "newScheduledThreadPool", threads -> AgentConcurrencyUtilHooks.newScheduledThreadPool(1, threads),
                "newSingleThreadScheduledExecutor", AgentConcurrencyUtilHooks::newSingleThreadScheduledExecutor,
                "newThreadPerTaskExecutor", AgentConcurrencyUtilHooks::newThreadPerTaskExecutor);
        for (Map.Entry<String, Function<ThreadFactory, ExecutorService>> factory : factories.entrySet()) {
            for (boolean shutDown : new boolean[] {false, true}) {
                installed();
                try {
                    ExecutorService pool = kept(factory.getValue().apply(task -> new Thread(task, "the caller's")));
                    Future<Object> name = AgentConcurrencyUtilHooks.submit(pool, () -> Thread.currentThread().getName());
                    assertEquals("the caller's", AgentConcurrencyUtilHooks.get(name), factory.getKey());
                    if (shutDown) {
                        pool.shutdown();
                        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS), factory.getKey());
                    }
                    assertEquals(!shutDown, AsyncTestContext.executorShutdownDetector().analyze().hasIssues(),
                            factory.getKey() + ", shut down: " + shutDown);
                } finally {
                    AsyncTestContext.uninstall();
                }
            }
        }
    }

    @Test
    @DisplayName("a task the pool could make no thread for does not run, and its caller gets what the thread factory threw")
    void aThreadFactoryThatThrowsReachesTheCaller() {
        AtomicInteger ran = new AtomicInteger();
        Callable<Object> task = ran::incrementAndGet;
        Map<String, Consumer<ExecutorService>> calls = Map.of(
                "submit(Callable)", pool -> AgentConcurrencyUtilHooks.submit(pool, task),
                "submit(Runnable)", pool -> AgentConcurrencyUtilHooks.submit(pool, (Runnable) ran::incrementAndGet),
                "submit(Runnable, T)", pool -> AgentConcurrencyUtilHooks.submit(pool, (Runnable) ran::incrementAndGet, "v"),
                "execute", pool -> AgentConcurrencyUtilHooks.execute(pool, ran::incrementAndGet),
                "supplyAsync", pool -> AgentConcurrencyUtilHooks.supplyAsync(ran::incrementAndGet, pool),
                "runAsync", pool -> AgentConcurrencyUtilHooks.runAsync(ran::incrementAndGet, pool));
        for (Map.Entry<String, Consumer<ExecutorService>> call : calls.entrySet()) {
            IllegalStateException failure = new IllegalStateException("no more threads");
            ExecutorService pool = kept(new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1),
                    given -> {
                        throw failure;
                    }));
            installed();
            try {
                assertSame(failure, assertThrows(IllegalStateException.class, () -> call.getValue().accept(pool)), call.getKey());
            } finally {
                AsyncTestContext.uninstall();
            }
        }
        assertEquals(0, ran.get());
    }

    @Test
    @DisplayName("the hooks for a scheduler's two shutdown policies set the one they name")
    void shutdownPoliciesAreSet() {
        ScheduledThreadPoolExecutor scheduler = kept(new ScheduledThreadPoolExecutor(1));
        for (boolean value : new boolean[] {true, false}) {
            AgentConcurrencyUtilHooks.setExecuteExistingDelayedTasksAfterShutdownPolicy(scheduler, value);
            AgentConcurrencyUtilHooks.setContinueExistingPeriodicTasksAfterShutdownPolicy(scheduler, !value);
            assertEquals(value, scheduler.getExecuteExistingDelayedTasksAfterShutdownPolicy());
            assertEquals(!value, scheduler.getContinueExistingPeriodicTasksAfterShutdownPolicy());
        }
    }

    @Test
    @DisplayName("a completion service's hooks give back what the service gives, whoever wrote it")
    void completionServicesAnswerAsTheyDo() throws Exception {
        ExecutorService pool = kept(Executors.newFixedThreadPool(1));
        class Own extends ExecutorCompletionService<Object> {
            Own() {
                super(pool);
            }
        }
        for (CompletionService<Object> service : List.of(new ExecutorCompletionService<>(pool), new Own())) {
            assertNull(AgentConcurrencyUtilHooks.completionPoll(service), "nothing was submitted");
            assertNull(AgentConcurrencyUtilHooks.completionPoll(service, 1, TimeUnit.MILLISECONDS));
            Future<Object> called = AgentConcurrencyUtilHooks.completionSubmit(service, () -> "called");
            assertSame(called, AgentConcurrencyUtilHooks.completionTake(service));
            assertEquals("called", called.get());
            Future<Object> ran = AgentConcurrencyUtilHooks.completionSubmit(service, () -> { }, "ran");
            assertSame(ran, AgentConcurrencyUtilHooks.completionPoll(service, 30, TimeUnit.SECONDS));
            assertEquals("ran", ran.get());
        }
        pool.shutdown();
        for (CompletionService<Object> service : List.of(new ExecutorCompletionService<>(pool), new Own())) {
            assertThrows(RejectedExecutionException.class, () -> AgentConcurrencyUtilHooks.completionSubmit(service, () -> "late"));
            assertThrows(RejectedExecutionException.class, () -> AgentConcurrencyUtilHooks.completionSubmit(service, () -> { }, "late"));
        }
    }

    // --- FUTURE_IGNORED -----------------------------------------------------------------------

    @Test
    @DisplayName("a discarded submit whose task threw is reported with the exception it swallowed")
    void discardedFailedSubmitIsReported() throws Exception {
        ExecutorService pool = kept(Executors.newSingleThreadExecutor());
        installed();
        try {
            Future<?> future = AgentConcurrencyUtilHooks.submit(pool, (Runnable) () -> {
                throw new IllegalStateException("order 42 rejected");
            });
            AgentConcurrencyUtilHooks.submitResultDiscarded(future);
            awaitDone(future);

            FutureIgnoredDetector.FutureIgnoredReport report =
                    AsyncTestContext.futureIgnoredDetector().analyze();
            assertTrue(report.hasIssues(),
                    "the caller popped the future, so nothing can ever call get() on it, and its "
                            + "task failed: the exception is gone. " + report);
            assertTrue(report.toString().contains("IllegalStateException"), report.toString());
            assertTrue(report.toString().contains("order 42 rejected"), report.toString());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a discarded submit whose task succeeded stays silent")
    void discardedSucceededSubmitIsSilent() throws Exception {
        ExecutorService pool = kept(Executors.newSingleThreadExecutor());
        installed();
        try {
            Future<?> future = AgentConcurrencyUtilHooks.submit(pool, (Runnable) () -> { });
            AgentConcurrencyUtilHooks.submitResultDiscarded(future);
            awaitDone(future);

            assertFalse(AsyncTestContext.futureIgnoredDetector().analyze().hasIssues(),
                    "fire-and-forget of a task that cannot fail, or did not, loses nothing; the "
                            + "agent path reports a swallowed exception, not a style");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a discarded submit still running at analysis stays silent")
    void discardedRunningSubmitIsSilent() throws Exception {
        ExecutorService pool = kept(Executors.newSingleThreadExecutor());
        CountDownLatch release = new CountDownLatch(1);
        installed();
        try {
            Future<?> future = AgentConcurrencyUtilHooks.submit(pool, (Runnable) () -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("too late to matter");
            });
            AgentConcurrencyUtilHooks.submitResultDiscarded(future);

            assertFalse(AsyncTestContext.futureIgnoredDetector().analyze().hasIssues(),
                    "a task that has not finished has swallowed nothing yet");
        } finally {
            release.countDown();
            AsyncTestContext.uninstall();
        }
    }

    // --- FUTURE_IGNORED: a one-shot scheduled task whose future was dropped (#1281) ------------

    @Test
    @DisplayName("a discarded schedule(Runnable) whose task threw is reported, as a discarded submit is")
    void discardedFailingScheduleIsReported() throws Exception {
        ScheduledExecutorService scheduler = kept(Executors.newSingleThreadScheduledExecutor());
        installed();
        try {
            ScheduledFuture<?> future = AgentConcurrencyUtilHooks.schedule(scheduler, (Runnable) () -> {
                throw new IllegalStateException("the reminder never went out");
            }, 1, TimeUnit.MILLISECONDS);
            AgentConcurrencyUtilHooks.scheduleResultDiscarded(future);
            awaitDone(future);

            String report = AsyncTestContext.futureIgnoredDetector().analyze().toString();
            assertTrue(report.contains("Future returned by ScheduledExecutorService.schedule was discarded"),
                    "the caller popped the future of a one-shot task that threw: " + report);
            assertTrue(report.contains("the reminder never went out"), report);
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a discarded schedule(Callable) whose task threw is reported too")
    void discardedFailingCallableScheduleIsReported() throws Exception {
        ScheduledExecutorService scheduler = kept(Executors.newSingleThreadScheduledExecutor());
        installed();
        try {
            ScheduledFuture<Object> future = AgentConcurrencyUtilHooks.schedule(scheduler, () -> {
                throw new IllegalStateException("the callable never answered");
            }, 1, TimeUnit.MILLISECONDS);
            AgentConcurrencyUtilHooks.scheduleResultDiscarded(future);
            awaitDone(future);

            assertTrue(AsyncTestContext.futureIgnoredDetector().analyze().toString()
                    .contains("the callable never answered"));
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a scheduled task whose future the caller kept draws nothing from the schedule hook")
    void keptScheduleIsSilent() throws Exception {
        ScheduledExecutorService scheduler = kept(Executors.newSingleThreadScheduledExecutor());
        installed();
        try {
            ScheduledFuture<?> future = AgentConcurrencyUtilHooks.schedule(scheduler, (Runnable) () -> {
                throw new IllegalStateException("read through get");
            }, 1, TimeUnit.MILLISECONDS);
            awaitDone(future);

            assertFalse(AsyncTestContext.futureIgnoredDetector().analyze().hasIssues(),
                    "only a popped future is a discarded one; a kept one is the caller's to read");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    // --- FUTURE_IGNORED: a periodic task that threw (#1254) -------------------------------------

    @Test
    @DisplayName("a periodic task that threw is reported: the executor cancelled it for good")
    void periodicTaskThatThrewIsReported() throws Exception {
        ScheduledExecutorService scheduler = kept(Executors.newSingleThreadScheduledExecutor());
        AtomicInteger runs = new AtomicInteger();
        installed();
        try {
            ScheduledFuture<?> future = AgentConcurrencyUtilHooks.scheduleAtFixedRate(scheduler, () -> {
                runs.incrementAndGet();
                throw new IllegalStateException("the heartbeat ends here");
            }, 0, 5, TimeUnit.MILLISECONDS);
            awaitDone(future);

            FutureIgnoredDetector.FutureIgnoredReport report =
                    AsyncTestContext.futureIgnoredDetector().analyze();
            assertEquals(1, runs.get(), "the executor runs a periodic task no more after it throws");
            assertTrue(report.hasIssues(),
                    "the periodic task threw once and the executor cancelled every later run; the "
                            + "exception sits in a ScheduledFuture nobody read. " + report);
            assertTrue(report.toString().contains("scheduleAtFixedRate"), report.toString());
            assertTrue(report.toString().contains("the heartbeat ends here"), report.toString());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a fixed-delay task that threw is reported the same way")
    void fixedDelayTaskThatThrewIsReported() throws Exception {
        ScheduledExecutorService scheduler = kept(Executors.newSingleThreadScheduledExecutor());
        installed();
        try {
            ScheduledFuture<?> future = AgentConcurrencyUtilHooks.scheduleWithFixedDelay(scheduler, () -> {
                throw new IllegalStateException("refresh failed");
            }, 0, 5, TimeUnit.MILLISECONDS);
            awaitDone(future);

            FutureIgnoredDetector.FutureIgnoredReport report =
                    AsyncTestContext.futureIgnoredDetector().analyze();
            assertTrue(report.hasIssues(), report.toString());
            assertTrue(report.toString().contains("scheduleWithFixedDelay"), report.toString());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a periodic task that never throws, or catches its own exception, stays silent")
    void periodicTaskThatKeepsRunningIsSilent() throws Exception {
        ScheduledExecutorService scheduler = kept(Executors.newSingleThreadScheduledExecutor());
        CountDownLatch ranTwice = new CountDownLatch(4);
        installed();
        try {
            AgentConcurrencyUtilHooks.scheduleAtFixedRate(scheduler, ranTwice::countDown,
                    0, 2, TimeUnit.MILLISECONDS);
            AgentConcurrencyUtilHooks.scheduleWithFixedDelay(scheduler, () -> {
                try {
                    ranTwice.countDown();
                    throw new IllegalStateException("handled");
                } catch (IllegalStateException handled) {
                    // the task logs and carries on, which is the fix
                }
            }, 0, 2, TimeUnit.MILLISECONDS);
            assertTrue(ranTwice.await(5, TimeUnit.SECONDS), "both tasks kept running");

            assertFalse(AsyncTestContext.futureIgnoredDetector().analyze().hasIssues(),
                    "a periodic task still scheduled has lost nothing: dropping its future is how "
                            + "every periodic task is written");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a periodic task that threw stays silent once a get surfaced the exception")
    void periodicTaskWhoseFailureWasReadIsSilent() throws Exception {
        ScheduledExecutorService scheduler = kept(Executors.newSingleThreadScheduledExecutor());
        installed();
        try {
            ScheduledFuture<?> future = AgentConcurrencyUtilHooks.scheduleAtFixedRate(scheduler, () -> {
                throw new IllegalStateException("seen by the watchdog");
            }, 0, 5, TimeUnit.MILLISECONDS);
            @SuppressWarnings("unchecked")
            Future<Object> read = (Future<Object>) future;
            assertThrows(ExecutionException.class,
                    () -> AgentConcurrencyUtilHooks.get(read, 5, TimeUnit.SECONDS));

            assertFalse(AsyncTestContext.futureIgnoredDetector().analyze().hasIssues(),
                    "the body read the future and received the task's exception, so nothing was "
                            + "swallowed");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    private static void awaitDone(Future<?> future) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!future.isDone() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(future.isDone(), "the task did not finish");
    }
}
